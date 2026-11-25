from __future__ import annotations

import hashlib
import logging
import os
import shutil
import threading
import zipfile
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

logger = logging.getLogger(__name__)
BLOCK = 1024 * 1024
HEADROOM = 256 * BLOCK
DISPLAY_GB = 10**9
CATALOG = {
    "nava-ct2": {
        "archive": "Nava-CT2-Windows.zip",
        "url": "https://huggingface.co/Nimruz/Nava-ct2/resolve/f13b8604be2e0776b5015a4b8ccb3b6ea1dfa99c/",
        "source": "https://huggingface.co/Nimruz/Nava-ct2",
        "license": "MIT",
        "files": {
            "config.json": (2263, "b0253ea6c0d3bea6b1e19e91a02acfd3b53f4467362efcb5a3e6b16c9b3a9b7e"),
            "model.bin": (1617884929, "ced47a50241dbec7eef02464aa9a3acb525d197d95f2961bc22974f9f2ba93f9"),
            "preprocessor_config.json": (340, "7ccc62c6f2765af1f3b46c00c9b5894426835a05021c8b9c01eecb6dfb542711"),
            "tokenizer.json": (2710337, "297b13372ac43916285644fb9687add3cc62ee2a1adb60da3dc25cc94c1871fd"),
            "vocabulary.json": (1068114, "c69260f2ab26d659b7c398f9a2b2b48ed0df16c3b47d7326782fd9cba71690c1"),
        },
    },
    "givia-persian-turbo": {
        "archive": "Givia-Persian-Turbo-CT2-Windows.zip",
        "url": None,
        "source": "https://huggingface.co/givia/whisper-large-v3-turbo-persian",
        "license": "CC BY 4.0",
        "files": {
            "config.json": (2487, "27ec8ecb8ba05f3ac81522a7a035bd5ab19a5b567640bf68ccec90ded4fc1726"),
            "model.bin": (820316291, "b88e9a1e8a2b1a763d3f024279e16b2c111f078e4ec48e15a67c99dd516caee8"),
            "preprocessor_config.json": (340, "7ccc62c6f2765af1f3b46c00c9b5894426835a05021c8b9c01eecb6dfb542711"),
            "tokenizer.json": (3931381, "826d9a9e02130598d138f73598bc96821d9e05b0ef7e99f03fe9a4bcedaf6c77"),
            "vocabulary.json": (1119981, "697ee5a65726e46b4d294d1a243d98e1878f5d81caba17891b1c5ebab7a912a9"),
        },
    },
}


class SetupError(Exception):
    pass


class TransferInterrupted(Exception):
    pass


def verify_file(path: Path, size: int, sha256: str) -> bool:
    if not path.is_file() or path.stat().st_size != size:
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest() == sha256


