"""Build the Windows installer from the project's embedded x64 Python environment."""
from __future__ import annotations

import argparse
import hashlib
import importlib.metadata as metadata
import json
import py_compile
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from urllib.request import urlopen
from urllib.parse import urlsplit

from packaging.requirements import Requirement
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ROOT / "packaging"
sys.path.insert(0, str(ROOT))
from model_setup import CATALOG, DIARIZATION_PACKAGE, TINYASR_RUNTIME_REVISION, verify_file
from windows_update import installed_changes

VERSION = json.loads((ROOT / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
WEBVIEW2_SDK = "1.0.3912.50"
WEBVIEW2_SHA256 = "8dd696301d8e5ad8389f26b636329bbf35754b793974e82168b1f6dda234eb07"
MODELS = {"nava-ct2": "nava-ct2", "givia-persian-turbo": "faster-whisper-large-v3-turbo-persian"}
TINYASR_RUNTIME = {
    "tinyasr.wasm": ("web/tinyasr.wasm", 753167, "ef3850040ecbe7a8bddca33b6329f5614d516246224b0dbefcd0df827918c3cf"),
    "tinyasr-mt.wasm": ("web/tinyasr-mt.wasm", 795542, "0bbc879d1ae18945d96794e90379cb745122ee1c33574136558209068214bf3b"),
    "LICENSE": ("LICENSE", 35149, "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986"),
}


def copy_dependencies(libraries: Path) -> None:
    source = ROOT / ".venv" / "Lib" / "site-packages"
    pending = ["flask", "waitress", "faster-whisper", "fpdf2", "uharfbuzz", "httpx", "sherpa-onnx",
               "wasmtime", "onnxruntime"]
    copied = set()
    resolved = []
    while pending:
        distribution = metadata.distribution(pending.pop())
        name = distribution.metadata["Name"]
        if name in copied:
            continue
        copied.add(name)
        resolved.append(f"{name}=={distribution.version}")
        for dependency in distribution.requires or ():
            requirement = Requirement(dependency)
            if requirement.marker is None or requirement.marker.evaluate({"extra": ""}):
                pending.append(requirement.name)
        for item in distribution.files or ():
            if (".." in item.parts or "__pycache__" in item.parts or item.suffix == ".pyc"
                    or item.as_posix() == "ctranslate2/cudnn64_9.dll"):
                continue
            original = source / item
            if original.is_file():
                target = libraries / item
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(original, target)
    (libraries.parent / "dependency-versions.txt").write_text("\n".join(sorted(resolved)) + "\n")


def make_icon(path: Path) -> None:
    with Image.open(ROOT / "static" / "avanevis-icon.png") as icon:
        icon.save(path, sizes=[(size, size) for size in (16, 24, 32, 40, 48, 64, 96, 128, 256)])


def stage_webview2(stage: Path) -> list[Path]:
    name = f"microsoft.web.webview2.{WEBVIEW2_SDK}.nupkg"
    package = ROOT / "tmp" / name
    if not verify_file(package, package.stat().st_size if package.is_file() else 0, WEBVIEW2_SHA256):
        url = f"https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/{WEBVIEW2_SDK}/{name}"
        with tempfile.TemporaryDirectory(prefix="webview2-", dir=package.parent) as download:
            received = Path(download) / name
            with urlopen(url, timeout=30) as source, received.open("wb") as destination:
                shutil.copyfileobj(source, destination)
            if not verify_file(received, received.stat().st_size, WEBVIEW2_SHA256):
                raise SystemExit("The Microsoft WebView2 SDK package did not match the expected hash.")
            received.replace(package)
    assemblies = [stage / f"Microsoft.Web.WebView2.{name}.dll" for name in ("Core", "WinForms")]
    entries = {assembly: f"lib/net462/{assembly.name}" for assembly in assemblies}
    entries[stage / "WebView2Loader.dll"] = "build/native/x64/WebView2Loader.dll"
    entries[stage / "WebView2-SDK-LICENSE.txt"] = "LICENSE.txt"
    with zipfile.ZipFile(package) as archive:
        for target, source in entries.items():
            with archive.open(source) as asset, target.open("wb") as output:
                shutil.copyfileobj(asset, output)
    return assemblies


def stage_tinyasr(stage: Path) -> None:
    cache = ROOT / "tmp" / "tinyasr-runtime" / TINYASR_RUNTIME_REVISION
    cache.mkdir(parents=True, exist_ok=True)
    target = stage / "tinyasr-runtime"
    target.mkdir()
    for name, (upstream, size, digest) in TINYASR_RUNTIME.items():
        cached = cache / name
        if not verify_file(cached, size, digest):
            url = f"https://raw.githubusercontent.com/dkaraush/tinyasr/{TINYASR_RUNTIME_REVISION}/{upstream}"
            with urlopen(url, timeout=30) as response:
                data = response.read(size + 1)
            if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
                raise SystemExit(f"TinyASR runtime file did not match the catalog: {name}")
            with tempfile.TemporaryDirectory(prefix="tinyasr-", dir=cache) as download:
                path = Path(download) / name
                path.write_bytes(data)
                path.replace(cached)
        shutil.copy2(cached, target / name)
    (target / "SOURCE.txt").write_text(
        f"TinyASR, GPL-3.0-or-later\nhttps://github.com/dkaraush/tinyasr/tree/{TINYASR_RUNTIME_REVISION}\n",
        encoding="ascii",
    )


def stage_program(stage: Path, crt_dir: Path | None, version: str, report_url: str | None = None,
                  pilot: bool = False, tinyasr_native: Path | None = None) -> None:
    if not installed_changes(ROOT, version):
        raise SystemExit(f"Add user-facing changes for {version} to release_notes.json before building.")
    shutil.copy2(ROOT / "release_notes.json", stage)
    runtime = stage / "runtime"
    shutil.copytree(ROOT / ".runtime", runtime, ignore=shutil.ignore_patterns("__pycache__", "*.pyc"))
    (runtime / "python313._pth").write_text("python313.zip\n.\n..\n..\\libraries\n", encoding="ascii")
    for source in (ROOT / "app.py", ROOT / "model_setup.py", ROOT / "runtime_support.py",
                   ROOT / "inference_worker.py", ROOT / "tinyasr_engine.py", ROOT / "windows_update.py",
                   ROOT / "tinyasr_native.py", ROOT / "gpu_projection.py", ROOT / "d3d_projection.py",
                   ROOT / "cuda_projection.py", ROOT / "support_diagnostics.py", ROOT / "diarization.py",
                   SOURCES / "product_start.py"):
        py_compile.compile(str(source), cfile=str(stage / source.with_suffix(".pyc").name),
                           dfile=source.name, doraise=True)
    (stage / "meeting_lab").mkdir()
    for module in ("nemotron", "voices", "fusion"):
        source = ROOT / "meeting_lab" / f"{module}.py"
        py_compile.compile(str(source), cfile=str(stage / "meeting_lab" / f"{module}.pyc"),
                           dfile=f"meeting_lab/{module}.py", doraise=True)
    (stage / "support.json").write_text(json.dumps({"report_url": report_url}), encoding="utf-8")
    (stage / "support").mkdir()
    shutil.copy2(ROOT / "support" / "diagnostics-schema.json", stage / "support")
    shutil.copy2(ROOT / "LICENSE", stage / "AvaNevis-LICENSE.txt")
    shutil.copy2(ROOT / "THIRD_PARTY_NOTICES.md", stage)
    shutil.copy2(SOURCES / "راهنمای آوانویس.txt", stage)
    shutil.copy2(SOURCES / "AvaNevis.exe.config", stage)
    for folder in ("static", "templates"):
        shutil.copytree(ROOT / folder, stage / folder)
    copy_dependencies(stage / "libraries")
    stage_tinyasr(stage)
    if tinyasr_native:
        target = stage / "tinyasr-runtime"
        for name in ("tinyasr.dll", "projection.cso", "projection.ptx", "projection-sm75.cubin"):
            shutil.copy2(tinyasr_native / name, target / name)
        with (target / "SOURCE.txt").open("a", encoding="ascii") as notice:
            notice.write("AvaNevis encoder adapter and shaders: packaging/tinyasr_cuda in the AvaNevis source.\n")
        smoke = ("import ctypes, tinyasr_native; "
                 "engine = ctypes.CDLL(str(tinyasr_native.RUNTIME_DIR / 'tinyasr.dll')); "
                 "assert engine.tinyasr_version() == 9 and engine.avanevis_set_projection")
        subprocess.run([str(runtime / "python.exe"), "-B", "-c", smoke], cwd=stage, check=True)
    if crt_dir:
        for item in crt_dir.glob("*.dll"):
            if item.name.startswith(("msvcp140", "vcruntime140", "concrt140")) and "_clr" not in item.name:
                shutil.copy2(item, runtime)
        if not (runtime / "msvcp140.dll").is_file():
            raise SystemExit("The supplied C++ redistributable folder does not contain msvcp140.dll.")
    icon = stage / "AvaNevis-Wave.ico"
    make_icon(icon)
    webview2_assemblies = stage_webview2(stage)
    assembly = stage.parent / "AssemblyVersion.cs"
    assembly.write_text(
        '[assembly: System.Reflection.AssemblyTitle("AvaNevis")]\n'
        '[assembly: System.Reflection.AssemblyProduct("AvaNevis")]\n'
        f'[assembly: System.Reflection.AssemblyVersion("{version}.0")]\n',
        encoding="ascii",
    )
    from os import environ
    compiler = Path(environ["WINDIR"]) / "Microsoft.NET/Framework64/v4.0.30319/csc.exe"
    automation = compiler.parent / "WPF"
    subprocess.run([str(compiler), "/nologo", "/target:winexe", "/platform:x64", "/optimize+",
                    "/codepage:65001", "/reference:System.Windows.Forms.dll", "/reference:System.Drawing.dll",
                    "/reference:System.Web.Extensions.dll",
                    *(f"/reference:{automation / name}" for name in
                      ("UIAutomationClient.dll", "UIAutomationTypes.dll", "WindowsBase.dll")),
                    *(["/define:AVANEVIS_PILOT"] if pilot else []),
                    *(f"/reference:{path}" for path in webview2_assemblies),
                    f"/win32icon:{icon}", f"/win32manifest:{SOURCES / 'AvaNevis.manifest'}", f"/out:{stage / 'AvaNevis.exe'}",
                    str(SOURCES / "Launcher.cs"), str(SOURCES / "DesktopWindow.cs"),
                    str(SOURCES / "DirectTyping.cs"), str(SOURCES / "GlobalShortcut.cs"), str(assembly)], check=True)
    subprocess.run([str(compiler), "/nologo", "/target:winexe", "/platform:x64", "/optimize+",
                    "/codepage:65001", "/reference:System.Windows.Forms.dll", f"/win32icon:{icon}",
                    f"/out:{stage / 'AvaNevis-Update.exe'}", str(SOURCES / "UpdateRunner.cs")], check=True)
    subprocess.run([str(runtime / "python.exe"), "-B", "-c",
                    "import av, faster_whisper, flask, fpdf, httpx, onnxruntime, uharfbuzz, waitress, wasmtime; "
                    "from meeting_lab import nemotron, voices, fusion; from importlib.util import find_spec; "
                    "assert all(find_spec(name).origin.endswith('.pyc') for name in "
                    "('product_start', 'app', 'model_setup', 'runtime_support', 'inference_worker', "
                    "'tinyasr_engine', 'windows_update', 'diarization', 'meeting_lab.nemotron', "
                    "'meeting_lab.voices', 'meeting_lab.fusion'))"],
                   cwd=stage, check=True)
    subprocess.run([str(runtime / "python.exe"), "-B", "-c",
                    "from sherpa_onnx import OfflineRecognizer, OnlineRecognizer; "
                    "assert callable(OfflineRecognizer.from_nemo_ctc) and callable(OnlineRecognizer.from_transducer)"],
                   cwd=stage, check=True)


def package_models(destination: Path) -> None:
    for key, folder in MODELS.items():
        info = CATALOG[key]
        source = ROOT / "models" / folder
        for name, (size, digest) in info["files"].items():
            if not verify_file(source / name, size, digest):
                raise SystemExit(f"Model file differs from the catalog: {folder}/{name}")
        output = destination / info["archive"]
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_STORED) as archive:
            for name in info["files"]:
                archive.write(source / name, name)
            changes = "Upstream CTranslate2 export, packaged as ZIP." if key == "nava-ct2" else "Converted from the upstream checkpoint to CTranslate2 INT8 and packaged as ZIP."
            archive.writestr("MODEL-NOTICE.txt", f"{key}\nSource: {info['source']}\nLicense: {info['license']}\n{changes}\n")
            archive.write(SOURCES / ("Nava-LICENSE.txt" if key == "nava-ct2" else "Givia-LICENSE.txt"), "LICENSE.txt")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--iscc", required=True, type=Path)
    parser.add_argument("--farsi-messages", required=True, type=Path)
    parser.add_argument("--crt-dir", type=Path, help="Licensed app-local x64 Microsoft C++ redistributable DLL folder.")
    parser.add_argument("--output", type=Path, default=ROOT / "dist")
    parser.add_argument("--version", default=VERSION, help="Three-part version used in setup and the launcher.")
    parser.add_argument("--report-url", help="HTTPS address of the optional private diagnostic intake.")
    parser.add_argument("--pilot", action="store_true", help="Isolated installer identity for local verification.")
    parser.add_argument("--models", action="store_true", help="Also build optional online-independent model ZIPs.")
    parser.add_argument("--tinyasr-native", type=Path, required=True,
                        help="Output folder from packaging/tinyasr_cuda/build.py.")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version):
        parser.error("--version must be major.minor.patch")
    if args.report_url:
        try:
            report_url = urlsplit(args.report_url)
            if (report_url.scheme != "https" or not report_url.hostname or report_url.username
                    or report_url.password or report_url.query or report_url.fragment):
                parser.error("--report-url must be an HTTPS endpoint without credentials, query, or fragment")
            host = report_url.hostname.rstrip(".")
            if host == "example" or host.endswith(".example"):
                parser.error("--report-url uses a documentation placeholder. Use the actual report receiver.")
        except ValueError:
            parser.error("--report-url is invalid")
    destination = args.output.resolve()
    if args.pilot and destination == (ROOT / "dist").resolve():
        parser.error("Use a separate --output for pilot builds.")
    destination.mkdir(parents=True, exist_ok=True)
    work = ROOT / "tmp"
    work.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="whisper-build-", dir=work) as build:
        stage = Path(build) / "payload"
        stage.mkdir()
        stage_program(stage, args.crt_dir, args.version, args.report_url, args.pilot, args.tinyasr_native)
        defines = ["/DPilot=1"] if args.pilot else []
        subprocess.run([str(args.iscc.resolve()), "/Qp", *defines, f"/DProductVersion={args.version}",
                        f"/DStage={stage}",
                        f"/DDestination={destination}", f"/DFarsiMessages={args.farsi_messages.resolve()}",
                        str(SOURCES / "windows.iss")], check=True)
    if args.models:
        package_models(destination)
    shutil.copy2(SOURCES / "راهنمای آوانویس.txt", destination)
    artifacts = [destination / f"AvaNevis-{args.version}-Windows-x64-{'Pilot-' if args.pilot else ''}Setup.exe"]
    if args.models:
        artifacts.extend(destination / model["archive"] for key, model in CATALOG.items()
                         if key != DIARIZATION_PACKAGE and model.get("github", True))
    checksums = []
    for item in artifacts:
        with item.open("rb") as stream:
            checksums.append(f"{hashlib.file_digest(stream, 'sha256').hexdigest()}  {item.name}")
    (destination / "SHA256SUMS.txt").write_text("\n".join(checksums) + "\n", encoding="ascii")


if __name__ == "__main__":
    main()
