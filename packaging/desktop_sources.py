"""Read-only review of desktop source candidates. Never stage, publish or change Git."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import stat
import sys
import zipfile

if __name__ == "__main__":
    # The embedded Windows Python does not add the script directory to sys.path.
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from desktop_payload import (MODULES, PLATFORM_MODULES, STATIC, TEMPLATES, WINDOWS_STATIC,
                             check_content, checked_file)


ROOT = Path(__file__).resolve().parents[1]
# Use paths, never recursive globs, when reading the working checkout. The installer
# manifest is separate. This list is for an independently reviewed source handoff.
COMMON = (
    "LICENSE", "THIRD_PARTY_NOTICES.md", "requirements.txt", "release_notes.json",
    "support/diagnostics-schema.json", "packaging/product_start.py",
    "packaging/desktop_payload.py", "packaging/desktop_sources.py",
    # Unix builders also import the pinned TinyASR staging function from this file.
    "packaging/build_windows.py",
    "tests/test_model_setup.py", "tests/test_desktop_transfers.py", "tests/test_desktop_speakers.py",
    "tests/test_live_naming.py", "tests/test_workspace_archive.py", "tests/test_desktop_logs.py",
    "tests/desktop_design_qa.cjs", "tests/desktop_workspaces.cjs",
    "tests/desktop_upgrade.py", "tests/desktop_media.py", "tests/test_desktop_resilience.py",
    "tests/desktop_models.py", "tests/desktop_extended.py",
    "tests/test_app.py", "tests/test_live_recovery.cjs",
)
WINDOWS = (
    "README_FA.md", "install.ps1", "verify_install.py", "start-whisper.ps1", "Open-Whisper.cmd",
    "packaging/AvaNevis.manifest", "packaging/AvaNevis.exe.config", "packaging/windows.iss",
    "packaging/DesktopWindow.cs", "packaging/DirectTyping.cs", "packaging/Launcher.cs",
    "packaging/UpdateRunner.cs", "packaging/GlobalShortcut.cs", "packaging/راهنمای آوانویس.txt",
    "packaging/Givia-LICENSE.txt", "packaging/Nava-LICENSE.txt",
    "packaging/tinyasr_cuda/build.py", "packaging/tinyasr_cuda/encoder_projection.rs",
    "packaging/tinyasr_cuda/projection.cu", "packaging/tinyasr_cuda/projection.hlsl",
    "tests/test_windows_update.py", "tests/windows_upgrade.ps1", "tests/desktop_offline.py",
    "tests/test_desktop_recovery.py", "tests/desktop_checkpoint_smoke.py", "tests/desktop_damaged_audio_smoke.py",
    "tests/desktop_model_switch_smoke.py", "tests/desktop_upgrade_browser.cjs", "tests/desktop_queue_pilot.cjs",
    "tests/desktop_live_naming.cjs", "tests/windows_product_smoke.py", "tests/desktop_tray_smoke.py",
    "tests/DesktopTraySmoke.cs", "tests/WindowsTypingChecks.cs", "tests/desktop_speaker_ui.cjs", "tests/desktop_pilot_204.py",
)
UNIX = (
    "packaging/linux/build.py", "packaging/linux/avanevis-pilot.desktop", "packaging/linux/copyright",
    "packaging/linux/README.md", "packaging/macos/build.py", "packaging/macos/launcher.c",
    "packaging/macos/README.md", "tests/linux_smoke.py", "tests/test_linux_update.py",
    "tests/test_macos_update.py", "tests/test_desktop_privacy.py",
    "tests/test_runtime_support.py", "packaging/UNIX_FEASIBILITY_FA.md",
)


def source_paths(target):
    if target not in ("all", "windows", "unix"):
        raise ValueError("Unknown desktop source target.")
    names = set(COMMON + MODULES)
    names.update("static/" + name for name in STATIC)
    names.update("templates/" + name for name in TEMPLATES)
    if target != "unix":
        names.update(PLATFORM_MODULES["windows"] + WINDOWS)
        names.update("static/" + name for name in WINDOWS_STATIC)
    if target != "windows":
        names.update(PLATFORM_MODULES["linux"] + PLATFORM_MODULES["macos"] + UNIX)
    return sorted(names)


def inventory(root, target):
    checked = {}
    for name in source_paths(target):
        path = checked_file(root, name)
        check_content(path)
        with path.open("rb") as stream:
            checked[name] = (path.stat().st_size, hashlib.file_digest(stream, "sha256").digest())
    return checked


def verify_tree(directory, expected):
    """Compare a separate, clean staging directory, never a working Git checkout."""
    if not directory.is_dir() or directory.is_symlink() or directory.is_junction():
        raise ValueError("Expected an ordinary staging directory.")
    parents = {p.as_posix() for name in expected for p in Path(name).parents}
    found = set()
    for path in directory.rglob("*"):
        name = path.relative_to(directory).as_posix()
        if path.is_symlink() or path.is_junction():
            raise ValueError("Links are not accepted in the source candidate.")
        if path.is_dir() and name in parents:
            continue
        if name not in expected or not path.is_file():
            raise ValueError("Unexpected content in the source candidate.")
        size, digest = expected[name]
        with checked_file(directory, name).open("rb") as stream:
            if path.stat().st_size != size or hashlib.file_digest(stream, "sha256").digest() != digest:
                raise ValueError(f"Source differs from reviewed file: {name}")
        found.add(name)
    if found != set(expected):
        raise ValueError("Incomplete source candidate.")


def verify_zip(archive, expected, version):
    """Check a single versioned root and every file in place, without extraction."""
    prefix = f"AvaNevis-{version}/"
    found = set()
    with zipfile.ZipFile(archive) as source:
        if source.comment:
            raise ValueError("Unexpected archive comment.")
        for item in source.infolist():
            name = item.filename.removeprefix(prefix)
            if (not item.filename.startswith(prefix) or name not in expected or name in found
                    or item.orig_filename != item.filename or item.comment or item.extra
                    or item.flag_bits & 1 or stat.S_IFMT(item.external_attr >> 16) not in (0, stat.S_IFREG)):
                raise ValueError("Unexpected or duplicate entry in the source ZIP.")
            size, digest = expected[name]
            if item.file_size != size:
                raise ValueError(f"Source size mismatch: {name}")
            with source.open(item) as stream:
                if hashlib.file_digest(stream, "sha256").digest() != digest:
                    raise ValueError(f"Source differs from reviewed file: {name}")
            found.add(name)
    if found != set(expected):
        raise ValueError("Incomplete source ZIP.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", choices=("all", "windows", "unix"), default="all")
    parser.add_argument("--list", action="store_true", help="Show the reviewed relative file names.")
    candidate = parser.add_mutually_exclusive_group()
    candidate.add_argument("--tree", type=Path, help="Check a clean source directory without Git metadata.")
    candidate.add_argument("--zip", type=Path, help="Check a versioned desktop source ZIP without extracting it.")
    args = parser.parse_args()
    version = json.loads((ROOT / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        parser.error("Unexpected desktop version.")
    try:
        expected = inventory(ROOT, args.target)
        if args.tree:
            verify_tree(args.tree, expected)
        if args.zip:
            verify_zip(args.zip, expected, version)
    except ValueError as exc:
        parser.error(str(exc))
    except (OSError, zipfile.BadZipFile, RuntimeError) as exc:
        parser.error(f"Cannot verify source candidate ({type(exc).__name__}).")
    if args.list:
        if hasattr(sys.stdout, "reconfigure"):
            sys.stdout.reconfigure(encoding="utf-8")
        print("\n".join(expected))
    subject = "candidate" if args.tree or args.zip else "inventory only"
    print(f"Desktop {version} {args.target}: {len(expected)} reviewed files ({subject}).")


if __name__ == "__main__":
    main()
