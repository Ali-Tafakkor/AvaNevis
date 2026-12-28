"""Build an ad hoc signed AvaNevis Pilot disk image on macOS."""

import argparse
import hashlib
import json
import os
import platform
import plistlib
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
from pathlib import Path
from urllib.parse import quote, urlsplit
from urllib.request import urlretrieve

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / "packaging"))
from build_windows import stage_tinyasr
from desktop_payload import (MODULES, STATIC, TEMPLATES, check_content, checked_file, stage_application,
                             stage_unix_libraries, verify_payload)
from linux.build import REPORT_URL, build_native


MIN_MACOS = "14.0"
PYTHON_VERSION = "3.13.18"
PYTHON_RELEASE = "20261215"
PYTHON_BUILDS = {
    "arm64": ("aarch64", "d48c41b0e03bb060c3a87e18b00e4b1947671fb0286fa6c9066e1637f40c82c8"),
    "x86_64": ("x86_64", "f42a1c210e73a27dcbecb5bafc0ef6733b5d9f2606c73fc714ecef3e3428cfc0"),
}
MACHO_MAGIC = {bytes.fromhex(value) for value in ("feedface", "cefaedfe", "feedfacf", "cffaedfe",
                                                 "cafebabe", "bebafeca", "cafebabf", "bfbafeca")}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def stage_bundle(app, version, report_url=REPORT_URL):
    endpoint = urlsplit(report_url)
    if (endpoint.scheme != "https" or not endpoint.hostname or endpoint.hostname.endswith(".example")
            or endpoint.username or endpoint.password or endpoint.query or endpoint.fragment
            or endpoint.port not in (None, 443) or endpoint.path != "/v1/reports"):
        raise ValueError("Use the HTTPS address of the report intake.")
    contents = app / "Contents"
    resources = contents / "Resources"
    launcher = contents / "MacOS" / "AvaNevis"
    launcher.parent.mkdir(parents=True)
    stage_application(ROOT, resources, "macos")
    (resources / "support.json").write_text(json.dumps({"report_url": report_url}), encoding="utf-8")
    check_content(checked_file(HERE, "launcher.c"))
    subprocess.run(["clang", f"-mmacosx-version-min={MIN_MACOS}", "-Wall", "-Wextra", "-Werror", "-O2",
                    "-framework", "CoreFoundation", str(HERE / "launcher.c"), "-o", str(launcher)], check=True)
    with Image.open(resources / "static" / "avanevis-icon.png") as icon:
        icon.convert("RGBA").save(resources / "AvaNevis.icns")
    with (contents / "Info.plist").open("wb") as stream:
        plistlib.dump({
            "CFBundleIdentifier": "org.avanevis.desktop.pilot",
            "CFBundleName": "AvaNevis Pilot",
            "CFBundleDisplayName": "AvaNevis Pilot",
            "CFBundleExecutable": launcher.name,
            "CFBundleIconFile": "AvaNevis.icns",
            "CFBundlePackageType": "APPL",
            "CFBundleShortVersionString": version,
            "CFBundleVersion": version,
            "LSMinimumSystemVersion": MIN_MACOS,
            "LSUIElement": True,
            "NSHumanReadableCopyright": "© 2026 AvaNevis contributors",
        }, stream)
    return resources


def install_python(work, resources, architecture):
    upstream_arch, expected = PYTHON_BUILDS[architecture]
    name = f"cpython-{PYTHON_VERSION}+{PYTHON_RELEASE}-{upstream_arch}-apple-darwin-install_only_stripped.tar.gz"
    archive = work / name
    release = f"https://github.com/astral-sh/python-build-standalone/releases/download/{PYTHON_RELEASE}"
    urlretrieve(f"{release}/{quote(name)}", archive)
    if digest(archive) != expected:
        raise SystemExit("The macOS Python runtime SHA-256 did not match.")
    with tarfile.open(archive, "r:gz") as source:
        source.extractall(resources, filter="data")
    interpreter = resources / "python" / "bin" / "python3.13"
    subprocess.run([str(interpreter), "-I", "-B", str(resources / "launcher.pyc"), "--help"],
                   check=True, stdout=subprocess.DEVNULL)
    wheels = work / "installed-wheels"
    subprocess.run([str(interpreter), "-I", "-B", "-m", "pip", "--isolated", "install", "--no-compile",
                    "--only-binary=:all:", "--target", str(wheels),
                    "-r", str(ROOT / "requirements.txt")], check=True)
    stage_unix_libraries(wheels, resources / "libraries")
    environment = dict(os.environ, PYTHONPATH=str(resources / "libraries"), PYTHONNOUSERSITE="1")
    subprocess.run([str(interpreter), "-B", "-s", "-c",
                    "import av, ctranslate2, faster_whisper, fpdf, onnxruntime, sherpa_onnx, socksio, uharfbuzz, waitress, wasmtime"],
                   env=environment, cwd=resources, check=True)


def sign_for_testing(app):
    resources = app / "Contents" / "Resources"
    for path in sorted(resources.rglob("*")):
        if path.is_symlink() or not path.is_file():
            continue
        if not (path.suffix in {".dylib", ".so"} or path.stat().st_mode & 0o111):
            continue
        with path.open("rb") as stream:
            is_executable = stream.read(4) in MACHO_MAGIC
        if is_executable:
            subprocess.run(["codesign", "--force", "--sign", "-", str(path)], check=True)
    subprocess.run(["codesign", "--force", "--sign", "-", str(app)], check=True)
    subprocess.run(["codesign", "--verify", "--deep", "--strict", str(app)], check=True)