class ModelSetup:
    def __init__(self, paths: dict[str, Path], validate, legacy_root: Path | None = None):
        self.paths = paths
        self.validate = validate
        self.legacy_root = legacy_root
        self.lock = threading.Lock()
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="model-setup")
        self.requested_action = None
        self.state = {"state": "idle", "key": None, "source": None, "progress": 0,
                      "received": 0, "total": 0, "action": None, "message": ""}

    def status(self):
        with self.lock:
            return dict(self.state)

    def update(self, **changes):
        with self.lock:
            self.state.update(changes)

    def check_transfer(self):
        with self.lock:
            if self.requested_action is not None:
                raise TransferInterrupted()

    def control(self, action, key):
        with self.lock:
            state = self.state["state"]
            if key != self.state["key"] or self.state["source"] != "online":
                raise SetupError("دانلود فعالی برای این مدل پیدا نشد.")
            if action == "resume" and state in {"paused", "error"}:
                pass
            elif action in {"pause", "cancel"} and state == "working":
                if self.requested_action != "cancel":
                    self.requested_action = action
                    self.state.update(action=action, message="در حال توقف دانلود…" if action == "pause" else "در حال لغو دانلود…")
                return
            elif action == "cancel" and state in {"paused", "error"}:
                self.finish_interruption("cancel", self.staging_directory(key))
                return
            else:
                raise SetupError("این گزینه در وضعیت فعلی دانلود در دسترس نیست.")
        self.start(key, "online")

    def staging_directory(self, key):
        target = self.paths[key]
        return target.with_name(f".{target.name}.partial")

    def finish_interruption(self, action, staging):
        if action == "pause":
            self.state.update(state="paused", action=None, message="دانلود متوقف شد. می‌توانید از همین‌جا ادامه دهید.")
            return
        try:
            if staging.exists():
                shutil.rmtree(staging)
            self.state.update(state="cancelled", action=None, received=0, progress=0,
                              message="دانلود لغو شد و فایل‌های موقت پاک شدند.")
        except OSError:
            logger.exception("Could not discard partial model files")
            self.state.update(state="error", action=None, message="پاک کردن فایل‌های موقت انجام نشد. دوباره تلاش کنید.")

    def nearby(self, key):
        folder = os.environ.get("WHISPER_OFFLINE_FOLDER")
        if folder:
            path = Path(folder) / CATALOG[key]["archive"]
            if path.is_file():
                return path
        return None

    def legacy_model(self, key):
        if self.legacy_root is None:
            return None
        target = self.paths[key]
        source = self.legacy_root / target.name
        if source.resolve() == target.resolve():
            return None
        try:
            for name, (size, _) in CATALOG[key]["files"].items():
                if not (source / name).is_file() or (source / name).stat().st_size != size:
                    return None
        except OSError:
            return None
        return source

    def catalog(self):
        return {
            key: {
                "archive": info["archive"], "online": bool(info["url"]),
                "nearby": self.nearby(key) is not None, "source": info["source"],
                "legacy": self.legacy_model(key) is not None,
                "license": info["license"],
                "gigabytes": round(sum(size for size, _ in info["files"].values()) / DISPLAY_GB, 2),
                "required_gb": round((sum(size for size, _ in info["files"].values()) + HEADROOM) / DISPLAY_GB, 1),
            }
            for key, info in CATALOG.items()
        }

    def start(self, key, source, upload=None):
        if key not in CATALOG or source not in {"online", "nearby", "upload", "legacy"}:
            raise SetupError("بستهٔ مدل معتبر نیست.")
        archive = self.nearby(key) if source == "nearby" else None
        legacy = self.legacy_model(key) if source == "legacy" else None
        if ((source == "online" and not CATALOG[key]["url"])
                or (source == "nearby" and archive is None)
                or (source == "legacy" and legacy is None)
                or (source == "upload" and upload is None)):
            raise SetupError("این منبع در دسترس نیست.")
        target = self.paths[key]
        info = CATALOG[key]
        size = sum(length for length, _ in info["files"].values())
        with self.lock:
            if self.state["state"] == "working":
                raise SetupError("آماده‌سازی یک مدل در جریان است.")
            if target.exists():
                raise SetupError("پوشهٔ این مدل از قبل وجود دارد. اگر مدل ناقص است، پوشهٔ آن را از مسیر نصب جابه‌جا کنید و دوباره تلاش کنید.")
            self.requested_action = None
            self.state.update(state="working", key=key, source=source, progress=0, action=None,
                              received=0, total=size, message="در حال آماده‌سازی مدل…")

        try:
            target.parent.mkdir(parents=True, exist_ok=True)
            staging = self.staging_directory(key)
            staging.mkdir(exist_ok=True)
            downloaded = sum(min((staging / name).stat().st_size, length)
                             for name, (length, _) in info["files"].items() if (staging / name).is_file())
            if shutil.disk_usage(target.parent).free < size - downloaded + HEADROOM + (size if upload else 0):
                raise SetupError("فضای آزاد کافی نیست. فضای دیسک را آزاد کنید و دوباره تلاش کنید.")
            if upload:
                archive = target.parent / f".{target.name}.upload.zip"
                upload.save(archive)
            self.worker.submit(self.install, key, info, target, staging, archive, legacy, upload is not None)
        except Exception as exc:
            if upload and archive is not None:
                archive.unlink(missing_ok=True)
            message = str(exc) if isinstance(exc, SetupError) else "ذخیرهٔ بسته انجام نشد. فضای آزاد دیسک را بررسی کنید."
            self.update(state="error", message=message)
            if not isinstance(exc, SetupError):
                logger.exception("Could not stage model package")
            raise SetupError(message) from exc

    def install(self, key, info, target, staging, archive, legacy, uploaded):
        total = sum(size for size, _ in info["files"].values())
        completed = 0
        copying = archive is not None or legacy is not None
        verifying_runtime = False

        def report(received):
            self.check_transfer()
            self.update(received=received, progress=100 * received / total)

        try:
            self.update(message="در حال کپی فایل‌های مدل…" if copying else "در حال دریافت مدل…")
            with ExitStack() as stack:
                source = stack.enter_context(zipfile.ZipFile(archive)) if archive is not None else None
                client = stack.enter_context(online_client()) if not copying else None
                for name, (size, sha256) in info["files"].items():
                    self.check_transfer()
                    path = staging / name
                    if not verify_file(path, size, sha256):
                        def progress(count):
                            report(completed + count)

                        if copying:
                            if source is not None and source.getinfo(name).file_size != size:
                                raise SetupError("این بسته با مدل انتخابی مطابقت ندارد.")
                            stream = source.open(name) if source is not None else (legacy / name).open("rb")
                            with stream as data, path.open("wb") as output:
                                copy_blocks(iter(lambda: data.read(BLOCK), b""), output, 0, size, progress)
                        else:
                            download(client, info["url"] + name, path, size, progress, self.check_transfer)
                        if not verify_file(path, size, sha256):
                            if copying or path.stat().st_size >= size:
                                path.unlink(missing_ok=True)
                            raise SetupError("فایل مدل کامل یا سالم نیست. دوباره تلاش کنید.")
                    completed += size
                    report(completed)
            verifying_runtime = True
            self.update(message="در حال بررسی اجرای مدل روی این رایانه…")
            self.validate(staging)
            with self.lock:
                if self.requested_action is not None:
                    raise TransferInterrupted()
                staging.rename(target)
                self.state.update(state="ready", progress=100, message="مدل آماده است.")
        except Exception as exc:
            with self.lock:
                if self.requested_action is not None:
                    self.finish_interruption(self.requested_action, staging)
                    self.requested_action = None
                else:
                    logger.exception("Model preparation failed for %s", key)
                    if isinstance(exc, SetupError):
                        message = str(exc)
                    elif isinstance(exc, (KeyError, zipfile.BadZipFile)) and archive:
                        message = "فایل ZIP سالم نیست یا برای مدل دیگری ساخته شده است."
                    elif verifying_runtime:
                        message = "مدل روی این رایانه بارگذاری نشد. مشخصات رایانه را برای پشتیبانی بفرستید."
                    elif copying:
                        message = "کپی مدل انجام نشد. فضای دیسک و دسترسی به فایل را بررسی کنید."
                    else:
                        message = "دانلود کامل نشد. اتصال اینترنت را بررسی کنید و «ادامهٔ دانلود» را بزنید."
                    self.state.update(state="error", action=None, message=message)
        finally:
            if uploaded:
                archive.unlink(missing_ok=True)


