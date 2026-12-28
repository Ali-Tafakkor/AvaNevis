#!/usr/bin/python3 -s
"""Start the Unix desktop Pilot using its own authenticated local browser session."""

import argparse
import fcntl
import json
import os
import re
import secrets
import signal
import subprocess
import sys
import time
import webbrowser
from pathlib import Path
from urllib.error import URLError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


PROGRAM = Path(__file__).resolve().parent
NAME = "avanevis-pilot"
LOCAL_ADDRESS = re.compile(r"http://127\.0\.0\.1:[1-9][0-9]{0,4}")


def profile_dir():
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Application Support" / "AvaNevis Pilot"
    base = Path(os.environ.get("XDG_DATA_HOME", ""))
    if not base.is_absolute():
        base = Path.home() / ".local" / "share"
    return base / NAME


class LocalHealthRequest(HTTPRedirectHandler):
    """Keep the launch header on the single loopback endpoint selected by the launcher."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def wait_for_endpoint(endpoint, *, process=None, expected=None):
    opener = build_opener(ProxyHandler({}), LocalHealthRequest())
    deadline = time.monotonic() + 35
    while time.monotonic() < deadline and (process is None or process.poll() is None):
        try:
            address, token = endpoint.read_text(encoding="ascii").splitlines()
            if (LOCAL_ADDRESS.fullmatch(address) and re.fullmatch(r"[a-f0-9]{64}", token)
                    and (expected is None or token == expected)):
                request = Request(address + "/api/health", headers={"X-Whisper-Launch": token})
                with opener.open(request, timeout=1) as response:
                    health = json.load(response)
                if health.get("service") == "local-whisper" and health.get("ok"):
                    return f"{address}/open?key={token}"
        except (OSError, URLError, ValueError):
            pass
        time.sleep(0.15)
    raise RuntimeError("آوانویس آماده نشد. گزارش راه‌اندازی را در پوشهٔ logs بررسی کنید.")


def open_interface(address, no_browser):
    if not no_browser and not webbrowser.open(address):
        raise RuntimeError("مرورگر پیش‌فرض باز نشد. تنظیمات مرورگر سیستم را بررسی کنید.")


def launch(no_browser, profile=None):
    os.umask(0o077)
    profile = profile.resolve() if profile else profile_dir()
    profile.mkdir(parents=True, exist_ok=True)
    endpoint = profile / "endpoint"
    with (profile / "launcher.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            open_interface(wait_for_endpoint(endpoint), no_browser)
            return 0

        endpoint.unlink(missing_ok=True)
        token = secrets.token_hex(32)
        version = json.loads((PROGRAM / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
        environment = dict(os.environ, AVANEVIS_PILOT="1", WHISPER_PRODUCT_VERSION=version,
                           WHISPER_PRODUCT_HOME=str(profile), WHISPER_LAUNCH_TOKEN=token,
                           PYTHONPATH=os.pathsep.join(map(str, (PROGRAM, PROGRAM / "libraries"))),
                           PYTHONNOUSERSITE="1", PYTHONDONTWRITEBYTECODE="1")
        with subprocess.Popen([sys.executable, "-B", "-m", "product_start"], env=environment,
                              cwd=PROGRAM, start_new_session=True) as process:
            try:
                address = wait_for_endpoint(endpoint, process=process, expected=token)
                open_interface(address, no_browser)
                return process.wait()
            finally:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                # Fallback if the supervisor was interrupted before cleanup.
                # The profile lock is still held here.
                try:
                    _, session = endpoint.read_text(encoding="ascii").splitlines()
                    if session == token:
                        endpoint.unlink(missing_ok=True)
                except (OSError, ValueError):
                    pass


def main():
    parser = argparse.ArgumentParser(description="AvaNevis Pilot")
    parser.add_argument("--no-browser", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--profile", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    try:
        return launch(args.no_browser, args.profile)
    except (OSError, RuntimeError) as error:
        print(error, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
