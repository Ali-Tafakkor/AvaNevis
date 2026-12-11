"""Prepare the pinned native engine without downloading model weights."""

from pathlib import Path
import subprocess
import tempfile


UPSTREAM = "https://github.com/dkaraush/tinyasr.git"
REVISION = "9511b37225efa610c9b7c7740d735c81f3fd03aa"
DESTINATION = Path(__file__).resolve().parent / "vendor" / f"tinyasr-{REVISION[:7]}"


def git(path: Path, *args: str, capture: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", "-C", str(path), *args], check=True, capture_output=capture, text=True
    )


def verify_source(path: Path) -> None:
    required = ("Cargo.toml", "LICENSE", "include/tinyasr.h", "src/lib.rs")
    if not (path / ".git").is_dir() or not all((path / name).is_file() for name in required):
        raise SystemExit(f"TinyASR source checkout is incomplete at {path}")
    revision = git(path, "rev-parse", "HEAD", capture=True).stdout.strip()
    if revision != REVISION:
        raise SystemExit(f"TinyASR source at {path} is {revision}, expected {REVISION}")
    status = git(path, "status", "--porcelain", "--untracked-files=no", capture=True)
    if status.stdout.strip():
        raise SystemExit(f"TinyASR has tracked changes at {path}")


def main() -> None:
    if not DESTINATION.exists():
        DESTINATION.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="tinyasr-", dir=DESTINATION.parent) as temp:
            checkout = Path(temp) / "source"
            checkout.mkdir()
            git(checkout, "init", "--quiet")
            git(checkout, "remote", "add", "origin", UPSTREAM)
            git(checkout, "sparse-checkout", "set", "--cone", "include", "src")
            git(checkout, "fetch", "--no-tags", "--depth=1", "--filter=blob:none", "origin", REVISION)
            git(checkout, "checkout", "--quiet", "--detach", REVISION)
            verify_source(checkout)
            checkout.rename(DESTINATION)
    verify_source(DESTINATION)
    print(DESTINATION)


if __name__ == "__main__":
    main()