def online_client():
    import httpx
    return httpx.Client(follow_redirects=True, timeout=httpx.Timeout(12), headers={"Accept-Encoding": "identity"})


def copy_blocks(blocks, output, count, size, progress, check_transfer=lambda: None):
    for block in blocks:
        check_transfer()
        count += len(block)
        if count > size:
            raise SetupError("حجم فایل دریافتی با نسخهٔ این مدل مطابقت ندارد.")
        output.write(block)
        progress(count)


def download(client, url, path, size, progress, check_transfer=lambda: None):
    offset = path.stat().st_size if path.is_file() else 0
    if offset >= size:
        offset = 0
    headers = {"Range": f"bytes={offset}-"} if offset else {}
    progress(offset)
    with client.stream("GET", url, headers=headers) as response:
        check_transfer()
        response.raise_for_status()
        if response.status_code == 206:
            if response.headers.get("Content-Range") != f"bytes {offset}-{size - 1}/{size}":
                path.unlink(missing_ok=True)
                raise SetupError("ادامهٔ دانلود پذیرفته نشد. برای شروع دوباره کلیک کنید.")
        elif response.status_code == 200:
            offset = 0
        else:
            raise SetupError("پاسخ دریافت فایل معتبر نیست.")
        progress(offset)
        with path.open("ab" if offset else "wb") as output:
            copy_blocks(response.iter_raw(BLOCK), output, offset, size, progress, check_transfer)