def attached_image_device(image):
    """Find the backing device of exactly this disk image, even after unmount."""
    data = plistlib.loads(subprocess.check_output(["hdiutil", "info", "-plist"], timeout=60))
    matches = [item for item in data["images"] if item.get("image-path")
               and Path(item["image-path"]).resolve() == image.resolve()]
    if not matches:
        return None
    if len(matches) == 1:
        for entity in matches[0]["system-entities"]:
            device = entity.get("dev-entry", "")
            if re.fullmatch(r"/dev/disk[0-9]+", device):
                return device
    raise RuntimeError("Cannot identify a unique build disk image")


def detach_build_volume(mount, image):
    """A busy eject can unmount APFS before the backing disk is released."""
    target = str(mount)
    for delay in (0, 2, 5, 10):
        if delay:
            time.sleep(delay)
            target = attached_image_device(image)
            if target is None:
                if mount.is_mount():
                    raise RuntimeError("Build mount point is still in use")
                return
        try:
            subprocess.run(["hdiutil", "detach", target], check=True, timeout=120)
            return
        except subprocess.CalledProcessError as error:
            if error.returncode != 16 or delay == 10:
                if delay and attached_image_device(image) is None and not mount.is_mount():
                    return
                raise


def copy_test_app(image, destination):
    """Exercise a read-only installer, then release it before the upgrade test."""
    if destination.exists() or destination.is_symlink():
        raise FileExistsError(destination)
    with tempfile.TemporaryDirectory(prefix="avanevis-installed-") as directory:
        mount = Path(directory) / "volume"
        mount.mkdir()
        subprocess.run(["hdiutil", "attach", "-readonly", "-nobrowse", "-mountpoint", str(mount),
                        str(image)], check=True, timeout=120)
        try:
            subprocess.run(["/usr/bin/ditto", str(mount / "AvaNevis Pilot.app"), str(destination)],
                           check=True, timeout=480)
        finally:
            detach_build_volume(mount, image)
    subprocess.run(["codesign", "--verify", "--deep", "--strict", str(destination)], check=True, timeout=120)


def create_disk_image(work, stage, candidate, architecture):
    if architecture == "arm64":
        subprocess.run(["hdiutil", "create", "-volname", "AvaNevis Pilot", "-srcfolder", str(stage),
                        "-format", "UDZO", "-fs", "HFS+", str(candidate)], check=True, timeout=480)
    else:
        # Copy to a separately created volume to preserve the signed bundle's metadata on Intel.
        used = sum(path.stat().st_size for path in stage.rglob("*") if not path.is_symlink() and path.is_file())
        size_mib = (used + 1024**2 - 1) // 1024**2 + 192
        writable = work / "writable.dmg"
        mount = work / "mount"
        mount.mkdir()
        subprocess.run(["hdiutil", "create", "-size", f"{size_mib}m", "-fs", "APFS",
                        "-volname", "AvaNevis Pilot", str(writable)], check=True, timeout=120)
        subprocess.run(["hdiutil", "attach", "-nobrowse", "-owners", "on", "-mountpoint", str(mount),
                        str(writable)], check=True, timeout=120)
        try:
            # The many small runtime files can take several minutes on hosted Intel Macs.
            subprocess.run(["/usr/bin/ditto", str(stage), str(mount)], check=True, timeout=480)
            subprocess.run(["codesign", "--verify", "--deep", "--strict", str(mount / "AvaNevis Pilot.app")],
                           check=True, timeout=120)
        finally:
            detach_build_volume(mount, writable)
        subprocess.run(["hdiutil", "convert", str(writable), "-format", "UDZO", "-o", str(candidate)],
                       check=True, timeout=480)
    subprocess.run(["hdiutil", "verify", str(candidate)], check=True, timeout=120)


def build(output):
    architecture = platform.machine()
    if sys.platform != "darwin" or architecture not in PYTHON_BUILDS:
        raise SystemExit("Build on macOS with Python running natively on Apple Silicon or Intel.")
    if sys.implementation.name != "cpython" or sys.version_info[:2] != (3, 13):
        raise SystemExit("Build with CPython 3.13 to match the bundled runtime.")
    if tuple(map(int, platform.mac_ver()[0].split(".")[:2])) < (14, 0):
        raise SystemExit("Build on macOS 14 or newer.")
    version = json.loads((ROOT / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
    output.mkdir(parents=True, exist_ok=True)
    image = output / f"AvaNevis-{version}-macOS-{architecture}-Pilot.dmg"
    with tempfile.TemporaryDirectory(prefix="avanevis-macos-") as directory:
        work = Path(directory)
        stage = work / "disk-image"
        app = stage / "AvaNevis Pilot.app"
        resources = stage_bundle(app, version)
        install_python(work, resources, architecture)
        stage_tinyasr(resources)
        # Build the CPU library for the architecture of the packaging host.
        # Match the app's advertised deployment floor when linking on a newer runner.
        os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", MIN_MACOS)
        build_native(work / "tinyasr-source", resources / "tinyasr-runtime" / "libtinyasr.dylib")
        verify_payload(resources, "macos")
        sign_for_testing(app)
        (stage / "Applications").symlink_to("/Applications", target_is_directory=True)
        guide = checked_file(HERE, "README.md")
        check_content(guide)
        shutil.copyfile(guide, stage / "README-FA.md")
        candidate = work / image.name
        create_disk_image(work, stage, candidate, architecture)
        shutil.copyfile(candidate, image)
    (output / (image.name + ".sha256")).write_text(f"{digest(image)}  {image.name}\n", encoding="ascii")
    return image


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    print(build(parser.parse_args().output.resolve()))
