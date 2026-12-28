"""Download verified AvaNevis releases from the public distribution repository."""
from __future__ import annotations

import hashlib
import os
import re
import shutil
import subprocess
import sys
import threading
from pathlib import Path
from desktop_download import InvalidDownload, github_limit_message, retry, transfer

import httpx

from runtime_support import MIB, read_json, write_json


REPOSITORY = "Ali-Tafakkor/AvaNevis-Downloads"
API = f"https://api.github.com/repos/{REPOSITORY}/releases"
DOWNLOAD = f"https://github.com/{REPOSITORY}/releases/download/"
HOSTS = {"github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}
MAX_BYTES = 350 * MIB
STATUS = {
    "success": "به‌روزرسانی نصب شد.",
    "failed": "نصب به‌روزرسانی کامل نشد. بعداً دوباره تلاش کنید.",
    "reboot": "برای تکمیل نصب، ویندوز را دوباره راه‌اندازی کنید.",
}


class UpdateError(Exception):
    pass


def version_tuple(value: str) -> tuple[int, int, int]:
    if not re.fullmatch(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}", value):
        raise ValueError("Invalid release version")
    return tuple(map(int, value.split(".")))


def release_notes(value: str) -> str:
    checksum = re.compile(
        r"(?im)^[ \t]*(?:#{1,6}[ \t]+)?(?:\*\*)?SHA[-‑ ]?256(?:\*\*)?:?[ \t]*"
        r"(?:\r?\n[ \t]*)*(?:```[^\r\n]*\r?\n[ \t]*)?`?[0-9a-f]{64}`?[ \t]*"
        r"(?:\r?\n[ \t]*```[ \t]*)?(?=\r?$)"
    )
    return checksum.sub("", value).strip()[:2400]


def installed_changes(install: Path, version: str) -> list[str]:
    data = read_json(install / "release_notes.json")
    changes = data.get("unix_changes", data.get("changes")) if sys.platform in {"linux", "darwin"} else data.get("changes")
    if data.get("version") == version and isinstance(changes, list) and 1 <= len(changes) <= 12:
        if all(isinstance(item, str) and item.strip() and len(item) <= 500 for item in changes):
            return changes
    return []


def candidate(release: dict, current: str, pilot: bool, *, mac_arch: str | None = None,
              linux_arch: str | None = None) -> dict | None:
    if not isinstance(release, dict) or release.get("draft") or (release.get("prerelease") and not pilot):
        return None
    tag = release.get("tag_name")
    prefix = "macos-v" if mac_arch else "linux-v" if linux_arch else "v"
    if not isinstance(tag, str) or not tag.startswith(prefix):
        return None
    try:
        version = tag[len(prefix):]
        if version_tuple(version) <= version_tuple(current):
            return None
    except ValueError:
        return None
    if mac_arch:
        if mac_arch not in {"arm64", "x86_64"}:
            return None
        name = f"AvaNevis-{version}-macOS-{mac_arch}{'-Pilot' if pilot else ''}.dmg"
    elif linux_arch:
        if linux_arch != "x86_64" or not pilot:
            return None
        name = f"avanevis-pilot_{version}_amd64.deb"
    else:
        name = f"AvaNevis-{version}-Windows-x64-{'Pilot-' if pilot else ''}Setup.exe"
    url = f"{DOWNLOAD}{tag}/{name}"
    for asset in release.get("assets", []):
        if asset.get("name") != name or asset.get("browser_download_url") != url:
            continue
        size = asset.get("size")
        if type(size) is not int or not 0 < size <= MAX_BYTES:
            return None
        digest = re.fullmatch(r"sha256:([0-9a-f]{64})", str(asset.get("digest", "")).lower())
        if digest:
            return {"version": version, "name": name, "url": url, "size": size, "sha256": digest[1],
                    "notes": release_notes(str(release.get("body") or ""))}
    return None


def partial_identity(item):
    return {key: item[key] for key in ("name", "size", "sha256", "version")}


def verified_installer(destination: Path, item: dict) -> bool:
    """Only reuse a complete package matching a fresh public release digest."""
    try:
        if not destination.is_file() or destination.is_symlink():
            return False
        with destination.open("rb") as stream:
            return (os.fstat(stream.fileno()).st_size == item["size"] and
                    hashlib.file_digest(stream, "sha256").hexdigest() == item["sha256"])
    except OSError:
        return False


def saved_bytes(destination, item):
    partial = destination.with_suffix(".part")
    if read_json(partial.with_suffix(".part.json")) != partial_identity(item):
        return 0
    try:
        size = partial.stat().st_size
        return size if 0 < size <= item["size"] else 0
    except OSError:
        return 0


def discard_partial(destination):
    partial = destination.with_suffix(".part")
    partial.unlink(missing_ok=True)
    partial.with_suffix(".part.json").unlink(missing_ok=True)


def download_update(client: httpx.Client, item: dict, destination: Path, cancelled: threading.Event,
                    progress, *, paused=None, on_retry=None, lock=None) -> None:
    partial = destination.with_suffix(".part")
    marker = partial.with_suffix(".part.json")

    def check():
        if cancelled.is_set():
            raise UpdateError("دریافت به‌روزرسانی لغو شد.")
        if paused is not None and paused.is_set():
            raise UpdateError("دریافت به‌روزرسانی متوقف شد.")

    try:
        check()
        offset = saved_bytes(destination, item)
        if not offset:
            discard_partial(destination)
            write_json(marker, partial_identity(item))
        if offset != item["size"]:
            transfer(client, item["url"], partial, item["size"], progress, check,
                     hosts=HOSTS, on_retry=on_retry)
        check()
        with partial.open("rb") as stream:
            valid = (os.fstat(stream.fileno()).st_size == item["size"]
                     and hashlib.file_digest(stream, "sha256").hexdigest() == item["sha256"])
        if not valid:
            discard_partial(destination)
            raise UpdateError("فایل با نسخهٔ رسمی مطابقت نداشت و کنار گذاشته شد. دوباره دریافت کنید.")
        with lock or threading.Lock():
            check()
            partial.replace(destination)
            marker.unlink(missing_ok=True)
    except InvalidDownload as exc:
        raise UpdateError(str(exc)) from exc
    finally:
        if cancelled.is_set():
            discard_partial(destination)


class ReleaseUpdate:
    installer_name = "setup.exe"
    mac_arch = None
    linux_arch = None

    def __init__(self, root: Path, install: Path, version: str, pilot: bool, diagnostic=None):
        self.root = root
        self.install = install
        self.version = version
        self.pilot = pilot
        self.diagnostic = diagnostic
        self.folder = root / "updates"
        self.setup = self.folder / self.installer_name
        self.changes = installed_changes(install, version)
        self.lock = threading.RLock()
        self.cancelled = threading.Event()
        self.paused = threading.Event()
        self.item: dict | None = None
        self.state = "idle"
        self.message = ""
        self.received = 0
        self.result = ""
        try:
            code = (self.folder / "result.txt").read_text(encoding="ascii").strip()
            self.result = STATUS.get(code, "")
            (self.folder / "result.txt").unlink(missing_ok=True)
            if code in STATUS:
                self.report("failed" if code == "failed" else "completed", "install")
        except OSError:
            pass

    def report(self, event, phase, error=None):
        if self.diagnostic:
            if isinstance(error, httpx.HTTPStatusError):
                self.diagnostic("update", event, phase, error="http_status", http_status=error.response.status_code)
            else:
                reason = "network" if isinstance(error, httpx.HTTPError) else "io_error" if isinstance(error, OSError) else error
                self.diagnostic("update", event, phase, error=reason if isinstance(reason, str) else None)

    def whats_new(self) -> list[str]:
        if not self.changes:
            return []
        with self.lock:
            if read_json(self.folder / "release-notes-seen.json").get("version") == self.version:
                return []
            try:
                with (self.install / "upgraded-version.txt").open(encoding="ascii") as marker:
                    upgraded = marker.read(32)
            except (OSError, UnicodeError):
                return []
            return self.changes if upgraded.strip() == self.version else []

    def acknowledge_changes(self, version: str) -> None:
        if version != self.version:
            raise UpdateError("این یادداشت برای نسخهٔ نصب‌شده نیست.")
        with self.lock:
            if self.whats_new():
                write_json(self.folder / "release-notes-seen.json", {"version": version})

    def public(self) -> dict:
        with self.lock:
            return {"state": self.state, "message": self.message, "result": self.result,
                    "received": self.received, "current": self.version,
                    "stopping": self.state == "downloading" and (self.cancelled.is_set() or self.paused.is_set()),
                    **({key: self.item[key] for key in ("version", "size", "notes")} if self.item else {})}

    def check(self) -> None:
        with self.lock:
            if self.state in {"checking", "downloading", "installing"}:
                raise UpdateError("یک عملیات به‌روزرسانی در جریان است.")
            self.state, self.message, self.item, self.received = "checking", "", None, 0
        threading.Thread(target=self._check, name="update-check", daemon=True).start()

    def _check(self) -> None:
        try:
            with httpx.Client(timeout=12, follow_redirects=False, headers={"Accept": "application/vnd.github+json",
                                                                         "User-Agent": "AvaNevis-Updater"}) as client:
                url = f"{API}?per_page=20" if self.pilot else f"{API}/latest"
                def load_metadata():
                    response = client.get(url)
                    if response.status_code != 404 or self.pilot:
                        response.raise_for_status()
                    return response
                response = retry(load_metadata, on_retry=self._retry_notice)
                if response.status_code == 404 and not self.pilot:
                    releases = []
                else:
                    response.raise_for_status()
                    releases = response.json() if self.pilot else [response.json()]
                items = [item for release in releases
                         if (item := candidate(release, self.version, self.pilot, mac_arch=self.mac_arch,
                                               linux_arch=self.linux_arch))]
            latest = max(items, key=lambda item: version_tuple(item["version"]), default=None)
            ready = latest is not None and verified_installer(self.setup, latest)
            with self.lock:
                self.item = latest
                if ready:
                    self.state, self.received, self.message = "ready", latest["size"], ""
                    return
                self.received = saved_bytes(self.setup, self.item) if self.item else 0
                self.state = ("paused" if self.received else "available") if self.item else "current"
                self.message = ("دانلود ناتمام نسخهٔ جدید قابل ادامه است." if self.received else
                                "" if self.item else "نسخهٔ جدیدِ قابل نصب برای این نسخه پیدا نشد.")
        except (httpx.HTTPError, httpx.InvalidURL, ValueError, TypeError, AttributeError, OSError) as error:
            limit = github_limit_message(error.response) if isinstance(error, httpx.HTTPStatusError) else None
            with self.lock:
                self.state, self.message = "error", limit or "بررسی انتشارهای گیت‌هاب ممکن نشد. بعداً دوباره تلاش کنید."
            self.report("failed", "update", error if isinstance(error, httpx.HTTPError) else "invalid_package")

    def _retry_notice(self, number, limit):
        with self.lock:
            self.message = f"پاسخ کامل دریافت نشد. تلاش دوبارهٔ خودکار {number} از {limit}…"

    def control(self, action):
        with self.lock:
            if self.state == "downloading":
                if action == "pause":
                    self.paused.set()
                else:
                    self.cancelled.set()
                self.message = "در حال توقف دریافت…"
            elif action == "cancel" and self.item and self.state in {"paused", "error"}:
                discard_partial(self.setup)
                self.received = 0
                self.message = ""
                self.state = "available"
                self.report("cancelled", "transfer")
            else:
                raise UpdateError("دریافت فعالی برای این درخواست وجود ندارد.")

    def start_download(self) -> None:
        with self.lock:
            if not self.item or self.state not in {"available", "error", "ready", "paused"}:
                raise UpdateError("ابتدا وجود نسخهٔ جدید را بررسی کنید.")
            self.state, self.message = "downloading", ""
            self.received = saved_bytes(self.setup, self.item)
            self.cancelled.clear()
            self.paused.clear()
            item = self.item.copy()
        self.report("resumed" if self.received else "started", "transfer")
        threading.Thread(target=self._download, args=(item,), name="update-download", daemon=True).start()

    def _download(self, item: dict) -> None:
        lack_space = False
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
            if shutil.disk_usage(self.folder).free < item["size"] - saved_bytes(self.setup, item) + 64 * MIB:
                lack_space = True
                raise UpdateError("برای دریافت نصب‌کننده فضای دیسک کافی نیست.")
            with httpx.Client(timeout=httpx.Timeout(15, connect=10), headers={"User-Agent": "AvaNevis-Updater"}) as client:
                download_update(client, item, self.setup, self.cancelled, self._progress,
                                paused=self.paused, on_retry=self._retry_notice, lock=self.lock)
            with self.lock:
                self.state, self.message, self.received = "ready", "", item["size"]
            self.report("completed", "transfer")
        except (UpdateError, OSError, httpx.HTTPError, httpx.InvalidURL, ValueError) as error:
            with self.lock:
                cancelled = self.cancelled.is_set()
                paused = self.paused.is_set() and not cancelled
                self.received = saved_bytes(self.setup, item)
                self.state = "available" if cancelled else "paused" if paused else "error"
                if paused:
                    self.message = "دانلود متوقف شد. هر زمان خواستید آن را ادامه دهید."
                elif isinstance(error, UpdateError):
                    self.message = str(error)
                elif isinstance(error, httpx.HTTPStatusError) and (limit := github_limit_message(error.response)):
                    self.message = limit
                elif isinstance(error, OSError):
                    self.message = "ذخیرهٔ فایل انجام نشد. فضای آزاد و دسترسی به پوشهٔ برنامه را بررسی کنید."
                else:
                    self.message = "ارتباط برقرار نشد. بعداً دوباره تلاش کنید یا گزارش فنی را بررسی کنید."
            self.report("cancelled" if cancelled else "paused" if paused else "failed", "transfer",
                        None if cancelled or paused else "disk_full" if lack_space else
                        "invalid_package" if isinstance(error, UpdateError) else error)

    def _progress(self, received: int) -> None:
        with self.lock:
            self.received = received
            if not self.cancelled.is_set() and not self.paused.is_set():
                self.message = ""


class PackageUpdate(ReleaseUpdate):
    version_marker_name: str

    def __init__(self, root, install, version, diagnostic=None):
        super().__init__(root, install, version, pilot=True, diagnostic=diagnostic)
        self.version_marker = self.folder / self.version_marker_name
        previous = read_json(self.version_marker).get("version")
        if previous != version:
            try:
                write_json(self.version_marker, {"version": version, "upgraded": bool(previous)})
            except OSError:
                self.report("failed", "install", "io_error")

    def whats_new(self):
        with self.lock:
            marker = read_json(self.version_marker)
            seen = read_json(self.folder / "release-notes-seen.json").get("version")
            return self.changes if marker.get("upgraded") and marker.get("version") == self.version and seen != self.version else []

    def open_verified_package(self):
        """Return a verified open file and its published filename for browser download."""
        with self.lock:
            if self.state != "ready" or not self.item:
                raise UpdateError("ابتدا بستهٔ نصب نسخهٔ تازه را دریافت کنید.")
            package = None
            try:
                package = self.setup.open("rb")
                if (os.fstat(package.fileno()).st_size != self.item["size"]
                        or hashlib.file_digest(package, "sha256").hexdigest() != self.item["sha256"]):
                    raise UpdateError("بستهٔ نصب سالم نیست. دوباره دریافتش کنید.")
                package.seek(0)
                return package, self.item["name"]
            except (OSError, UpdateError) as error:
                if package is not None:
                    package.close()
                self.state = "error"
                self.received = 0
                self.message = "بستهٔ نصب در دسترس نیست یا سالم نیست. دوباره دریافتش کنید."
                self.report("failed", "verify", "invalid_package")
                raise UpdateError(self.message) from error


class WindowsUpdate(ReleaseUpdate):
    def begin_install(self) -> None:
        with self.lock:
            if self.state != "ready" or not self.item:
                raise UpdateError("نصب‌کننده هنوز آماده نیست.")
            try:
                if shutil.disk_usage(self.install).free < 500 * MIB:
                    raise UpdateError("برای نصب نسخهٔ تازه فضای دیسک کافی نیست.")
                supervisor = read_json(self.root / "diagnostics/session.json")["pid"]
                desktop = int((self.root / "desktop-pid").read_text(encoding="ascii").strip())
                runner = self.folder / "AvaNevis-Update.exe"
                shutil.copyfile(self.install / "AvaNevis-Update.exe", runner)
                subprocess.Popen([
                    str(runner), str(self.install), str(self.root), self.item["version"], self.item["sha256"],
                    str(supervisor), str(desktop),
                ], cwd=self.folder, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                   env={key: value for key, value in os.environ.items() if key != "WHISPER_LAUNCH_TOKEN"})
            except (OSError, KeyError, ValueError) as error:
                self.report("failed", "install", "io_error")
                raise UpdateError("راه‌اندازی نصب‌کننده از پنجرهٔ آوانویس ممکن نشد.") from error
            self.state = "installing"
            self.report("started", "install")
