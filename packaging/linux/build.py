"""Build the CPU-only Ubuntu 24.04 amd64 pilot."""

import argparse
import hashlib
import json
import platform
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / "packaging"))
from build_windows import stage_tinyasr
from model_setup import TINYASR_RUNTIME_REVISION

REPORT_URL = "https://avanevis-report-intake.ali-tafakori-b-1381.workers.dev/v1/reports"
MODULES = (
    "app.py", "model_setup.py", "runtime_support.py", "inference_worker.py", "tinyasr_engine.py",
    "tinyasr_native.py", "gpu_projection.py", "support_diagnostics.py", "windows_update.py", "diarization.py",
    "meeting_lab/fusion.py", "meeting_lab/nemotron.py", "meeting_lab/voices.py",
)
STATIC = (
    "app.css", "app.js", "avanevis-icon.png", "background-wave.js", "eslimi.jpg",
    "fonts/OFL-Vazirmatn.txt", "fonts/Vazirmatn.ttf", "interface.js", "live-processor.js",
    "diarization.js", "live.js", "setup.js", "support.js", "update.js",
)


def copy_files(source, destination, names):
    for name in names:
        target = destination / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / name, target)


def build_native(directory, output):
    subprocess.run(["git", "init", "-q", str(directory)], check=True)
    subprocess.run(["git", "-C", str(directory), "remote", "add", "origin", "https://github.com/dkaraush/tinyasr.git"],
                   check=True)
    subprocess.run(["git", "-C", str(directory), "sparse-checkout", "set", "src"], check=True)
    subprocess.run(["git", "-C", str(directory), "fetch", "--depth=1", "--filter=blob:none", "origin",
                    TINYASR_RUNTIME_REVISION], check=True)
    subprocess.run(["git", "-C", str(directory), "checkout", "--detach", "FETCH_HEAD"], check=True)
    revision = subprocess.check_output(["git", "-C", str(directory), "rev-parse", "HEAD"], text=True).strip()
    if revision != TINYASR_RUNTIME_REVISION:
        raise SystemExit("TinyASR source revision did not match.")
    subprocess.run(["rustc", "--crate-type=cdylib", "--crate-name=tinyasr", "--edition=2024",
                    "--cfg", 'feature="std"', "--cfg", 'feature="c-api"', "-C", "opt-level=3",
                    "-C", "lto=thin", "-C", "panic=abort", str(directory / "src/lib.rs"), "-o", str(output)],
                   check=True)


def build(destination):
    if sys.platform != "linux" or platform.machine() != "x86_64" or sys.version_info[:2] != (3, 12):
        raise SystemExit("Build on Ubuntu 24.04 amd64 with Python 3.12.")
    if platform.freedesktop_os_release().get("VERSION_CODENAME") != "noble":
        raise SystemExit("Build on Ubuntu 24.04 (noble).")
    version = json.loads((ROOT / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
    name = "avanevis-pilot"
    destination.mkdir(parents=True, exist_ok=True)
    package = destination / f"{name}_{version}_amd64.deb"
    with tempfile.TemporaryDirectory(prefix="avanevis-linux-") as work:
        work = Path(work)
        stage = work / "package"
        program = stage / "opt" / name
        copy_files(ROOT, program, (*MODULES, "linux_update.py", "LICENSE", "THIRD_PARTY_NOTICES.md",
                                  "release_notes.json", "support/diagnostics-schema.json"))
        (program / "support.json").write_text(json.dumps({"report_url": REPORT_URL}), encoding="utf-8")
        copy_files(ROOT / "static", program / "static", STATIC)
        copy_files(ROOT / "templates", program / "templates", ("index.html", "models.html"))
        copy_files(ROOT / "packaging", program, ("product_start.py",))
        shutil.copyfile(HERE / "launcher.py", program / "launcher.py")
        (program / "launcher.py").chmod(0o755)
        executables = stage / "usr/bin"
        executables.mkdir(parents=True)
        # A relative symlink also works when a package is extracted for inspection.
        (executables / name).symlink_to(f"../../opt/{name}/launcher.py")

        copy_files(HERE, stage / "usr/share/applications", ("avanevis-pilot.desktop",))
        icons = stage / "usr/share/icons/hicolor/256x256/apps"
        icons.mkdir(parents=True)
        shutil.copyfile(ROOT / "static/avanevis-icon.png", icons / f"{name}.png")
        docs = stage / "usr/share/doc" / name
        copy_files(HERE, docs, ("README.md", "copyright"))
        stage_tinyasr(program)
        build_native(work / "tinyasr-source", program / "tinyasr-runtime/libtinyasr.so")
        subprocess.run([sys.executable, "-m", "pip", "install", "--no-compile", "--only-binary=:all:",
                        "--target", str(program / "libraries"), "-r", str(ROOT / "requirements.txt")], check=True)
        meta = stage / "DEBIAN"
        meta.mkdir()
        (meta / "control").write_text(
            f"Package: {name}\nVersion: {version}\nArchitecture: amd64\n"
            "Depends: python3 (>= 3.12), python3 (<< 3.13), libstdc++6, libgomp1, xdg-utils\n"
            "Maintainer: AvaNevis Project\n"
            "Section: sound\nPriority: optional\n"
            "Description: Local audio and video transcription for Ubuntu 24.04\n"
            " AvaNevis Pilot runs locally and opens its Persian interface in a browser.\n",
            encoding="utf-8",
        )
        subprocess.run(["dpkg-deb", "--root-owner-group", "-Zxz", "--build", str(stage), str(package)], check=True)

    with package.open("rb") as stream:
        checksum = hashlib.file_digest(stream, "sha256").hexdigest()
    (destination / "SHA256SUMS.txt").write_text(f"{checksum}  {package.name}\n", encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    build(parser.parse_args().output.resolve())
