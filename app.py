from __future__ import annotations

import atexit
import gc
import hmac
import json
import logging
import math
import os
import queue
import re
import shutil
import socket
import sys
import threading
import time
import uuid
import xml.etree.ElementTree as ET
import zipfile
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from io import BytesIO
from itertools import groupby
from pathlib import Path
from typing import Any, NamedTuple
from urllib.parse import urlencode, urlsplit

from flask import Flask, abort, g, jsonify, redirect, render_template, request, send_file
from werkzeug.datastructures import FileStorage
from werkzeug.exceptions import RequestEntityTooLarge

import diarization
from desktop_history import read_checkpoint, read_job
from model_setup import (
    CATALOG, DIARIZATION_PACKAGE, DOWNLOAD_SOURCES, ModelSetup, SetupError,
    catalog_files_ready, diarization_package_ready,
)
import runtime_support as runtime
from windows_update import UpdateError, WindowsUpdate


BASE_DIR = Path(__file__).resolve().parent
PRODUCT_HOME = os.environ.get("WHISPER_PRODUCT_HOME")
ISOLATE_INFERENCE = bool(PRODUCT_HOME)
USER_ROOT = Path(PRODUCT_HOME) if PRODUCT_HOME else BASE_DIR
LINUX_PRODUCT = bool(PRODUCT_HOME) and sys.platform == "linux"
WINDOWS_PRODUCT = bool(PRODUCT_HOME) and sys.platform == "win32"
MACOS_PRODUCT = bool(PRODUCT_HOME) and sys.platform == "darwin"
RIZEH_PRODUCT = WINDOWS_PRODUCT or MACOS_PRODUCT
DIARIZATION_PRODUCT = WINDOWS_PRODUCT or LINUX_PRODUCT or MACOS_PRODUCT
MODELS_DIR = (USER_ROOT if LINUX_PRODUCT or MACOS_PRODUCT else BASE_DIR) / "models"
DATA_DIR = USER_ROOT / "data"
JOBS_DIR = DATA_DIR / "jobs"
VIEW_FILE = DATA_DIR / "workspace.json"
LOG_DIR = USER_ROOT / "logs"
APP_VERSION = os.environ.get("WHISPER_PRODUCT_VERSION") or runtime.read_json(BASE_DIR / "release_notes.json")["version"]
FONT_PROFILE = USER_ROOT if PRODUCT_HOME else Path(os.environ.get("LOCALAPPDATA", BASE_DIR)) / "WhisperLocal"
# Only the engine authenticates browser requests. Native helpers it starts
# (e.g. macOS hardware queries) must not inherit the launch credential.
LAUNCH_TOKEN = os.environ.pop("WHISPER_LAUNCH_TOKEN", "")
if PRODUCT_HOME and not LAUNCH_TOKEN.strip():
    # Never silently downgrade a packaged launch to an unauthenticated dev server.
    raise RuntimeError("The desktop launcher must supply a local session token.")
local_address = ""
NAVA_MODEL_KEY = "nava-ct2"
GIVIA_MODEL_KEY = runtime.GIVIA_MODEL_KEY
GIVIA_V5_PACKAGE = runtime.GIVIA_V5_PACKAGE
SHENAVA_MODEL_KEY = runtime.SHENAVA_MODEL_KEY
SHENAVA_RIZEH_PACKAGE = runtime.SHENAVA_RIZEH_PACKAGE
TINYASR_MODEL_KEY = runtime.TINYASR_MODEL_KEY
TINYASR_ARABIC_PACKAGE = runtime.TINYASR_ARABIC_PACKAGE
TINYASR_PERSIAN_PACKAGE = runtime.TINYASR_PERSIAN_PACKAGE
GOYA_BASES = (TINYASR_MODEL_KEY, TINYASR_PERSIAN_PACKAGE)
GOYA_LANGUAGES = ("fa", "en", "ar")
LEGACY_MODEL_KEY = "large-v3"
LEGACY_MODEL_LABEL = "Faster-Whisper large-v3"
MODEL_SPECS: dict[str, dict[str, Any]] = {
    GIVIA_MODEL_KEY: {
        "label": "جیوا",
        "short_label": "جیوا",
        "description": "دقت خوب اما سبک‌تر از نوا",
        "path": MODELS_DIR / "faster-whisper-large-v3-turbo-persian",
        "forced_language": "fa",
    },
    NAVA_MODEL_KEY: {
        "label": "نوا",
        "short_label": "نوا",
        "description": "بیشترین دقت",
        "path": MODELS_DIR / "nava-ct2",
        "forced_language": "fa",
    },
}
if ISOLATE_INFERENCE:
    MODEL_SPECS[GIVIA_MODEL_KEY]["short_label"] = "جیوا v5"
    MODEL_SPECS[GIVIA_MODEL_KEY]["description"] = "جیوا v5 با زمان‌بندی جمله‌ها. اگر v3 را دارید، تا نصب v5 می‌توانید از آن استفاده کنید."
    MODEL_SPECS[runtime.LOMBALO_MODEL_KEY] = {
        "label": "رسا",
        "short_label": "رسا",
        "description": "مدل سبک برای تبدیل گفتار فارسی",
        "path": MODELS_DIR / runtime.LOMBALO_MODEL_KEY,
        "forced_language": "fa",
    }
    MODEL_SPECS[SHENAVA_MODEL_KEY] = {
        "label": "شنوا" if RIZEH_PRODUCT else "شیوا",
        "short_label": "شنوا" if RIZEH_PRODUCT else "شیوا",
        "description": ("شنوا ریزهٔ ۱٫۶ برای فارسی و ضبط زنده. نسخهٔ پیشین تا آماده‌سازی مدل تازه قابل استفاده است."
                        if RIZEH_PRODUCT else "بیشترین سرعت"),
        "path": MODELS_DIR / SHENAVA_MODEL_KEY,
        "forced_language": "fa",
    }
    MODEL_SPECS[TINYASR_MODEL_KEY] = {
        "label": "گویا",
        "short_label": "گویا",
        "description": "سرعت و دقت بالا و قابل تنظیم",
        "path": MODELS_DIR / TINYASR_MODEL_KEY,
        "forced_language": None,
    }
DEFAULT_MODEL_KEY = TINYASR_MODEL_KEY if PRODUCT_HOME else GIVIA_MODEL_KEY

for directory in (JOBS_DIR, LOG_DIR):
    directory.mkdir(parents=True, exist_ok=True)

if PRODUCT_HOME:
    runtime.configure_desktop_logging(LOG_DIR)
else:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s | %(levelname)s | %(message)s",
        handlers=[
            logging.FileHandler(LOG_DIR / "server.log", encoding="utf-8"),
            logging.StreamHandler(),
        ],
    )
logger = logging.getLogger("local-whisper")
logging.getLogger("fontTools").setLevel(logging.WARNING)
logging.getLogger("fontTools.subset").setLevel(logging.WARNING)

app = Flask(__name__)
MAX_UPLOAD_BYTES = 10 * 1024 * 1024 * 1024
app.config.update(
    MAX_CONTENT_LENGTH=MAX_UPLOAD_BYTES,
    JSON_AS_ASCII=False,
)

ALLOWED_EXTENSIONS = {
    ".aac",
    ".avi",
    ".flac",
    ".m4a",
    ".mkv",
    ".mov",
    ".mp3",
    ".mp4",
    ".mpeg",
    ".mpg",
    ".oga",
    ".ogg",
    ".opus",
    ".wav",
    ".webm",
    ".wma",
}
ACTIVE_JOB_STATUSES = {"queued", "loading_model", "transcribing"}
JOB_RUNTIME_FIELDS = {"cancel_event", "pending_segments", "transcription_started", "live_input"}


def job_is_active(job):
    return job["status"] in ACTIVE_JOB_STATUSES or (job.get("diarization") or {}).get("status") in diarization.ACTIVE


LANGUAGES = {"auto": None, "fa": "fa", "en": "en", "ar": "ar"}
CPU_THREADS = runtime.effective_threads(USER_ROOT) if ISOLATE_INFERENCE else max(
    1, int(os.environ.get("WHISPER_CPU_THREADS", "8")) if os.environ.get("WHISPER_CPU_THREADS", "8").isdecimal() else 8,
)

jobs: dict[str, dict[str, Any]] = {}
jobs_lock = threading.RLock()
executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="whisper-job")
model_lock = threading.Lock()
model_instance = None
loaded_model_key: str | None = None
stopping = False
uploads_active = 0
reports = runtime.Reports(USER_ROOT, BASE_DIR, APP_VERSION) if ISOLATE_INFERENCE else None


def record_activity(area, event, phase, **fields):
    if reports:
        reports.event(area, event, phase, **fields)


updater = (WindowsUpdate(USER_ROOT, BASE_DIR, APP_VERSION, os.environ.get("AVANEVIS_PILOT") == "1",
                         diagnostic=record_activity) if WINDOWS_PRODUCT else None)
if MACOS_PRODUCT:
    from macos_update import MacOSUpdate

    updater = MacOSUpdate(USER_ROOT, BASE_DIR, APP_VERSION, diagnostic=record_activity)
elif LINUX_PRODUCT:
    from linux_update import LinuxUpdate

    updater = LinuxUpdate(USER_ROOT, BASE_DIR, APP_VERSION, diagnostic=record_activity)
setup_worker_stop = threading.Event()
model_state: dict[str, Any] = {
    "state": "idle",
    "message": "مدل انتخابی هنگام شروع پردازش بارگذاری می‌شود",
    "model_key": None,
    "model_label": None,
    "loaded_at": None,
}


def verify_model_load(path: Path, model: str) -> None:
    global model_instance, loaded_model_key
    if ISOLATE_INFERENCE:
        language = "ar" if model == TINYASR_ARABIC_PACKAGE else "fa"
        if model == TINYASR_ARABIC_PACKAGE:
            model = TINYASR_MODEL_KEY
        try:
            verified = False
            for event in runtime.worker_events(
                {"action": "verify", "model": model, "model_path": str(path), "device": "cpu", "language": language,
                 "threads": 1 if model in runtime.TINYASR_MODELS else runtime.effective_threads(USER_ROOT)},
                setup_worker_stop, timeout=180,
            ):
                if event.get("kind") == "done":
                    verified = True
            if not verified:
                raise SetupError("آزمون مدل پیش از پایان متوقف شد.")
        except runtime.WorkerFailure as error:
            reports.record(error.code, "setup", {"device": "cpu", "model": model, **error.location}, error.exit_code)
            raise SetupError(fault_message(error.code)) from error
        return
    from faster_whisper import WhisperModel

    with model_lock:
        model_instance = None
        loaded_model_key = None
        model_state.update(state="idle", model_key=None, model_label=None, loaded_at=None)
        WhisperModel(str(path), device="cpu", compute_type="int8", cpu_threads=CPU_THREADS)


model_paths = {key: item["path"] for key, item in MODEL_SPECS.items()}
if ISOLATE_INFERENCE:
    model_paths[TINYASR_ARABIC_PACKAGE] = MODELS_DIR / TINYASR_ARABIC_PACKAGE
    model_paths[TINYASR_PERSIAN_PACKAGE] = MODELS_DIR / TINYASR_PERSIAN_PACKAGE
    model_paths[GIVIA_V5_PACKAGE] = MODELS_DIR / GIVIA_V5_PACKAGE
if RIZEH_PRODUCT:
    model_paths[SHENAVA_RIZEH_PACKAGE] = MODELS_DIR / SHENAVA_RIZEH_PACKAGE
if DIARIZATION_PRODUCT:
    model_paths[DIARIZATION_PACKAGE] = MODELS_DIR / DIARIZATION_PACKAGE
model_setup = ModelSetup(
    model_paths,
    verify_model_load,
    legacy_root=USER_ROOT / "models" if WINDOWS_PRODUCT else None,
    diagnostic=record_activity,
)


def selected_default_model() -> str:
    if PRODUCT_HOME and not model_is_available(DEFAULT_MODEL_KEY):
        choices = (NAVA_MODEL_KEY, GIVIA_MODEL_KEY, SHENAVA_MODEL_KEY, runtime.LOMBALO_MODEL_KEY)
        return next((key for key in choices if key in MODEL_SPECS and model_is_available(key)), DEFAULT_MODEL_KEY)
    return DEFAULT_MODEL_KEY


def session_cookie_name() -> str:
    # A browser shares cookies across ports. Opening a second desktop
    # profile must not replace the first engine's session.
    return f"whisper_local_session_{urlsplit(local_address).port or 80}"


@app.before_request
def check_local_session():
    if not LAUNCH_TOKEN:
        return
    if request.host_url.rstrip("/") != local_address:
        abort(403)
    if request.headers.get("Sec-Fetch-Site") == "cross-site" and request.endpoint != "launch_browser":
        abort(403)
    if request.method not in {"GET", "HEAD"} and request.headers.get("Origin") not in {None, local_address}:
        abort(403)
    if request.endpoint in {"launch_browser", "health"}:
        return
    cookie = request.cookies.get(session_cookie_name(), "").encode("utf-8")
    if not hmac.compare_digest(cookie, LAUNCH_TOKEN.encode("utf-8")):
        return "آوانویس را از آیکون AvaNevis باز کنید.", 403


@app.after_request
def local_response_headers(response):
    if PRODUCT_HOME:
        response.headers["Cache-Control"] = "no-store"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["X-Frame-Options"] = "DENY"
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Cross-Origin-Resource-Policy"] = "same-origin"
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; base-uri 'none'; frame-ancestors 'none'; object-src 'none'; "
            "form-action 'self'; script-src 'self'; connect-src 'self'; worker-src 'self'; "
            "img-src 'self' data:; style-src 'self' 'unsafe-inline'"
        )
        response.headers["Permissions-Policy"] = "microphone=(self), camera=()"
    return response


@app.before_request
def enter_upload_request():
    global uploads_active
    if not ISOLATE_INFERENCE or request.method != "POST" or request.endpoint not in {
        "create_job", "create_batch", "model_setup_status",
    }:
        return
    with jobs_lock:
        if stopping:
            return jsonify(error="برنامه در حال بسته شدن است."), 409
        if any(job.get("live_input") and job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()):
            return jsonify(error="ابتدا تبدیل در لحظه را تمام کنید."), 409
        uploads_active += 1
        g.avanevis_upload = True


@app.teardown_request
def leave_upload_request(_error):
    global uploads_active
    if g.pop("avanevis_upload", False):
        with jobs_lock:
            uploads_active -= 1


@app.get("/open")
def launch_browser():
    token = request.args.get("key", "").encode("utf-8")
    if not LAUNCH_TOKEN or not hmac.compare_digest(token, LAUNCH_TOKEN.encode("utf-8")):
        abort(403)
    with jobs_lock:
        view = read_view()
    response = redirect(f"/?{urlencode(view)}" if view else "/")
    response.set_cookie(session_cookie_name(), LAUNCH_TOKEN, httponly=True, samesite="Lax")
    return response


class JobCancelled(Exception):
    pass


class TranscriptSegment(NamedTuple):
    start: float
    end: float
    text: str


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def atomic_json_write(path: Path, payload: dict[str, Any]) -> None:
    # Share durable writes and short Windows file-lock retries with settings.
    runtime.write_json(path, payload)


def read_view() -> dict[str, str]:
    try:
        view = json.loads(VIEW_FILE.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    if not isinstance(view, dict):
        return {}
    batch = view.get("batch")
    job_id = view.get("job")
    if not isinstance(batch, str) or not any(item.get("batch_id") == batch for item in jobs.values()):
        batch = None
    job = jobs.get(job_id) if isinstance(job_id, str) else None
    result = {"batch": batch} if batch else {}
    if job and (not batch or job.get("batch_id") == batch):
        result["job"] = job_id
    return result


def remember_view(**view: str) -> None:
    try:
        atomic_json_write(VIEW_FILE, view)
    except OSError:
        logger.exception("Could not save workspace")
        raise


def remember_accepted_job(**view: str) -> None:
    """The job is already durable and scheduled. A view error must not invite duplicate uploads."""
    try:
        remember_view(**view)
    except OSError:
        pass  # The batch is still accessible from the history and its own address.


def job_file(job_id: str) -> Path:
    return JOBS_DIR / job_id / "job.json"


def persist_job(job: dict[str, Any]) -> None:
    serializable = {key: value for key, value in job.items() if key not in JOB_RUNTIME_FIELDS}
    atomic_json_write(job_file(job["id"]), serializable)


def job_has_result(job: dict[str, Any]) -> bool:
    return job["status"] == "completed" or (
        job["status"] in {"cancelled", "interrupted"} and bool(job.get("transcript"))
    )


def mark_history(job: dict[str, Any]) -> None:
    text = result_text(job)
    if PRODUCT_HOME and job_has_result(job) and isinstance(text, str) and text.strip() and not job.get("history_saved_at"):
        job["history_saved_at"] = job.get("finished_at") or job.get("created_at") or utc_now()


def public_job(job: dict[str, Any]) -> dict[str, Any]:
    hidden = JOB_RUNTIME_FIELDS | {"upload_path", "edited_text", "words", "conversation",
                                   "duration_samples", "conversation_plain", "diarization_copy", "decode_retry",
                                   "preserve_input"}
    result = {key: value for key, value in job.items() if key not in hidden}
    if job_has_result(job):
        result["transcript"] = result_text(job)
    if PRODUCT_HOME and job_has_result(job):
        result["media_available"] = job_media(job).is_file()
        if diarization_eligible(job):
            result["diarization_mode"] = "words" if "words" in job else "retranscribe"
    result["can_retry"] = can_retry_job(job)
    return result


def can_retry_job(job: dict[str, Any]) -> bool:
    stopped = job["status"] == "interrupted" or (job["status"] == "cancelled" and job.get("preserve_input"))
    return bool(PRODUCT_HOME and stopped
                and job["requested_model"] in MODEL_SPECS and job_media(job).is_file())


def discard_cancelled_input(job: dict[str, Any]) -> bool:
    return job["status"] == "cancelled" and not job_has_result(job) and not job.get("preserve_input")


def job_media(job: dict[str, Any]) -> Path:
    suffix = Path(job.get("upload_path") or job.get("original_name") or "").suffix.lower()
    return job_file(job["id"]).parent / ("input" + suffix if suffix in ALLOWED_EXTENSIONS else "input")


def remove_upload(path: Path) -> None:
    try:
        path.unlink(missing_ok=True)
    except OSError:
        logger.warning("Could not remove temporary upload %s", path)


def goya_package_for(language: str, base=None) -> str:
    if language == "ar":
        return TINYASR_ARABIC_PACKAGE
    if language == "en":
        return TINYASR_MODEL_KEY
    return base if base in GOYA_BASES else goya_base()


def supports_diarization(model, language):
    return DIARIZATION_PRODUCT and model == TINYASR_MODEL_KEY and language == "fa"


def diarization_eligible(job):
    if job["status"] != "completed" or job.get("direct_application"):
        return False
    model = job.get("requested_model")
    if job.get("live_recording") or job.get("live_input"):
        # Live engines do not return word timestamps. A confirmed, separate
        # Persian Goya pass can supply them without changing this recording.
        return (DIARIZATION_PRODUCT and model in runtime.LIVE_MODELS
                and (job.get("requested_language") or job.get("detected_language")) == "fa")
    return supports_diarization(model, job.get("requested_language") or "fa")


def diarization_ready():
    return diarization_package_ready(model_paths.get(DIARIZATION_PACKAGE))


def diarization_state(status, stage, *, progress=0, error=None, **extra):
    return dict(status=status, stage=stage, progress=progress, error=error, **extra)


def finish_diarization_cancel(job_id):
    update_job(job_id, diarization=diarization_state(
        "cancelled", "تفکیک گویندگان لغو شد", error="متن کامل ذخیره شده است. می‌توانید دوباره تلاش کنید."
    ))


def goya_base_ready(base):
    path = model_paths.get(base)
    return path is not None and catalog_files_ready(path, base)


def goya_base():
    saved = runtime.read_json(USER_ROOT / "goya-base.json")
    pending = saved.get("pending")
    if pending in GOYA_BASES and goya_base_ready(pending):
        return pending
    preferred = saved.get("base")
    base = preferred if preferred in GOYA_BASES else TINYASR_MODEL_KEY
    if goya_base_ready(base):
        return base
    # An offline package or a migrated profile may have only one Persian
    # engine. Keep the saved preference for when that package returns.
    return next((key for key in GOYA_BASES if key != base and goya_base_ready(key)), base)


def goya_base_state():
    saved = runtime.read_json(USER_ROOT / "goya-base.json")
    base = goya_base()
    return {"base": base, "pending": saved.get("pending") if saved.get("pending") in GOYA_BASES and saved.get("pending") != base else None,
            "ready": {key: goya_base_ready(key) for key in GOYA_BASES}}


def goya_languages_ready() -> dict[str, bool]:
    return {"fa": goya_base_ready(goya_base()), "en": goya_base_ready(TINYASR_MODEL_KEY),
            "ar": catalog_files_ready(model_setup.paths[TINYASR_ARABIC_PACKAGE], TINYASR_ARABIC_PACKAGE)}


def givia_v5_ready() -> bool:
    path = model_paths.get(GIVIA_V5_PACKAGE)
    return path is not None and catalog_files_ready(path, GIVIA_V5_PACKAGE)


def shenava_rizeh_ready() -> bool:
    path = model_paths.get(SHENAVA_RIZEH_PACKAGE)
    return path is not None and catalog_files_ready(path, SHENAVA_RIZEH_PACKAGE)


def model_is_available(model_key: str, language: str | None = None) -> bool:
    if model_key == TINYASR_MODEL_KEY:
        readiness = goya_languages_ready()
        return any(readiness.values()) if language is None else readiness.get(language, readiness["fa"])
    model_path = Path(MODEL_SPECS[model_key]["path"])
    if model_key == GIVIA_MODEL_KEY and givia_v5_ready():
        return True
    if model_key == SHENAVA_MODEL_KEY and shenava_rizeh_ready():
        return True
    if PRODUCT_HOME or model_key not in {NAVA_MODEL_KEY, GIVIA_MODEL_KEY}:
        return catalog_files_ready(model_path, model_key)
    for name in ("config.json", "model.bin", "tokenizer.json", "vocabulary.json"):
        path = model_path / name
        if not path.is_file() or path.stat().st_size == 0:
            return False
    return True


def live_model_keys() -> tuple[str, ...]:
    goya_live = WINDOWS_PRODUCT or os.environ.get("AVANEVIS_PILOT") == "1"
    return tuple(key for key in runtime.LIVE_MODELS if key in MODEL_SPECS and (key != TINYASR_MODEL_KEY or goya_live))


def public_model_specs() -> list[dict[str, Any]]:
    v5_ready = givia_v5_ready()
    return [
        {
            "key": key,
            "label": "جیوا v5" if key == GIVIA_MODEL_KEY and v5_ready else spec["label"],
            "short_label": spec["short_label"],
            "description": spec["description"],
            "forced_language": spec["forced_language"],
            "available": model_is_available(key),
            "recommended": key == TINYASR_MODEL_KEY,
            **({"languages": goya_languages_ready(), "base": goya_base()} if key == TINYASR_MODEL_KEY else {}),
            **({"package": GIVIA_V5_PACKAGE, "package_ready": v5_ready}
               if key == GIVIA_MODEL_KEY and GIVIA_V5_PACKAGE in model_paths else {}),
            **({"package": SHENAVA_RIZEH_PACKAGE, "package_ready": shenava_rizeh_ready()}
               if key == SHENAVA_MODEL_KEY and RIZEH_PRODUCT else {}),
        }
        for key, spec in MODEL_SPECS.items()
    ]


def job_model_label(job: dict[str, Any]) -> str:
    model_key = job.get("requested_model", DEFAULT_MODEL_KEY)
    package = job.get("inference_package")
    if model_key == SHENAVA_MODEL_KEY:
        if package == SHENAVA_RIZEH_PACKAGE:
            return "شنوا ریزه ۱٫۶"
        if package == SHENAVA_MODEL_KEY and RIZEH_PRODUCT:
            return "شنوا کوچیک ۱٫۰"
    if model_key == GIVIA_MODEL_KEY:
        if package == GIVIA_V5_PACKAGE:
            return "جیوا v5"
        if package == GIVIA_MODEL_KEY:
            return "جیوا v3"
    if model_key == LEGACY_MODEL_KEY:
        return str(job.get("model_label") or LEGACY_MODEL_LABEL)
    if model_key in {runtime.TARANEH_MODEL_KEY, runtime.NEMOTRON_MODEL_KEY} and model_key not in MODEL_SPECS:
        return "مدل آزمایشی"
    if model_key in runtime.TINYASR_MODELS and model_key in MODEL_SPECS:
        if model_key == TINYASR_MODEL_KEY and job.get("goya_package") == TINYASR_PERSIAN_PACKAGE:
            return "گویا (فارسی اختصاصی)"
        return MODEL_SPECS[model_key]["label"]
    return str(
        job.get("model_label")
        or MODEL_SPECS.get(model_key, MODEL_SPECS[DEFAULT_MODEL_KEY])["label"]
    )


def checkpoint_file(job_id: str) -> Path:
    return job_file(job_id).with_name("partial.jsonl")


def saved_segments(job_id: str) -> list[dict]:
    return read_checkpoint(checkpoint_file(job_id))


def interrupted_result(job: dict, segments: list[dict], message: str) -> dict:
    text = " ".join(segment["text"] for segment in segments)
    finished = utc_now()
    return {
        "status": "interrupted", "stage": "تبدیل نیمه‌تمام", "error": message,
        "eta_seconds": None, "transcript": text, "segments": segments, "preview": text[-500:],
        "processed_seconds": max(job.get("processed_seconds") or 0, segments[-1]["end"] if segments else 0),
        "history_saved_at": finished if text else None, "finished_at": finished,
    }


def load_saved_jobs() -> None:
    for path in JOBS_DIR.glob("*/job.json"):
        try:
            job = read_job(path, JOB_RUNTIME_FIELDS)
            if job is None:
                continue
            previous = job.copy()
            if job.get("status") in ACTIVE_JOB_STATUSES:
                if PRODUCT_HOME:
                    job.update(interrupted_result(
                        job, saved_segments(job["id"]),
                        "اجرای قبلی پیش از پایان متوقف شد. می‌توانید همین فایل را دوباره تبدیل کنید.",
                    ))
                else:
                    job.update(status="failed", stage="متوقف‌شده",
                               error="اجرای قبلی پیش از پایان بسته شده است. فایل را دوباره ارسال کنید.",
                               finished_at=utc_now())
                    remove_upload(job_media(job))
            elif discard_cancelled_input(job):
                remove_upload(job_media(job))
            if (job.get("diarization") or {}).get("status") in diarization.ACTIVE:
                job["diarization"] = diarization_state(
                    "interrupted", "تفکیک گویندگان متوقف شد",
                    error="اجرای قبلی پیش از پایان تفکیک بسته شد. متن کامل در تاریخچه موجود است.",
                )
            model_key = job.get("requested_model", LEGACY_MODEL_KEY)
            if model_key not in MODEL_SPECS and model_key not in runtime.MODELS and model_key != LEGACY_MODEL_KEY:
                model_key = DEFAULT_MODEL_KEY
            job["requested_model"] = model_key
            job["model_label"] = job_model_label(job)
            mark_history(job)
            try:
                if job != previous:
                    persist_job(job)
                if PRODUCT_HOME and job["status"] not in ACTIVE_JOB_STATUSES:
                    remove_upload(checkpoint_file(job["id"]))
            except OSError:
                # A read-only drive should not hide existing history or drop the checkpoint.
                logger.exception("Could not restore job from %s", path)
            job["cancel_event"] = threading.Event()
            jobs[job["id"]] = job
        except Exception:
            logger.exception("Could not restore job from %s", path)


def update_job(job_id: str, *, processing: bool = False, **changes: Any) -> dict[str, Any]:
    with jobs_lock:
        job = jobs[job_id]
        if processing and job["cancel_event"].is_set():
            raise JobCancelled()
        updated = dict(job, **changes, updated_at=utc_now())
        mark_history(updated)
        if (PRODUCT_HOME and job["status"] != "completed" and updated["status"] == "completed"
                and updated.get("history_saved_at") and not updated.get("direct_application")):
            updated["history_title_pending"] = True
        persist_job(updated)
        job.update(updated)
        return public_job(job)


def finish_cancelled_job(job_id: str) -> None:
    with jobs_lock:
        job = jobs[job_id]
        if job["status"] not in ACTIVE_JOB_STATUSES:
            return
        live = job.get("live_input")
        segments = [] if live and live.discard else list(job.get("pending_segments", ()))
        if live and not live.discard and live.preview:
            segments.append(live.preview)
        transcript = " ".join(segment["text"] for segment in segments)
        finished = utc_now()
        start = job.get("transcription_started")
        update_job(
            job_id,
            status="cancelled",
            stage="متن ناتمام در تاریخچه ذخیره شد" if transcript and PRODUCT_HOME else "لغو شد",
            error=None,
            eta_seconds=None,
            transcript=transcript,
            segments=segments,
            preview=transcript[-500:],
            processed_seconds=max(job["processed_seconds"], segments[-1]["end"]) if segments else job["processed_seconds"],
            transcription_seconds=round(time.monotonic() - start, 2) if start is not None else None,
            history_saved_at=finished if transcript and PRODUCT_HOME else None,
            finished_at=finished,
        )


def safe_extension(filename: str) -> str:
    extension = Path(filename).suffix.lower()
    if extension not in ALLOWED_EXTENSIONS:
        raise ValueError("فرمت این فایل پشتیبانی نمی‌شود.")
    return extension


def get_model(model_key: str):
    global model_instance, loaded_model_key
    if model_instance is not None and loaded_model_key == model_key:
        return model_instance

    with model_lock:
        if model_instance is not None and loaded_model_key == model_key:
            return model_instance
        if model_key not in MODEL_SPECS:
            raise ValueError("مدل انتخاب‌شده معتبر نیست.")
        spec = MODEL_SPECS[model_key]
        model_path = Path(spec["path"])
        model_state.update(
            state="loading",
            message=f"در حال بارگذاری {spec['label']} در حافظه...",
            model_key=model_key,
            model_label=spec["label"],
            loaded_at=None,
        )
        try:
            from faster_whisper import WhisperModel

            if not model_is_available(model_key):
                raise FileNotFoundError(
                    f"فایل‌های مدل «{spec['label']}» کامل یا در دسترس نیستند."
                )
            model_instance = WhisperModel(
                str(model_path),
                device="cpu",
                compute_type="int8",
                cpu_threads=CPU_THREADS,
                num_workers=1,
            )
            loaded_model_key = model_key
            model_state.update(
                state="ready",
                message=f"{spec['label']} آماده است",
                loaded_at=utc_now(),
            )
            logger.info(
                "%s loaded on CPU with int8 and %s threads",
                model_key,
                CPU_THREADS,
            )
            return model_instance
        except Exception as exc:
            model_state.update(state="error", message=str(exc))
            logger.exception("Model loading failed")
            raise


def release_model() -> None:
    global model_instance, loaded_model_key
    with model_lock:
        model_instance = None
        loaded_model_key = None
        gc.collect()
        model_state.update(
            state="idle",
            message="مدل انتخابی هنگام شروع پردازش بارگذاری می‌شود",
            model_key=None,
            model_label=None,
            loaded_at=None,
        )


def calculate_eta(started: float, ratio: float) -> int | None:
    if ratio < 0.02:
        return None
    elapsed = time.monotonic() - started
    estimate = elapsed * (1.0 - ratio) / ratio
    if not math.isfinite(estimate) or estimate < 0:
        return None
    return round(estimate)


def transcribe_nava(
    model, path: Path, cancel_event: threading.Event
) -> tuple[Iterator[TranscriptSegment], float]:
    from faster_whisper.audio import decode_audio
    from faster_whisper.vad import VadOptions, get_speech_timestamps

    sample_rate = 16_000
    max_chunk_samples = 28 * sample_rate
    audio = decode_audio(str(path), sampling_rate=sample_rate)

    def segments() -> Iterator[TranscriptSegment]:
        if cancel_event.is_set():
            raise JobCancelled()
        if len(audio) == 0:
            return
        speech = get_speech_timestamps(
            audio,
            VadOptions(max_speech_duration_s=28, min_silence_duration_ms=500),
            sampling_rate=sample_rate,
        )
        windows: list[tuple[int, int]] = []
        for span in speech:
            start, end = span["start"], span["end"]
            if windows:
                previous_start, previous_end = windows[-1]
                if start - previous_end <= 2 * sample_rate and end - previous_start <= max_chunk_samples:
                    windows[-1] = (previous_start, end)
                    continue
            windows.append((start, end))

        for start, end in windows:
            # Nava decodes text only. Use the original audio offsets for export timecodes.
            for chunk_start in range(start, end, max_chunk_samples):
                if cancel_event.is_set():
                    raise JobCancelled()
                chunk_end = min(chunk_start + max_chunk_samples, end)
                output, _ = model.transcribe(
                    audio[chunk_start:chunk_end],
                    language="fa",
                    beam_size=1,
                    temperature=0.0,
                    without_timestamps=True,
                    condition_on_previous_text=False,
                )
                text = " ".join(part.text.strip() for part in output if part.text.strip())
                yield TranscriptSegment(chunk_start / sample_rate, chunk_end / sample_rate, text)

    return segments(), len(audio) / sample_rate


def run_transcription(job_id: str) -> None:
    if ISOLATE_INFERENCE:
        run_isolated_transcription(job_id)
        return
    with jobs_lock:
        job = jobs[job_id]
        cancel_event: threading.Event = job["cancel_event"]
        upload_path = Path(job["upload_path"])
        model_key = job.get("requested_model", DEFAULT_MODEL_KEY)
        model_spec = MODEL_SPECS.get(model_key, MODEL_SPECS[DEFAULT_MODEL_KEY])
        collected: list[dict[str, Any]] = []
        job["pending_segments"] = collected

    try:
        if cancel_event.is_set():
            raise JobCancelled()
        update_job(
            job_id,
            processing=True,
            status="loading_model",
            stage=f"بارگذاری {model_spec['label']}",
            progress=7,
            started_at=utc_now(),
        )
        model = get_model(model_key)
        if cancel_event.is_set():
            raise JobCancelled()

        started = time.monotonic()
        update_job(
            job_id,
            processing=True,
            status="transcribing",
            stage="تحلیل صدا و تشخیص گفتار",
            progress=10,
            eta_seconds=None,
            transcription_started=started,
        )
        language = model_spec["forced_language"] or LANGUAGES.get(
            job.get("requested_language", "auto")
        )
        if model_key == NAVA_MODEL_KEY:
            segments_iterator, audio_duration = transcribe_nava(model, upload_path, cancel_event)
            detected_language = language
            language_probability = None
        else:
            segments_iterator, info = model.transcribe(
                str(upload_path),
                language=language,
                beam_size=5,
                vad_filter=True,
                vad_parameters={"min_silence_duration_ms": 500},
                condition_on_previous_text=True,
            )
            audio_duration = info.duration
            detected_language = info.language
            language_probability = round(float(info.language_probability or 0), 4)

        duration = max(float(audio_duration or 0), 0.001)
        update_job(
            job_id,
            processing=True,
            duration_seconds=round(duration, 2),
            detected_language=detected_language,
            language_probability=language_probability,
        )

        last_persist = 0.0
        for segment in segments_iterator:
            with jobs_lock:
                if cancel_event.is_set():
                    raise JobCancelled()
                text = segment.text.strip()
                if text:
                    collected.append({
                        "start": round(float(segment.start), 3),
                        "end": round(float(segment.end), 3),
                        "text": text,
                    })
            ratio = min(max(float(segment.end) / duration, 0.0), 0.995)
            now = time.monotonic()
            if now - last_persist >= 0.7:
                update_job(
                    job_id,
                    processing=True,
                    progress=round(10 + ratio * 88, 1),
                    processed_seconds=round(min(float(segment.end), duration), 2),
                    eta_seconds=calculate_eta(started, ratio),
                    preview=" ".join(item["text"] for item in collected[-3:])[-500:],
                )
                last_persist = now

        if cancel_event.is_set():
            raise JobCancelled()
        transcript = " ".join(item["text"] for item in collected).strip()
        elapsed = round(time.monotonic() - started, 2)
        update_job(
            job_id,
            processing=True,
            status="completed",
            stage="تکمیل شد",
            progress=100,
            eta_seconds=0,
            processed_seconds=round(duration, 2),
            transcript=transcript,
            segments=collected,
            transcription_seconds=elapsed,
            finished_at=utc_now(),
            preview=transcript[-500:],
        )
        logger.info("Job %s completed in %.2f seconds", job_id, elapsed)
    except JobCancelled:
        finish_cancelled_job(job_id)
    except Exception as exc:
        with jobs_lock:
            if cancel_event.is_set():
                finish_cancelled_job(job_id)
            else:
                logger.exception("Job %s failed", job_id)
                update_job(
                    job_id,
                    status="failed",
                    stage="خطا",
                    error=str(exc),
                    eta_seconds=None,
                    finished_at=utc_now(),
                )
    finally:
        with jobs_lock:
            job.pop("pending_segments", None)
            job.pop("transcription_started", None)
        if not PRODUCT_HOME or (not job_has_result(job) and not job.get("preserve_input")):
            remove_upload(upload_path)
        release_model()


FAULT_MESSAGES = {
    "worker_exit": "موتور تبدیل ناگهان متوقف شد. می‌توانید همین فایل را دوباره امتحان کنید.",
    "engine_exit": "در اجرای قبلی بخش پردازش برنامه متوقف شد.",
    "interrupted": "پردازش در اجرای قبلی نیمه‌تمام ماند.",
    "desktop_error": "پنجرهٔ آوانویس با خطا روبه‌رو شد.",
    "webview_error": "اجزای نمایش پنجرهٔ آوانویس با خطا روبه‌رو شدند.",
    "low_memory": "حافظهٔ در دسترس هنگام پردازش کم شد.",
    "disk_full": "فضای آزاد دیسک برای ادامهٔ کار کافی نیست.",
    "media_error": "خواندن صدای این فایل کامل نشد. سلامت فایل یا مسیر صوتی آن را بررسی کنید.",
    "model_error": "موتور نتوانست مدل انتخابی را بارگذاری کند.",
    "gpu_error": "موتور در اجرای مدل روی گرافیک با خطا روبه‌رو شد.",
    "slow_operation": "یکی از مراحل پردازش مدتی بدون پیشرفت مانده است.",
    "unexpected_error": "آوانویس هنگام انجام این کار با خطای پیش‌بینی‌نشده روبه‌رو شد.",
}


def fault_message(code: str) -> str:
    return FAULT_MESSAGES.get(code, FAULT_MESSAGES["unexpected_error"])


def report_guidance(report: dict) -> str:
    code = report["code"]
    if code == "disk_full":
        return "درایو محل دادهٔ برنامه را خالی کنید و فایل را دوباره از صف اجرا کنید."
    if code == "media_error":
        return "فایل را در پخش‌کننده باز کنید. اگر صدا پخش می‌شود، یک نسخهٔ WAV یا MP3 را امتحان کنید."
    if code == "model_error":
        return "وضعیت مدل را در تنظیمات بررسی کنید و در صورت نیاز، با مدل نصب‌شدهٔ دیگر آزمون کنید."
    if code in {"webview_error", "desktop_error"}:
        if MACOS_PRODUCT or LINUX_PRODUCT:
            return "صفحهٔ آوانویس را در مرورگر به‌روز دوباره باز کنید. اگر مشکل تکرار شد گزارش فنی را بررسی کنید."
        return "آوانویس را دوباره باز کنید. در صورت تکرار، Microsoft Edge WebView2 Runtime را بررسی کنید."
    if code == "low_memory" or report.get("min_available_mib", 1024) < 500:
        return "حافظهٔ در دسترس پایین بوده است. برنامه‌های سنگین را ببندید و دوباره تلاش کنید."
    if code == "slow_operation":
        return "اگر کندی تکرار شد، همان فایل را بعد از بستن برنامه‌های سنگین دوباره امتحان کنید."
    return ""


def run_isolated_transcription(job_id: str) -> None:
    with jobs_lock:
        job = jobs[job_id]
        stop = job["cancel_event"]
        model = job["requested_model"]
        requested_language = job.get("requested_language")
        media = job_media(job)
        live = job.get("live_input")
        collected = []
        job["pending_segments"] = collected
    recovering_audio = False
    capture_words = not live and supports_diarization(model, requested_language)
    words = []
    hardware = runtime.resources(USER_ROOT)
    language = requested_language if model == TINYASR_MODEL_KEY and requested_language in GOYA_LANGUAGES else "fa"
    chosen_base = job.get("goya_package", TINYASR_MODEL_KEY)
    if chosen_base not in GOYA_BASES:
        chosen_base = TINYASR_MODEL_KEY
    goya = runtime.goya_profile(USER_ROOT, hardware, goya_package_for(language, chosen_base)) if model == TINYASR_MODEL_KEY else None
    threads = goya["threads"]["effective"] if goya else runtime.effective_threads(USER_ROOT, hardware)
    package = model
    if goya and language == "fa":
        package = chosen_base
    if model == GIVIA_MODEL_KEY and givia_v5_ready():
        package = GIVIA_V5_PACKAGE
    if model == SHENAVA_MODEL_KEY and shenava_rizeh_ready():
        package = SHENAVA_RIZEH_PACKAGE
    if package in runtime.UNPACKED_TINYASR_PACKAGES:
        limits = runtime.goya_runtime_limits(hardware)
        threads = min(threads, 4, limits["threads"])
    tinyasr = package in runtime.TINYASR_MODELS
    mode = runtime.compute_mode(USER_ROOT) if tinyasr and package != SHENAVA_RIZEH_PACKAGE else "cpu"
    trace = runtime.diagnostics.ConversionTrace(
        model=model, language=language, threads=threads, mode=mode, input="live" if live else "file",
    )
    context = {"model": model, "threads": threads, "device": "cpu"}
    active_file = reports.folder / "active.json"
    phase = "load"
    duration = processed = 0.0
    started = time.monotonic()
    last_sample = last_progress = 0.0
    slow_reported = memory_reported = terminal = False
    backend = "cpu"
    fallback_from_gpu = False
    previous_parts = []
    failure = None

    def trace_snapshot(status):
        return trace.snapshot(
            status, last_phase=phase, device=job.get("inference_device"), error=failure,
            audio_ms=round((live.received / 32000 if live else duration) * 1000),
            processed_ms=round(processed * 1000),
            transcription_ms=round((job.get("transcription_seconds") or 0) * 1000),
            min_available_mib=context.get("min_available_mib"),
            min_commit_mib=context.get("min_commit_mib"),
        )

    def restore_partial() -> None:
        # A failed attempt can have more text than the attempt that followed it.
        if previous_parts and (not collected or previous_parts[-1]["end"] > collected[-1]["end"]):
            with jobs_lock:
                collected[:] = previous_parts

    def observe(current_phase: str, waited: float = 0.0) -> None:
        nonlocal last_sample, slow_reported, memory_reported
        now = time.monotonic()
        if now - last_sample < 3:
            return
        last_sample = now
        sample = runtime.resources(USER_ROOT)
        available = sample.get("available_mib", 1024)
        commit = sample.get("commit_available_mib", 1024)
        context.update(duration_seconds=int(duration), processed_seconds=int(processed),
                       min_available_mib=min(available, context.get("min_available_mib", available)),
                       min_commit_mib=min(commit, context.get("min_commit_mib", commit)))
        try:
            runtime.write_json(active_file, {**context, "phase": current_phase,
                                             "diagnostic_conversion": trace_snapshot("running")})
        except OSError:
            pass
        if not memory_reported and (available < 128 or sample.get("commit_available_mib", 1024) < 256):
            memory_reported = True
            reports.record("low_memory", current_phase, context, prompt=False)
        if not slow_reported and waited >= 120 and not (live and current_phase == "decode"):
            slow_reported = True
            reports.record("slow_operation", current_phase, context, prompt=False)

    def progress() -> None:
        nonlocal last_progress
        now = time.monotonic()
        if now - last_progress < 0.7:
            return
        last_progress = now
        ratio = min(processed / duration, 0.995) if duration else 0.0
        update_job(job_id, processing=True, progress=round(10 + ratio * 88, 1),
                   duration_seconds=round(duration, 2) if duration else None, processed_seconds=round(processed, 2),
                   eta_seconds=calculate_eta(started, ratio),
                   preview=" ".join(item["text"] for item in collected[-3:])[-500:])

    try:
        if stop.is_set():
            raise JobCancelled()
        actual_package = TINYASR_ARABIC_PACKAGE if language == "ar" else package
        label = job_model_label(dict(job, inference_package=actual_package))
        update_job(job_id, processing=True, status="loading_model",
                   inference_package=actual_package, model_label=label,
                   stage=f"بارگذاری {label}", progress=7, started_at=utc_now())
        observe(phase)
        with checkpoint_file(job_id).open("w", encoding="utf-8", buffering=1) as checkpoint:
            payload = {"action": "live" if live else "convert", "model": package,
                       "model_path": str(model_paths[package]), "media": str(media),
                       "threads": threads, "device": "cpu"}
            if not live and job.get("decode_retry"):
                payload["decode_threads"] = 1
            if capture_words:
                payload["capture_words"] = True
            if goya:
                payload["beam"] = goya["beam"]["effective"]
                payload["language"] = language
                if language == "ar":
                    payload["model_path"] = str(model_setup.paths[TINYASR_ARABIC_PACKAGE])
            elif package in runtime.UNPACKED_TINYASR_PACKAGES:
                payload["beam"] = min(4, limits["beam"])
            trace.settings.update(package=actual_package, beam=payload.get("beam"))
            if not tinyasr:
                trace.start_attempt("sherpa_onnx" if model in runtime.LIVE_MODELS else "ctranslate2")
            events = (
                runtime.tinyasr_events(payload, stop, observe, mode, live=live)
                if tinyasr else runtime.worker_events(payload, stop, observe, **({"live": live} if live else {}))
            )
            for event in events:
                kind = event["kind"]
                if kind == "backend":
                    backend = event["backend"]
                    trace.start_attempt(backend)
                    context["device"] = "cuda" if backend == "cuda" else "cpu"
                elif kind == "fallback":
                    logger.info("%s: %s failed (%s), trying the next backend", model, backend, event["code"])
                    trace.change_phase(event.get("phase", phase))
                    trace.finish_attempt("fallback", failure=event["code"], location=event.get("location"),
                                         exit_code=event.get("exit_code"))
                    reports.record(event["code"], event.get("phase", phase),
                                   {**context, "backend": backend, **(event.get("location") or {})},
                                   event.get("exit_code"), prompt=False)
                    fallback_from_gpu |= backend in {"cuda", "direct3d"}
                    with jobs_lock:
                        if collected and (not previous_parts or collected[-1]["end"] > previous_parts[-1]["end"]):
                            previous_parts = collected.copy()
                        collected.clear()
                        words.clear()
                        checkpoint.seek(0)
                        checkpoint.truncate()
                        duration = processed = last_progress = 0.0
                        update_job(job_id, processing=True, status="loading_model", progress=7, preview="",
                                   processed_seconds=0, eta_seconds=None, inference_device=None,
                                   stage="در حال تلاش دوباره برای تبدیل")
                elif kind == "phase":
                    phase = event["phase"]
                    trace.change_phase(phase)
                elif kind == "recovery":
                    recovering_audio = True
                    update_job(job_id, processing=True, stage="بازیابی بخش‌های خواندنی فایل صوتی", eta_seconds=None)
                elif kind == "metrics":
                    trace.metrics(**{key: value for key, value in event.items() if key != "kind"})
                elif kind == "loaded":
                    started = time.monotonic()
                    device = "cpu_fallback" if fallback_from_gpu and backend not in {"cuda", "direct3d"} else "cpu"
                    trace.metrics(device=device)
                    with jobs_lock:
                        update_job(job_id, processing=True, status="transcribing",
                                   stage="تبدیل گفتار" if job.get("diarization_requested") else "تحلیل صدا و تشخیص گفتار",
                                   progress=10, eta_seconds=None,
                                   transcription_started=started, detected_language=language,
                                   inference_device=device,
                                   inference_backend="native" if backend in {"direct3d", "cuda"} else backend)
                        model_state.update(state="ready", model_key=model, model_label=job_model_label(job),
                                           loaded_at=utc_now(), message="مدل آماده است")
                    logger.info("%s loaded using %s with %s CPU threads", model, backend, threads)
                elif kind == "device":
                    device = event["device"]
                    if device in {"cuda", "direct3d", "cpu_fallback"}:
                        trace.metrics(device=device)
                        context["device"] = device
                        stage = ("ادامهٔ تشخیص گفتار با پردازنده" if device == "cpu_fallback"
                                 else "تشخیص گفتار با کمک گرافیک")
                        update_job(job_id, processing=True, stage=stage, inference_device=device)
                elif kind in {"audio", "done"}:
                    duration = float(event["duration"])
                elif kind == "segment":
                    with jobs_lock:
                        if stop.is_set():
                            raise JobCancelled()
                        part = {"start": round(event["start"], 3), "end": round(event["end"], 3),
                                "text": event["text"]}
                        if event.get("stream_recovered"):
                            part["stream_recovered"] = True
                        checkpoint.write(json.dumps(part, ensure_ascii=False) + "\n")
                        collected.append(part)
                        if capture_words:
                            words.extend(event.get("words", ()))
                        if live:
                            live.preview = None
                        processed = max(processed, event["end"])
                elif kind == "preview" and live:
                    with jobs_lock:
                        live.preview = ({key: event[key] for key in ("start", "end", "text")}
                                        if event.get("text") else None)
                elif kind == "progress":
                    processed = max(processed, event["seconds"])
                observe(phase)
                if kind in {"audio", "segment", "progress"}:
                    progress()
        if stop.is_set():
            raise JobCancelled()
        text = " ".join(item["text"] for item in collected).strip()
        elapsed = round(time.monotonic() - started, 2)
        if live and not duration:
            finish_cancelled_job(job_id)
            terminal = True
            return
        finished = utc_now()
        extra = {"history_saved_at": finished, "file_size": media.stat().st_size} if live else {}
        if capture_words:
            extra.update(words=words, duration_samples=round(duration * 16000))
            if job.get("diarization_requested"):
                extra["diarization"] = diarization_state("queued", "آماده‌سازی تفکیک گویندگان")
        update_job(job_id, processing=True, status="completed", stage="تکمیل شد", progress=100, eta_seconds=0,
                   duration_seconds=round(duration, 2), processed_seconds=round(duration, 2), transcript=text,
                   segments=collected, transcription_seconds=elapsed, finished_at=finished, preview=text[-500:], **extra)
        logger.info("Job %s completed in %.2f seconds", job_id, elapsed)
        terminal = True
    except JobCancelled:
        restore_partial()
        finish_cancelled_job(job_id)
        terminal = True
    except Exception as error:
        restore_partial()
        if stop.is_set():
            finish_cancelled_job(job_id)
        else:
            if isinstance(error, runtime.WorkerFailure):
                code, phase, exit_code = error.code, error.phase, error.exit_code
                context.update(error.location)
            else:
                code, exit_code = runtime.fault_code(error, phase), None
                context.update(runtime.fault_location(error))
                logger.exception("Unexpected transcription error")
            failure = code
            trace.change_phase(phase)
            trace.finish_attempt("failed", failure=code,
                                 location=error.location if isinstance(error, runtime.WorkerFailure) else None,
                                 exit_code=exit_code)
            context.update(duration_seconds=int(duration), processed_seconds=int(processed))
            reports.record(code, phase, {**context, "backend": backend,
                                       "audio_ms": round(duration * 1000), "processed_ms": round(processed * 1000)},
                           exit_code)
            if live and live.preview:
                collected.append(live.preview)
            if code == "media_error" and not collected and not PRODUCT_HOME:
                update_job(job_id, status="failed", stage="خطا", error=fault_message(code), eta_seconds=None, finished_at=utc_now())
                remove_upload(media)
            else:
                result = interrupted_result(job, collected, fault_message(code))
                if code == "media_error" and not live:
                    # Preserve the input even when the first audio window failed.
                    # A retry decodes with one thread but keeps the inference settings.
                    result["decode_retry"] = True
                    result["processed_seconds"] = max(result["processed_seconds"], round(processed, 2))
                    if duration:
                        result["duration_seconds"] = round(duration, 2)
                    if recovering_audio and collected:
                        result["error"] += " متن بازیابی‌شده ممکن است بخش‌هایی جاافتاده و زمان‌بندی تقریبی داشته باشد."
                    result["error"] += " فایل اولیه برای تلاش دوباره حفظ شد."
                update_job(job_id, **result)
        terminal = True
    finally:
        with jobs_lock:
            job.pop("pending_segments", None)
            job.pop("transcription_started", None)
            if live:
                live.finished.set()
                while True:
                    try:
                        live.packets.get_nowait()
                    except queue.Empty:
                        break
            model_state.update(state="idle", model_key=None, model_label=None, loaded_at=None,
                               message="مدل هنگام شروع پردازش بارگذاری می‌شود")
        if terminal:
            status = job["status"]
            trace.finish_attempt(status, failure=failure)
            if snapshot := trace_snapshot(status):
                reports.remember("conversions", snapshot)
            if live:
                reports.event("live", status, "finish", model=model, error=failure, archive=False,
                              recorded_ms=live.received // 32)
            remove_upload(active_file)
            remove_upload(checkpoint_file(job_id))
            if discard_cancelled_input(job):
                remove_upload(media)


def run_diarization(job_id):
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or (job.get("diarization") or {}).get("status") != "queued":
            return
        stop = job["cancel_event"]
    phase = "diarize"
    started = time.monotonic()
    try:
        with jobs_lock:
            update_job(job_id, processing=True, diarization=diarization_state("running", "تفکیک گویندگان"))
        limit = job.get("speaker_limit", 0)
        if limit == 1:
            conversation = diarization.single_speaker(job["words"])
            with jobs_lock:
                if stop.is_set():
                    raise JobCancelled()
                update_job(job_id, processing=True, conversation=conversation,
                           diarization=diarization_state("completed", "متن تک‌گوینده آماده است", progress=100,
                                                         elapsed_seconds=round(time.monotonic()-started, 3), finished_at=utc_now()),
                           edit_revision=job.get("edit_revision", 0) + 1)
            return
        if not diarization_ready():
            raise runtime.WorkerFailure("model_error", phase)
        threads = min(4, runtime.effective_threads(USER_ROOT))
        payload = {"action": "diarize", "model": DIARIZATION_PACKAGE,
                   "speaker_limit": limit,
                   "model_path": str(model_paths[DIARIZATION_PACKAGE]), "media": str(job_media(job)),
                   "job_path": str(job_file(job_id)), "threads": threads,
                   "duration_samples": job.get("duration_samples")}
        if job.get("decode_retry"):
            payload["decode_threads"] = 1
        result = None
        for event in runtime.worker_events(payload, stop, timeout=180):
            kind = event["kind"]
            with jobs_lock:
                if stop.is_set():
                    break
                if kind == "windows":
                    job["diarization"] = diarization_state(
                        "running", "تفکیک گویندگان", progress=round(95 * event["done"] / event["total"], 1))
                elif kind == "phase" and event["phase"] == "align":
                    phase = "align"
                    job["diarization"] = diarization_state("running", "تطبیق گوینده با کلمات", progress=98)
                elif kind == "done":
                    result = event
        if stop.is_set():
            raise JobCancelled()
        if result is None:
            raise runtime.WorkerFailure("worker_exit", phase)
        conversation = result["conversation"]
        details = {key: result[key] for key in ("load_seconds", "decode_seconds", "speaker_seconds",
                                               "alignment_seconds", "peak_working_set_mib")}
        details["elapsed_seconds"] = result["elapsed"]
        details["finished_at"] = utc_now()
        with jobs_lock:
            update_job(job_id, processing=True, conversation=conversation,
                       diarization=diarization_state("completed", "تفکیک گویندگان آماده است", progress=100, **details),
                       edit_revision=job.get("edit_revision", 0) + 1)
    except Exception as error:
        with jobs_lock:
            if stop.is_set() or isinstance(error, JobCancelled):
                if (job.get("diarization") or {}).get("status") in diarization.ACTIVE:
                    finish_diarization_cancel(job_id)
                return
            code = error.code if isinstance(error, runtime.WorkerFailure) else runtime.fault_code(error, phase)
            stage = "تطبیق گوینده با کلمات" if phase == "align" else "تفکیک گویندگان"
            update_job(job_id, diarization=diarization_state(
                "failed", f"خطا در {stage}", error=fault_message(code),
                code=code, phase=phase, finished_at=utc_now(), elapsed_seconds=round(time.monotonic() - started, 3)))
        logger.warning("Diarization failed: phase=%s code=%s elapsed=%.3f", phase, code, time.monotonic() - started)
        reports.record(code, "transcribe", {"model": TINYASR_MODEL_KEY, "device": "cpu"},
                       error.exit_code if isinstance(error, runtime.WorkerFailure) else None)


def run_jobs(job_ids: list[str]) -> None:
    for job_id in job_ids:
        with jobs_lock:
            if stopping:
                return
        try:
            run_transcription(job_id)
            run_diarization(job_id)
        except Exception:
            logger.exception("Unexpected error while processing queued job %s", job_id)
            # A second I/O error while saving an interrupted result must not
            # leave a phantom active job blocking recordings, updates and exit.
            with jobs_lock:
                job = jobs.get(job_id)
                if PRODUCT_HOME and job and job_is_active(job):
                    if job["status"] == "completed":
                        job["diarization"] = diarization_state(
                            "interrupted", "تفکیک متوقف شد",
                            error="ذخیرهٔ گفت‌وگو انجام نشد. متن اصلی در دسترس است.")
                    else:
                        parts = saved_segments(job_id) or job.get("pending_segments", [])
                        job.update(interrupted_result(
                            job, parts, "پردازش متوقف شد. فضای آزاد و دسترسی نوشتن را بررسی کنید. "
                                        "پیش از تلاش دوباره، از متن آماده‌شده یک نسخه بگیرید."))
                        if live := job.get("live_input"):
                            live.finished.set()
                    try:
                        persist_job(job)
                    except OSError:
                        pass  # Keep the original media and checkpoint for next startup.
            if reports:
                reports.record("unexpected_error", "transcribe")


def result_text(job: dict[str, Any]) -> str:
    if isinstance(job.get("edited_text"), str):
        return job["edited_text"]
    if isinstance(job.get("conversation_plain"), str):
        return job["conversation_plain"]
    return job.get("transcript") or " ".join(segment["text"] for segment in job.get("segments", []))


def transcript_paragraphs(job: dict[str, Any], view="plain") -> Iterator[str]:
    if view == "conversation":
        for line in diarization.conversation_lines(job["conversation"]):
            yield from line.split("\n")
        return
    sentence_boundary = re.compile(r'(?<=[.!?؟…])[»”’")\]]*(\s+)(?=\S)')
    for line in result_text(job).splitlines():
        line = line.strip()
        if not line:
            continue
        start = 0
        for count, boundary in enumerate(sentence_boundary.finditer(line), start=1):
            if count % 5 == 0:
                yield line[start:boundary.start(1)]
                start = boundary.end()
        yield line[start:]


def markdown_for(job: dict[str, Any], view="plain") -> str:
    if view == "conversation":
        text = "\n\n".join(line.replace("\n", "  \n") for line in diarization.conversation_lines(job["conversation"]))
    else:
        text = "\n\n".join(transcript_paragraphs(job))
    return text + "\n" if text else ""


def find_pdf_font() -> Path:
    for name in ("tahoma.ttf", "arial.ttf", "segoeui.ttf"):
        font = Path(r"C:\Windows\Fonts") / name
        if font.exists():
            return font
    bundled = BASE_DIR / "static" / "fonts" / "Vazirmatn.ttf"
    if bundled.is_file():
        return bundled
    raise FileNotFoundError("فونت Unicode مناسب برای ساخت PDF پیدا نشد.")


def is_rtl(text: str) -> bool:
    return bool(re.search(r"[\u0600-\u06ff]", text))


def pdf_for(job: dict[str, Any], view="plain") -> bytes:
    from fpdf import FPDF

    pdf = FPDF(format="A4", unit="mm")
    pdf.set_margins(18, 18, 18)
    pdf.set_auto_page_break(auto=True, margin=18)
    pdf.add_font("Transcript", fname=str(find_pdf_font()))
    pdf.set_title(job.get("history_title") or job["original_name"])
    pdf.set_author("AvaNevis")
    pdf.set_creator("AvaNevis")
    pdf.set_text_shaping(True)
    pdf.add_page()

    pdf.set_font("Transcript", size=11)
    pdf.set_text_color(24, 31, 43)
    for paragraph in transcript_paragraphs(job, view):
        pdf.multi_cell(0, 7, paragraph.expandtabs(4), align="R" if is_rtl(paragraph) else "L", new_x="LMARGIN")
        pdf.ln(3)
    return bytes(pdf.output())


INVALID_DOCUMENT_CHARACTERS = re.compile(r"[\x00-\x08\x0b-\x1f\ud800-\udfff\ufffe\uffff]")
DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
WORD_LATIN_PART = r"[A-Za-z0-9\u00c0-\u00d6\u00d8-\u00f6\u00f8-\u024f][A-Za-z0-9\u00c0-\u00d6\u00d8-\u00f6\u00f8-\u024f@_:./#%?&=+'’\-]*"
WORD_LATIN_PHRASE = re.compile(rf"({WORD_LATIN_PART}(?: +{WORD_LATIN_PART})*)")


def word_runs(text: str) -> Iterator[tuple[str, str, bool]]:
    """Keep the original Unicode text and assign direction to complete phrases."""
    if not is_rtl(text):
        yield text, "Times New Roman", False
        return
    for index, chunk in enumerate(WORD_LATIN_PHRASE.split(text)):
        if not chunk:
            continue
        if index % 2:
            # Separating the spaces in a name like "Main Hall 5" reverses the words.
            yield chunk, "Times New Roman", False
            continue
        # Older B Lotus versions display a detached dotted circle for a combining
        # hamza. Keep the affected word intact and retain B Lotus for the rest.
        for marked, words in groupby(re.findall(r"\s+|\S+", chunk),
                                     key=lambda t: "\u0654" in t or "\u0655" in t):
            yield "".join(words), "Times New Roman" if marked else "B Lotus", True


def docx_for(job: dict[str, Any], view="plain") -> bytes:
    # A Word document with only an editable body needs three parts in the Open XML package.
    document = ET.Element("w:document", {"xmlns:w": "http://schemas.openxmlformats.org/wordprocessingml/2006/main"})
    body = ET.SubElement(document, "w:body")
    for text in transcript_paragraphs(job, view):
        paragraph = ET.SubElement(body, "w:p")
        options = ET.SubElement(paragraph, "w:pPr")
        # A Latin paragraph in Persian minutes still belongs at the right
        # margin. Forcing RTL also puts the final period first in Writer.
        rtl = is_rtl(text)
        if rtl:
            ET.SubElement(options, "w:bidi")
        ET.SubElement(options, "w:spacing", {"w:after": "120"})
        # Word mirrors physical "right" under w:bidi. Logical "start" is the
        # right edge of an RTL paragraph, including when a line wraps.
        align = "left" if job.get("requested_language") == "en" else "right"
        ET.SubElement(options, "w:jc", {"w:val": "start" if rtl else align})
        for value, font, run_rtl in word_runs(INVALID_DOCUMENT_CHARACTERS.sub("", text)):
            run = ET.SubElement(paragraph, "w:r")
            properties = ET.SubElement(run, "w:rPr")
            ET.SubElement(properties, "w:rFonts", {
                "w:ascii": font, "w:hAnsi": font, "w:eastAsia": font, "w:cs": font,
            })
            ET.SubElement(properties, "w:sz", {"w:val": "28"})
            ET.SubElement(properties, "w:szCs", {"w:val": "28"})
            if run_rtl:
                ET.SubElement(properties, "w:rtl")
            for index, chunk in enumerate(value.split("\t")):
                if index:
                    ET.SubElement(run, "w:tab")
                ET.SubElement(run, "w:t", {"xml:space": "preserve"}).text = chunk
    section = ET.SubElement(body, "w:sectPr")
    ET.SubElement(section, "w:pgSz", {"w:w": "11906", "w:h": "16838"})
    ET.SubElement(section, "w:pgMar", {
        "w:top": "1020", "w:right": "1020", "w:bottom": "1020", "w:left": "1020",
        "w:header": "510", "w:footer": "510", "w:gutter": "0",
    })
    output = BytesIO()
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as package:
        package.writestr("[Content_Types].xml",
                         '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                         '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                         '<Override PartName="/word/document.xml" '
                         'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
                         '</Types>')
        package.writestr("_rels/.rels",
                         '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                         '<Relationship Id="rId1" Target="word/document.xml" '
                         'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/>'
                         '</Relationships>')
        package.writestr("word/document.xml", ET.tostring(document, encoding="utf-8", xml_declaration=True))
    return output.getvalue()


def transcript_filename(job: dict[str, Any], extension: str, *, view="plain") -> str:
    title = job.get("history_title") or Path(job["original_name"]).stem
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f]', "-", title).strip(" .")
    # Leave room for the extension even when all characters occupy multiple bytes.
    suffix = " - تفکیک گویندگان" if view == "conversation" else ""
    name = name.encode("utf-8")[:240 - len(suffix.encode("utf-8"))].decode("utf-8", errors="ignore").rstrip(" .") or "transcript"
    if re.fullmatch(r"CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]", name.split(".")[0].rstrip(), re.IGNORECASE):
        name = f"_{name}"
    return f"{name}{suffix}.{extension}"


@app.errorhandler(RequestEntityTooLarge)
def file_too_large(_error):
    if request.endpoint == "receive_live_chunk":
        return jsonify(error="بستهٔ صوتی ضبط از ۴ ثانیه بلندتر است."), 413
    if request.endpoint in {"edit_transcript", "job_diarization"}:
        return jsonify(error="حجم ویرایش از سقف ۱۶ مگابایت بیشتر است. پیش از کوتاه کردن متن از آن کپی بگیرید."), 413
    if request.endpoint not in {"create_batch", "create_job"}:
        return jsonify(error="حجم داده برای این درخواست بیش از حد مجاز است."), 413
    return jsonify(error="حجم کل فایل‌های بارگذاری‌شده از سقف ۱۰ گیگابایت بیشتر است."), 413


@app.get("/")
def index():
    if PRODUCT_HOME and not request.args:
        with jobs_lock:
            view = read_view()
        if view:
            return redirect(f"/?{urlencode(view)}")
    models = public_model_specs()
    hardware = runtime.resources(USER_ROOT) if ISOLATE_INFERENCE else {}
    visual_quality = "light" if hardware.get("ram_mib", 8192) < 7000 or hardware.get("logical_cpus", 4) < 4 else "high"
    return render_template(
        "index.html",
        media_extensions=sorted(ALLOWED_EXTENSIONS),
        max_upload_bytes=MAX_UPLOAD_BYTES,
        models=models,
        has_models=any(model["available"] for model in models),
        default_model=selected_default_model(),
        product=bool(PRODUCT_HOME),
        linux_product=LINUX_PRODUCT,
        macos_product=MACOS_PRODUCT,
        windows_product=WINDOWS_PRODUCT,
        diarization_package=DIARIZATION_PACKAGE if DIARIZATION_PRODUCT else None,
        diarization_ready=diarization_ready() if DIARIZATION_PRODUCT else False,
        product_updater=updater is not None,
        feedback_max_length=runtime.FEEDBACK_MAX_LENGTH,
        version=APP_VERSION,
        cpu_thread_limit=runtime.thread_limit(hardware) if hardware else 0,
        cpu_thread_choice=runtime.configured_threads(USER_ROOT, hardware) if hardware else 0,
        goya_profile=runtime.goya_profile(USER_ROOT, hardware, goya_base()) if hardware else {},
        goya_base_state=goya_base_state() if PRODUCT_HOME else {},
        permissions=runtime.read_json(USER_ROOT / "permissions.json") if PRODUCT_HOME else {},
        gpu_compute=bool(hardware) and runtime.has_gpu_package(),
        catalog=model_setup.catalog() if PRODUCT_HOME else {},
        live_models=[model for model in models if model["key"] in live_model_keys()],
        goya_live=TINYASR_MODEL_KEY in live_model_keys(),
        nemotron_model_key=runtime.NEMOTRON_MODEL_KEY,
        whats_new=updater.whats_new() if updater else [],
        models_dir=MODELS_DIR,
        has_iransans=interface_font() is not None,
        visual_quality=visual_quality,
        wave_mode=runtime.wave_mode(USER_ROOT) if PRODUCT_HOME else "auto",
        theme_mode=appearance_mode(),
    )


@app.get("/api/health")
def health():
    if LAUNCH_TOKEN and not hmac.compare_digest(
        request.headers.get("X-Whisper-Launch", "").encode("utf-8"), LAUNCH_TOKEN.encode("utf-8")
    ):
        abort(403)
    return jsonify(ok=not stopping, service="local-whisper", model=model_state["state"]), 503 if stopping else 200


@app.get("/api/system")
def system_info():
    with jobs_lock:
        active = next((job for job in jobs.values() if job_is_active(job)), None)
        latest = max((job for job in jobs.values() if job.get("batch_id")),
                     key=lambda job: job.get("created_at") or "", default=None)
        last_batch = latest["batch_id"] if latest else None
        pending_title = pending_result_title() if PRODUCT_HOME else None
    return jsonify(
        model=selected_default_model(),
        default_model=selected_default_model(),
        models=public_model_specs(),
        device="GPU+CPU" if active and active.get("inference_device") in {"direct3d", "cuda"} else "CPU",
        compute_type="int8",
        cpu_threads=runtime.effective_threads(USER_ROOT) if ISOLATE_INFERENCE else CPU_THREADS,
        model_state=dict(model_state),
        transcription_active=bool(active and not active.get("live_input")),
        active_model=active["requested_model"] if active and not active.get("live_input") else None,
        last_batch=last_batch,
        pending_title=pending_title,
        diarization_ready=diarization_ready(),
        version=APP_VERSION,
    )


@app.put("/api/hardware/threads")
def save_cpu_threads():
    if not ISOLATE_INFERENCE:
        abort(404)
    payload = request.get_json(silent=True)
    threads = payload.get("threads") if isinstance(payload, dict) else None
    system = runtime.resources(USER_ROOT)
    if type(threads) is not int or not 0 <= threads <= runtime.thread_limit(system):
        return jsonify(error="تعداد رشته‌های پردازنده برای این دستگاه معتبر نیست."), 400
    try:
        with jobs_lock:
            path = USER_ROOT / "performance.json"
            runtime.write_json(path, {**runtime.read_json(path), "threads": threads})
    except OSError:
        return jsonify(error="تنظیم ذخیره نشد. دوباره تلاش کنید."), 503
    return jsonify(threads=threads, effective=runtime.effective_threads(USER_ROOT, system))


@app.put("/api/hardware/compute")
def save_compute_mode():
    if not ISOLATE_INFERENCE or not runtime.has_gpu_package():
        abort(404)
    payload = request.get_json(silent=True)
    compute = payload.get("compute") if isinstance(payload, dict) else None
    if compute not in runtime.COMPUTE_MODES + runtime.LEGACY_COMPUTE_MODES:
        return jsonify(error="روش پردازش انتخاب‌شده معتبر نیست."), 400
    # Older cached clients can still submit a setting, but the only effective
    # product policy is automatic. Do not disturb thread/appearance settings.
    compute = "auto"
    try:
        with jobs_lock:
            path = USER_ROOT / "performance.json"
            runtime.write_json(path, {**runtime.read_json(path), "compute": compute})
    except OSError:
        return jsonify(error="تنظیم ذخیره نشد. دوباره تلاش کنید."), 503
    return jsonify(compute=compute)


@app.route("/api/hardware/goya", methods=["GET", "PUT"])
def goya_hardware():
    if not ISOLATE_INFERENCE:
        abort(404)
    system = runtime.resources(USER_ROOT)
    expected = None
    changes = {}
    if request.method == "PUT":
        payload = request.get_json(silent=True)
        if not isinstance(payload, dict) or ("expected_base" in payload and payload["expected_base"] not in GOYA_BASES):
            return jsonify(error="مدل پایهٔ گویا معتبر نیست."), 400
        expected = payload.get("expected_base")
        changes = {key: value for key, value in payload.items() if key != "expected_base"}
        limits = runtime.goya_limits(system)
        if not changes or any(
            field not in limits or type(value) is not int or not 0 <= value <= limits[field]
            for field, value in changes.items()
        ):
            return jsonify(error="تنظیم گویا با منابع فعلی دستگاه سازگار نیست."), 400
    # A second tab or a completed download can change the base while this form is open.
    with jobs_lock:
        base = goya_base()
        if expected is not None and expected != base:
            return jsonify(error="مدل پایهٔ گویا تغییر کرده است. تنظیم ذخیره نشد. مقدار تازه را بررسی کنید."), 409
        if changes:
            path = USER_ROOT / ("goya-persian-performance.json" if base == TINYASR_PERSIAN_PACKAGE else "goya-performance.json")
            try:
                runtime.write_json(path, {**runtime.read_json(path), **changes})
            except OSError:
                return jsonify(error="تنظیم ذخیره نشد. دوباره تلاش کنید."), 503
        return jsonify(base=base, **runtime.goya_profile(USER_ROOT, system, base))


@app.route("/api/goya/base", methods=["GET", "PUT"])
def select_goya_base():
    if not PRODUCT_HOME:
        abort(404)
    if request.method == "GET":
        return jsonify(goya_base_state())
    payload = request.get_json(silent=True)
    base = payload.get("base") if isinstance(payload, dict) else None
    if base not in GOYA_BASES:
        return jsonify(error="مدل پایهٔ گویا معتبر نیست."), 400
    try:
        with jobs_lock:
            if stopping or uploads_active or model_setup.status()["state"] == "working" or any(job_is_active(job) for job in jobs.values()):
                return jsonify(error="پس از پایان پردازش یا دانلود مدل، دوباره تلاش کنید."), 409
            ready = goya_base_ready(base)
            if not ready:
                model_setup.start(base, "online")
            runtime.write_json(USER_ROOT / "goya-base.json", {"base": base if ready else goya_base(), "pending": None if ready else base})
    except (OSError, SetupError) as error:
        return jsonify(error=str(error) if isinstance(error, SetupError) else "تنظیم ذخیره نشد."), 400
    return jsonify(goya_base_state()), 200 if ready else 202


@app.route("/api/permissions", methods=["GET", "PUT"])
def setup_permissions():
    if not PRODUCT_HOME:
        abort(404)
    path = USER_ROOT / "permissions.json"
    if request.method == "PUT":
        payload = request.get_json(silent=True)
        state = payload.get("microphone") if isinstance(payload, dict) else None
        if state not in ("granted", "denied", "unknown") or type(payload.get("reviewed")) is not bool:
            abort(400)
        try:
            with jobs_lock:
                saved = runtime.read_json(path)
                saved["microphone"] = state
                if payload["reviewed"]:
                    saved["version"] = APP_VERSION
                runtime.write_json(path, saved)
        except OSError:
            return jsonify(error="ثبت وضعیت دسترسی انجام نشد."), 503
    return jsonify(runtime.read_json(path))


THEME_MODES = ("auto", "dark", "light")


def appearance_mode():
    if not PRODUCT_HOME:
        return "auto"
    value = runtime.read_json(USER_ROOT / "appearance.json").get("theme")
    return value if value in THEME_MODES else "auto"


@app.post("/api/theme")
def save_theme():
    if not PRODUCT_HOME:
        abort(404)
    payload = request.get_json(silent=True)
    theme = payload.get("theme") if isinstance(payload, dict) else None
    if theme not in THEME_MODES:
        return jsonify(error="حالت نمایش معتبر نیست."), 400
    try:
        with jobs_lock:
            path = USER_ROOT / "appearance.json"
            runtime.write_json(path, {**runtime.read_json(path), "theme": theme})
    except OSError:
        return jsonify(error="تنظیم ظاهر ذخیره نشد."), 500
    return jsonify(theme=theme)


@app.put("/api/hardware/wave")
def save_wave_mode():
    if not PRODUCT_HOME:
        abort(404)
    payload = request.get_json(silent=True)
    wave = payload.get("wave") if isinstance(payload, dict) else None
    if wave not in runtime.WAVE_MODES:
        return jsonify(error="حالت موج پس‌زمینه معتبر نیست."), 400
    try:
        with jobs_lock:
            path = USER_ROOT / "performance.json"
            runtime.write_json(path, {**runtime.read_json(path), "wave": wave})
    except OSError:
        return jsonify(error="تنظیم ذخیره نشد. دوباره تلاش کنید."), 503
    return jsonify(wave=wave)


@app.route("/api/update", methods=["GET", "POST"])
def product_update():
    global stopping
    if not updater:
        abort(404)
    if request.method == "GET":
        return jsonify(updater.public())
    payload = request.get_json(silent=True)
    action = payload.get("action") if isinstance(payload, dict) else None
    try:
        if action == "acknowledge-changes":
            updater.acknowledge_changes(payload.get("version"))
            return "", 204
        if action == "check":
            updater.check()
        elif action == "download" and payload.get("confirmed") is True:
            updater.start_download()
        elif action in ("pause", "cancel"):
            updater.control(action)
        elif action == "install" and WINDOWS_PRODUCT and payload.get("confirmed") is True:
            with jobs_lock:
                if stopping or uploads_active or model_setup.status()["state"] == "working" or any(
                    job_is_active(job) for job in jobs.values()
                ):
                    raise UpdateError("پس از پایان بارگذاری فایل‌ها یا پردازش جاری، نسخهٔ تازه را نصب کنید.")
                updater.begin_install()
                stopping = True
                setup_worker_stop.set()
            threading.Timer(1, os._exit, args=(0,)).start()
        else:
            abort(400)
    except UpdateError as error:
        return jsonify(error=str(error)), 409
    except OSError:
        return jsonify(error="دسترسی به فایل‌های به‌روزرسانی ممکن نشد. فضای ذخیره‌سازی را بررسی کنید."), 503
    return jsonify(updater.public()), 202


@app.get("/api/update/download")
def download_desktop_update():
    if not (LINUX_PRODUCT or MACOS_PRODUCT) or not updater:
        abort(404)
    try:
        package, filename = updater.open_verified_package()
    except UpdateError as error:
        return jsonify(error=str(error)), 409
    try:
        mime_type = "application/x-apple-diskimage" if MACOS_PRODUCT else "application/vnd.debian.binary-package"
        response = send_file(package, mimetype=mime_type, as_attachment=True, download_name=filename)
        response.content_length = os.fstat(package.fileno()).st_size
        response.cache_control.no_store = True
        return response
    except Exception:
        package.close()
        raise


MICROPHONE_GUIDANCE = {
    "permission_denied": ("اجازهٔ استفاده از میکروفون داده نشد.",
                          "برای تبدیل فایل نیازی به این اجازه ندارید. برای ضبط، دسترسی میکروفون را فعال کنید."),
    "device_missing": ("میکروفون انتخابی در دسترس نبود.",
                       "اتصال میکروفون را بررسی کنید یا ورودی دیگری انتخاب کنید."),
    "device_busy": ("میکروفون در حال استفاده بود یا آماده نشد.",
                    "برنامه‌های دیگری را که از این ورودی استفاده می‌کنند ببندید و دوباره امتحان کنید."),
    "unsupported": ("امکان استفاده از میکروفون در این محیط وجود نداشت.",
                    "از مرورگر به‌روز با پشتیبانی از ضبط صدا استفاده کنید."),
}


def describe_report(report_id, report, revision):
    manual = report["code"] == "manual_report"
    message = "گزارش فنی به درخواست شما آماده شد." if manual else fault_message(report["code"])
    guidance = "" if manual else report_guidance(report)
    # The envelope uses the legacy intake's coarse codes. An archive can
    # contain newer errors too, so select the exact event behind this entry.
    trigger = next((item for item in report.get("errors", ()) if item.get("id") == report_id), None)
    condition = runtime.diagnostics.microphone_condition(trigger)
    if condition:
        message, guidance = MICROPHONE_GUIDANCE[condition]
    if report["code"] == "interrupted" and report.get("phase") == "startup":
        message = "پایان اجرای قبلی ثبت نشده است. دلیل وقفه مشخص نیست."
    fits = reports.eligible_size(report)
    online = fits and reports.online()
    unavailable = "" if online else (
        "در حال حاضر صندوق آنلاین در دسترس نیست. گزارش در آوانویس باقی می‌ماند و می‌توانید فایلش را ذخیره کنید."
        if fits else "حجم گزارش از ظرفیت ارسال آنلاین بیشتر است. می‌توانید فایل کامل را ذخیره کنید."
    )
    return jsonify(id=report_id, report=report, revision=revision,
                   message=message,
                   guidance=guidance, microphone=condition,
                   online=online, oversized=not fits, unavailable=unavailable,
                   destination=runtime.urlsplit(reports.endpoint).hostname if online else None)


@app.get("/api/reports/pending")
def pending_report():
    if not reports:
        abort(404)
    before = request.args.get("before", type=int)
    reports.import_faults()
    items, next_before, candidate, count = reports.journal.summary(before=before)
    alert = candidate if candidate and request.args.get("alert") == "1" and reports.online() else None
    return jsonify(items=items, next_before=next_before, alert=alert, count=count)


@app.get("/api/reports/<report_id>")
def review_report(report_id):
    report, revision = reports.prepare(report_id) if reports else ({}, None)
    if not report:
        abort(404)
    return describe_report(report_id, report, revision)


@app.post("/api/reports/manual")
def manual_report():
    if not reports:
        abort(404)
    # Reuse the preview's capabilities check before freezing the manual report.
    reports.online()
    context = {"threads": runtime.effective_threads(USER_ROOT)}
    setup = model_setup.status()
    if setup["state"] == "working":
        context["active_activity"] = dict(
            at=runtime.diagnostics.timestamp(), area="model_setup", event="started",
            phase=setup.get("diagnostic_phase", "transfer"), **model_setup.diagnostic_fields(setup),
        )
    report = reports.record("manual_report", "request", context)
    if not report:
        return jsonify(error="آماده‌سازی گزارش انجام نشد. فضای خالی دیسک را بررسی کنید و دوباره تلاش کنید."), 507
    return review_report(report["id"]), 201


@app.get("/api/reports/<report_id>/download")
def download_report(report_id):
    cursor = request.args.get("revision", type=int)
    if cursor is None or not 1 <= cursor <= 2**53 - 1:
        abort(400)
    report, _ = reports.prepare(report_id, cursor) if reports else ({}, None)
    if not report:
        abort(404)
    return send_file(BytesIO(json.dumps(report, ensure_ascii=False, indent=2).encode("utf-8")),
                     mimetype="application/json", as_attachment=True,
                     download_name=f'AvaNevis-report-{reports.desktop_platform or "desktop"}-{report["id"]}.json')


@app.post("/api/reports/client-fault")
def client_fault():
    if not reports:
        abort(404)
    request.max_content_length = 256
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict) or payload.get("type") not in ("script", "promise", "resource"):
        abort(400)
    if reports.record("webview_error", "desktop", {"area": "app", "client_fault": payload["type"]}) is None:
        return "", 507
    return "", 204


@app.post("/api/reports/feedback")
def send_feedback():
    if not reports:
        abort(404)
    request.max_content_length = 4096
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict) or payload.get("confirmed") is not True:
        abort(400)
    report_id = payload.get("id")
    message = payload.get("message")
    if not isinstance(report_id, str) or not re.fullmatch(r"[a-f0-9]{32}", report_id):
        abort(400)
    message = message.strip() if isinstance(message, str) else ""
    if not 1 <= len(message) <= runtime.FEEDBACK_MAX_LENGTH or re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff]", message):
        return jsonify(error="نظر یا پیشنهادتان را وارد کنید. حداکثر ۵۰۰ نویسه پذیرفته می‌شود."), 400
    if not reports.endpoint:
        return jsonify(error="صندوق آنلاین پشتیبانی در این نسخه تنظیم نشده است."), 503
    if not reports.send_feedback(report_id, message):
        return jsonify(error="ارسال انجام نشد. متن شما برای تلاش دوباره در همین پنجره باقی ماند."), 502
    return "", 204


@app.post("/api/reports/<report_id>")
def decide_report(report_id):
    if not reports or not re.fullmatch(r"[a-f0-9]{32}", report_id):
        abort(404)
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        abort(400)
    action = payload.get("action")
    revision = payload.get("revision")
    if type(revision) is not int or not 1 <= revision <= 2**53 - 1:
        abort(400)
    if action == "offered":
        reports.journal.mark_offered(report_id, revision)
        return "", 204
    if action not in ("send", "saved") or payload.get("confirmed") is not True:
        abort(400)
    report, _ = reports.prepare(report_id, revision)
    if not report:
        abort(404)
    if action == "send":
        if not reports.eligible_size(report):
            return jsonify(error="حجم گزارش از ظرفیت ارسال آنلاین بیشتر است. فایل کامل را ذخیره کنید."), 413
        if not reports.online():
            return jsonify(error="صندوق آنلاین در دسترس نیست. گزارش برای تلاش دوباره باقی ماند."), 503
        try:
            delivered = reports.deliver(report)
        except runtime.ReportRejected:
            return jsonify(error="صندوق پشتیبانی قالب گزارش کامل را نپذیرفت. گزارش روی دستگاه باقی ماند و می‌توانید فایلش را ذخیره کنید."), 502
        if not delivered:
            return jsonify(error="ارسال انجام نشد. گزارش روی همین دستگاه برای تلاش دوباره باقی ماند."), 502
    reports.journal.resolve(report_id, revision)
    return "", 204


@app.errorhandler(500)
def unexpected_request_error(_error):
    cause = getattr(_error, "original_exception", None)
    code = runtime.fault_code(cause, "request") if cause else "unexpected_error"
    if reports and not request.path.startswith("/api/reports/"):
        reports.record(code, "request", {"area": "app", **(runtime.fault_location(cause) if cause else {})})
    return jsonify(error=fault_message(code)), 500


@app.get("/setup")
def model_setup_page():
    if not PRODUCT_HOME:
        abort(404)
    return redirect("/#models")


def interface_font() -> Path | None:
    for filename in (FONT_PROFILE / "fonts" / "iransans.woff2", BASE_DIR / "static" / "fonts" / "iransans.woff2"):
        if filename.is_file():
            return filename
    return None


@app.get("/fonts/iransans.woff2")
def iransans_font():
    filename = interface_font()
    if filename is None:
        abort(404)
    return send_file(filename, mimetype="font/woff2")


@app.route("/api/setup", methods=["GET", "POST"])
def model_setup_status():
    if not PRODUCT_HOME:
        abort(404)
    if request.method == "GET":
        return jsonify(model_setup.status())
    key, source = request.args.get("key"), request.args.get("source")
    try:
        upload = None
        if source == "upload":
            if not request.content_length or request.content_length > 1_650_000_000:
                raise SetupError("حجم فایل ZIP مدل معتبر نیست.")
            upload = request.files.get("archive")
            if not upload or not upload.filename.lower().endswith(".zip"):
                raise SetupError("فایل ZIP مدل را انتخاب کنید.")
        with jobs_lock:
            if stopping or any(job_is_active(job) for job in jobs.values()):
                raise SetupError("برای نصب مدل ابتدا منتظر پایان صف پردازش بمانید.")
            model_setup.start(key, source, upload)
    except SetupError as exc:
        record_activity("model_setup", "rejected", "request", model=key, source=source, error="rejected")
        return jsonify(error=str(exc)), 400
    return jsonify(model_setup.status()), 202


@app.post("/api/setup/backup")
def backup_incomplete_model():
    if not PRODUCT_HOME:
        abort(404)
    request.max_content_length = 2048
    data = request.get_json(silent=True)
    if not isinstance(data, dict) or data.get("confirmed") is not True or not isinstance(data.get("key"), str):
        return jsonify(error="برای نگهداری نسخهٔ پشتیبان، بسته را انتخاب و تغییر نام پوشه را تأیید کنید."), 400
    with jobs_lock:
        if stopping or any(job_is_active(job) for job in jobs.values()):
            return jsonify(error="برای تغییر پوشهٔ مدل ابتدا منتظر پایان پردازش بمانید."), 409
        try:
            name = model_setup.backup_incomplete(data["key"])
        except SetupError as exc:
            return jsonify(error=str(exc)), 409
    return jsonify(backup=name)


@app.post("/api/setup/control")
def control_model_setup():
    if not PRODUCT_HOME:
        abort(404)
    action = request.args.get("action")
    with jobs_lock:
        if action == "resume" and (stopping or any(
            job_is_active(job) for job in jobs.values()
        )):
            return jsonify(error="پس از پایان پردازش فایل‌ها دانلود را ادامه دهید."), 409
        try:
            model_setup.control(action, request.args.get("key"))
            if action == "cancel":
                path = USER_ROOT / "goya-base.json"
                saved = runtime.read_json(path)
                if saved.get("pending") == request.args.get("key"):
                    runtime.write_json(path, {"base": goya_base(), "pending": None})
        except SetupError as exc:
            return jsonify(error=str(exc)), 409
        except OSError:
            return jsonify(error="وضعیت انتخاب مدل ذخیره نشد."), 503
    return jsonify(model_setup.status())


@app.put("/api/workspace")
def select_workspace():
    if not PRODUCT_HOME:
        abort(404)
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        abort(400)
    job_id = payload.get("job")
    batch = payload.get("batch")
    with jobs_lock:
        job = jobs.get(job_id) if isinstance(job_id, str) else None
        if stopping:
            abort(409)
        if job_id is None and "job" in payload and "batch" in payload:
            if batch is None:
                remember_view()
            elif isinstance(batch, str) and batch and any(item.get("batch_id") == batch for item in jobs.values()):
                remember_view(batch=batch)
            else:
                abort(409)
            return "", 204
        if not job or (batch is not None and batch != job.get("batch_id")):
            abort(409)
        view = {"job": job_id}
        if batch:
            view["batch"] = batch
        remember_view(**view)
    return "", 204


@app.post("/api/exit")
def exit_product():
    global stopping
    if not PRODUCT_HOME:
        abort(404)
    payload = request.get_json(silent=True)
    confirmed = isinstance(payload, dict) and payload.get("confirmed") is True
    with jobs_lock:
        if stopping:
            return jsonify(ok=True)
        active = [job for job in jobs.values() if job_is_active(job)]
        setup = model_setup.status()
        setting_up = setup["state"] == "working"
        downloading = bool(updater and updater.public()["state"] == "downloading")
        if uploads_active:
            return jsonify(error="انتقال فایل در جریان است. پس از پایان آن خارج شوید."), 409
        if any(job.get("live_input") for job in active):
            return jsonify(wait_for_save=True, error="ضبط هنوز به پایان نرسیده است. پس از ذخیرهٔ صدا دوباره تلاش کنید."), 409
        if not confirmed and (active or setting_up or downloading):
            message = (
                "تبدیل در جریان است و متن آماده‌شده در تاریخچه ذخیره می‌شود. از برنامه خارج می‌شوید؟"
                if active else "دریافت یا آماده‌سازی هنوز در جریان است. از برنامه خارج می‌شوید؟"
            )
            return jsonify(confirm_exit=True, error=message), 409
        if setting_up and setup["source"] in DOWNLOAD_SOURCES and not setup.get("stopping"):
            try:
                model_setup.control("pause", setup["key"])
            except SetupError:
                pass  # It may already have moved on to verification or installation.
        if downloading:
            try:
                updater.control("pause")
            except UpdateError:
                pass
        if setting_up or downloading:
            return jsonify(wait_for_save=True, error="در حال توقف دریافت یا تکمیل نصب. تا پایان ذخیره، برنامه باز می‌ماند."), 409
        for job in active:
            job["cancel_event"].set()
            if job["status"] == "completed":
                finish_diarization_cancel(job["id"])
            else:
                # Closing the desktop must not discard queued media or an unfinished file.
                job["preserve_input"] = True
                finish_cancelled_job(job["id"])
        remember_view()
        stopping = True
        if ISOLATE_INFERENCE:
            setup_worker_stop.set()
    threading.Timer(1, os._exit, args=(0,)).start()
    return jsonify(ok=True)


def history_metadata(job):
    fields = ("id", "batch_id", "original_name", "created_at", "history_saved_at", "model_label", "status",
              "requested_model", "transcription_seconds", "duration_seconds", "direct_application", "live_recording")
    return {**{field: job.get(field) for field in fields},
            **({"has_text": bool(result_text(job).strip())} if job.get("live_recording") else {}),
            "title": job.get("history_title") or job["original_name"]}


def pending_result_title():
    with jobs_lock:
        pending = min((job for job in jobs.values() if job.get("history_title_pending")
                       and job["status"] == "completed" and job.get("history_saved_at")),
                      key=lambda job: job["history_saved_at"], default=None)
        return history_metadata(pending) if pending else None


@app.get("/api/history")
def saved_results():
    if not PRODUCT_HOME:
        abort(404)
    direct = request.args.get("mode") == "direct"
    with jobs_lock:
        results = [
            history_metadata(job)
            for job in jobs.values() if job.get("history_saved_at") and bool(job.get("direct_application")) == direct
        ]
    return jsonify(sorted(results, key=lambda job: job["history_saved_at"], reverse=True))


@app.put("/api/history/<job_id>/title")
def save_result_title(job_id):
    if not PRODUCT_HOME:
        abort(404)
    request.max_content_length = 2048
    payload = request.get_json(silent=True)
    title = payload.get("title") if isinstance(payload, dict) else None
    if not isinstance(title, str) or re.search(r"[\x00-\x1f\x7f\ud800-\udfff]", title) or len(title.strip()) > 100:
        return jsonify(error="نام متن باید حداکثر ۱۰۰ نویسه و در یک خط باشد."), 400
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or job["status"] != "completed" or not job.get("history_saved_at"):
            abort(404)
        if job.get("history_title_pending"):
            saved = dict(job, history_title=title.strip() or None, history_title_pending=False)
            try:
                persist_job(saved)
            except OSError:
                return jsonify(error="نام متن ذخیره نشد. دوباره تلاش کنید."), 503
            job.update(saved)
        return jsonify(title=job.get("history_title") or job["original_name"], pending_title=pending_result_title())


@app.put("/api/history/<job_id>")
def save_result(job_id):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job:
            abort(404)
        if not job_has_result(job) or not result_text(job).strip():
            return jsonify(error="متنی برای ذخیره وجود ندارد."), 409
        if not job.get("history_saved_at"):
            saved = dict(job, history_saved_at=utc_now())
            try:
                persist_job(saved)
            except OSError:
                logger.exception("Could not save transcript to history for job %s", job_id)
                return jsonify(error="ذخیرهٔ متن انجام نشد. دوباره تلاش کنید."), 500
            jobs[job_id] = saved
    return "", 204


@app.delete("/api/jobs/<job_id>")
def delete_result(job_id):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or not job.get("history_saved_at"):
            abort(404)
        if job_is_active(job):
            return jsonify(error="ابتدا منتظر پایان پردازش بمانید یا آن را لغو کنید."), 409
        view = read_view()
        if not remove_result(job_id):
            return jsonify(error="حذف متن انجام نشد. دوباره تلاش کنید."), 500
        if view.get("job") == job_id:
            batch = view.get("batch")
            remember_view(**({"batch": batch} if batch and any(item.get("batch_id") == batch for item in jobs.values()) else {}))
    return "", 204


def remove_result(job_id: str) -> bool:
    try:
        job_media(jobs[job_id]).unlink(missing_ok=True)
        shutil.rmtree(job_file(job_id).parent)
    except OSError:
        if job_file(job_id).exists():
            return False
    del jobs[job_id]
    return True


def remove_from_batch(job: dict[str, Any]) -> bool:
    archived = job.copy()
    mark_history(archived)
    if not archived.get("history_saved_at"):
        return remove_result(job["id"])
    for field in ("batch_id", "batch_index", "upload_path"):
        archived.pop(field, None)
    try:
        persist_job(archived)
        try:
            job_media(job).unlink(missing_ok=True)
        except OSError:
            # Playback can still hold an open file handle on Windows.
            persist_job(job)
            raise
    except OSError:
        logger.exception("Could not archive transcript for job %s", job["id"])
        return False
    jobs[job["id"]] = archived
    return True


@app.get("/api/jobs")
def list_jobs():
    with jobs_lock:
        # public_job inspects the recording on disk. Probe only the visible page.
        latest = sorted(jobs.values(), key=lambda job: job.get("created_at") or "", reverse=True)[:20]
        saved = [public_job(job) for job in latest]
    return jsonify(saved)


def queued_job(original_name: str, upload_path: Path, requested_language: str,
               requested_model: str, file_size: int) -> dict[str, Any]:
    return {
        "id": upload_path.parent.name,
        "original_name": original_name,
        "file_size": file_size,
        "requested_language": requested_language,
        "requested_model": requested_model,
        **({"goya_package": goya_package_for(requested_language)} if requested_model == TINYASR_MODEL_KEY else {}),
        "model_label": ("جیوا v5" if requested_model == GIVIA_MODEL_KEY and givia_v5_ready()
                        else MODEL_SPECS[requested_model]["label"]),
        "status": "queued",
        "stage": "در صف پردازش",
        "progress": 3,
        "eta_seconds": None,
        "processed_seconds": 0,
        "duration_seconds": None,
        "detected_language": None,
        "language_probability": None,
        "transcription_seconds": None,
        "preview": "",
        "transcript": "",
        "history_saved_at": None,
        "segments": [],
        "error": None,
        "created_at": utc_now(),
        "updated_at": utc_now(),
        "started_at": None,
        "finished_at": None,
        "upload_path": str(upload_path),
        "cancel_event": threading.Event(),
    }


@app.post("/api/live")
def start_live_capture():
    if not PRODUCT_HOME:
        abort(404)
    options = request.get_json(silent=True)
    if options is not None and not isinstance(options, dict):
        return jsonify(error="درخواست انتخاب مدل معتبر نیست."), 400
    requested = (options or {}).get("model")
    language = (options or {}).get("language", "fa")
    destination = (options or {}).get("direct_application")
    live_models = live_model_keys()
    if requested is not None and requested not in live_models:
        return jsonify(error="این مدل از تبدیل در لحظه پشتیبانی نمی‌کند."), 400
    if language not in GOYA_LANGUAGES or (language != "fa" and requested != TINYASR_MODEL_KEY):
        return jsonify(error="زبان انتخاب‌شده برای این مدل در ضبط زنده در دسترس نیست."), 400
    if destination is not None:
        if (not WINDOWS_PRODUCT or requested not in {SHENAVA_MODEL_KEY, TINYASR_MODEL_KEY}
                or not isinstance(destination, str) or not 1 <= len(destination.strip()) <= 100
                or any(not character.isprintable() for character in destination)):
            return jsonify(error="برنامهٔ مقصد تایپ مستقیم معتبر نیست."), 400
        destination = destination.strip()
    with jobs_lock:
        candidates = (requested,) if requested else live_models
        model = next((key for key in candidates if (model_is_available(key, language)
                      if key == TINYASR_MODEL_KEY else model_is_available(key))), None)
        if model is None:
            record_activity("live", "rejected", "load", model=requested, error="model_error")
            return jsonify(error="برای ضبط زنده ابتدا مدل یا بستهٔ زبان موردنظر را از تنظیمات نصب کنید."), 409
        if stopping or uploads_active or model_setup.status()["state"] == "working" or any(
            job_is_active(job) for job in jobs.values()
        ):
            record_activity("live", "rejected", "capture", model=model, error="busy")
            return jsonify(error="پس از پایان پردازش جاری می‌توانید ضبط را شروع کنید."), 409
        if runtime.resources(USER_ROOT).get("disk_free_mib", 256) < 64:
            record_activity("live", "rejected", "capture", model=model, error="disk_full")
            return jsonify(error=fault_message("disk_full")), 507
        job_id = uuid.uuid4().hex
        media = JOBS_DIR / job_id / "input.wav"
        name = datetime.now().strftime("ضبط زنده %Y-%m-%d %H-%M-%S.wav")
        job = queued_job(name, media, language, model, 0)
        job["live_recording"] = True
        if destination:
            job["direct_application"] = destination
            job["history_title"] = destination
        buffered_start = bool(destination) or LINUX_PRODUCT or MACOS_PRODUCT
        job["live_input"] = runtime.LiveAudio(buffer_before_load=buffered_start)
        try:
            media.parent.mkdir()
            persist_job(job)
        except OSError as error:
            full = runtime.fault_code(error, "capture") == "disk_full"
            record_activity("live", "rejected", "capture", model=model,
                            error="disk_full" if full else "capture_error")
            return jsonify(error=fault_message("disk_full") if full else
                           "ذخیرهٔ ضبط ممکن نیست. دسترسی نوشتن در پوشهٔ برنامه را بررسی کنید."), 507 if full else 500
        jobs[job_id] = job
        record_activity("live", "started", "capture", model=model)
        executor.submit(run_jobs, [job_id])
    packet_seconds = (0.32 if model == TINYASR_MODEL_KEY or
                      (model == SHENAVA_MODEL_KEY and shenava_rizeh_ready()) else
                      0.56 if model == runtime.NEMOTRON_MODEL_KEY else 4)
    return jsonify(id=job_id, model=model, packet_seconds=packet_seconds, buffered_start=buffered_start), 201


@app.post("/api/live/diagnostics")
def live_diagnostics():
    if not reports:
        abort(404)
    request.max_content_length = 1024
    data = request.get_json(silent=True)
    if not isinstance(data, dict) or data.get("phase") not in ("permission", "capture", "stream", "finish"):
        abort(400)
    if data.get("event") not in ("ready", "failed", "paused", "resumed", "interrupted"):
        abort(400)
    if data.get("error") is not None and not isinstance(data["error"], str):
        abort(400)
    record_activity("microphone", data["event"], data["phase"],
                    error=data.get("error"), http_status=data.get("http_status"))
    return "", 204


@app.get("/api/live/<job_id>")
def live_capture_status(job_id):
    with jobs_lock:
        job = jobs.get(job_id)
        if not PRODUCT_HOME or not job or not (live := job.get("live_input")):
            abort(404)
        live.last_seen = time.monotonic()
        active = job["status"] in ACTIVE_JOB_STATUSES
        parts = job.get("pending_segments", job["segments"]) if active else job["segments"]
        offset = max(0, request.args.get("from", 0, type=int))
        return jsonify(status=job["status"], text=[part["text"] for part in parts[offset:]],
                       saved=bool(job.get("history_saved_at")),
                       pending_title=history_metadata(job) if job.get("history_title_pending") else None,
                       preview=live.preview["text"] if active and live.preview else "",
                       device=job.get("inference_device"),
                       recorded_seconds=live.received / 32000, error=job["error"])


@app.put("/api/live/<job_id>/chunks/<int:index>")
def receive_live_chunk(job_id, index):
    if not PRODUCT_HOME:
        abort(404)
    request.max_content_length = runtime.LIVE_CHUNK_BYTES
    if request.mimetype != "application/octet-stream" or not request.content_length or request.content_length % 2:
        abort(400)
    packet = request.get_data(cache=False)
    if len(packet) != request.content_length:
        abort(400)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or not (live := job.get("live_input")):
            abort(404)
        if index < live.next_index:
            return "", 204
        if (job["requested_model"] == TINYASR_MODEL_KEY and not live.buffer_before_load
                and job["status"] in {"queued", "loading_model"}):
            return jsonify(error="مدل گویا هنوز آمادهٔ ضبط نیست."), 409
        if job["status"] not in ACTIVE_JOB_STATUSES or live.finished.is_set() or index != live.next_index:
            return jsonify(error="این ضبط دیگر صدا دریافت نمی‌کند."), 409
        if not live.received or live.received % runtime.MIB + len(packet) >= runtime.MIB:
            try:
                free = shutil.disk_usage(JOBS_DIR).free
            except OSError:
                free = None
            if free is not None and free < 16 * runtime.MIB + len(packet):
                live.finished.set()
                record_activity("live", "interrupted", "stream", model=job["requested_model"],
                                error="disk_full", recorded_ms=live.received // 32)
                return jsonify(error="فضای ذخیره‌سازی کم است. ضبط متوقف شد تا بخش دریافت‌شده ذخیره شود."), 507
        if live.received + len(packet) > runtime.LIVE_MAX_BYTES:
            live.finished.set()
            record_activity("live", "interrupted", "stream", model=job["requested_model"],
                            error="limit", recorded_ms=live.received // 32)
            return jsonify(error="ضبط به سقف دو ساعت رسید. متن دریافت‌شده ذخیره می‌شود."), 413
        try:
            live.packets.put_nowait(packet)
        except queue.Full:
            return "", 429
        live.next_index += 1
        live.received += len(packet)
        live.last_seen = time.monotonic()
    return "", 204


@app.post("/api/live/<job_id>/<action>")
def end_live_capture(job_id, action):
    with jobs_lock:
        job = jobs.get(job_id)
        if not PRODUCT_HOME or not job or not (live := job.get("live_input")) or action not in {"finish", "cancel"}:
            abort(404)
        if job["status"] in ACTIVE_JOB_STATUSES:
            if action == "cancel":
                live.discard = True
                job["cancel_event"].set()
            live.finished.set()
    return "", 204


def queue_uploads(uploads: list[FileStorage], batch_id: str | None = None) -> list[dict[str, Any]]:
    if not uploads or any(not upload.filename for upload in uploads):
        raise ValueError("ابتدا فایل صوتی یا ویدیویی انتخاب کنید.")
    extensions = [safe_extension(upload.filename) for upload in uploads]

    requested_language = request.form.get("language", "auto")
    speaker_option = request.form.get("diarization", "0")
    speaker_limit = request.form.get("speaker_limit", "0")
    if speaker_limit not in "012345678" or len(speaker_limit) != 1:
        raise ValueError("تعداد گویندگان معتبر نیست.")
    if requested_language not in LANGUAGES:
        requested_language = "auto"
    requested_model = request.form.get("model", selected_default_model())
    if requested_model not in MODEL_SPECS:
        raise ValueError("مدل انتخاب‌شده معتبر نیست.")
    if speaker_option not in {"0", "1"}:
        raise ValueError("گزینهٔ تفکیک گویندگان معتبر نیست.")
    if speaker_option == "1":
        if not supports_diarization(requested_model, requested_language):
            raise ValueError("تفکیک گویندگان برای فایل فارسی با مدل گویا در دسترس است.")
        if speaker_limit != "1" and not diarization_ready():
            raise ValueError("ابتدا بستهٔ تفکیک گویندگان را از تنظیمات نصب کنید.")
    if requested_model == TINYASR_MODEL_KEY:
        requested_language = requested_language if requested_language in GOYA_LANGUAGES else "fa"
        if not model_is_available(requested_model, requested_language):
            raise ValueError("ابتدا بستهٔ زبان انتخابی گویا را دریافت کنید.")
    elif not model_is_available(requested_model):
        raise ValueError("فایل‌های مدل انتخاب‌شده کامل یا در دسترس نیستند.")

    directories: list[Path] = []
    pending: dict[str, dict[str, Any]] = {}
    try:
        for index, (upload, extension) in enumerate(zip(uploads, extensions, strict=True)):
            directory = JOBS_DIR / uuid.uuid4().hex
            directory.mkdir()
            directories.append(directory)
            upload_path = directory / f"input{extension}"
            upload.save(upload_path)
            job = queued_job(upload.filename, upload_path, requested_language, requested_model, upload_path.stat().st_size)
            if speaker_option == "1":
                job["diarization_requested"] = True
                job["speaker_limit"] = int(speaker_limit)
            if job["file_size"] == 0:
                raise ValueError(f"فایل «{upload.filename}» خالی است.")
            if batch_id is not None:
                job.update(batch_id=batch_id, batch_index=index)
            persist_job(job)
            pending[job["id"]] = job

        with jobs_lock:
            if PRODUCT_HOME and (stopping or model_setup.status()["state"] == "working"):
                raise ValueError("پردازشگر در حال خروج یا آماده‌سازی مدل است. پس از آماده شدن برنامه دوباره تلاش کنید.")
            jobs.update(pending)
            try:
                executor.submit(run_jobs, list(pending))
            except Exception:
                for job_id in pending:
                    jobs.pop(job_id)
                raise
    except Exception:
        for directory in directories:
            try:
                shutil.rmtree(directory)
            except OSError:
                logger.exception("Could not clean up rejected upload in %s", directory)
        raise
    return list(pending.values())


def batch_response(batch_id: str, members: list[dict[str, Any]]) -> dict[str, Any]:
    fields = (
        "id", "original_name", "status", "stage", "progress", "duration_seconds",
        "processed_seconds", "eta_seconds", "preview", "error", "requested_model",
    )
    return {"id": batch_id, "pending_title": pending_result_title() if PRODUCT_HOME else None, "jobs": [
        {**{field: job[field] for field in fields},
         "history_saved_at": job.get("history_saved_at"),
         "history_title": job.get("history_title"),
         "diarization": job.get("diarization"),
         "diarization_requested": job.get("diarization_requested", False),
         "has_partial_text": job["status"] in {"cancelled", "interrupted"} and job_has_result(job),
         "can_retry": can_retry_job(job)}
        for job in members
    ]}


@app.post("/api/jobs")
def create_job():
    if rejected := disk_space_response():
        return rejected
    try:
        [job] = queue_uploads(request.files.getlist("file")[:1])
    except ValueError as exc:
        return jsonify(error=str(exc)), 400
    with jobs_lock:
        if PRODUCT_HOME:
            remember_accepted_job(job=job["id"])
        return jsonify(public_job(job)), 202


@app.post("/api/batches")
def create_batch():
    if rejected := disk_space_response():
        return rejected
    batch_id = uuid.uuid4().hex
    try:
        members = queue_uploads(request.files.getlist("files"), batch_id)
    except ValueError as exc:
        return jsonify(error=str(exc)), 400
    with jobs_lock:
        if PRODUCT_HOME:
            remember_accepted_job(batch=batch_id)
        return jsonify(batch_response(batch_id, members)), 202


def disk_space_response():
    if ISOLATE_INFERENCE and request.content_length:
        system = runtime.resources(USER_ROOT)
        free = system.get("disk_free_mib")
        if free is not None and free * runtime.MIB < request.content_length + 64 * runtime.MIB:
            reports.record("disk_full", "request")
            return jsonify(error=fault_message("disk_full")), 507
    return None


@app.get("/api/batches")
def batch_archive():
    """Reopen queues independently of the current editor. Never return media paths or text."""
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        grouped = {}
        for job in jobs.values():
            if batch := job.get("batch_id"):
                grouped.setdefault(batch, []).append(job)
        rows = []
        for batch, members in grouped.items():
            first = min(members, key=lambda job: job.get("batch_index", 0))
            rows.append(dict(id=batch, title=first.get("history_title") or first["original_name"],
                             created_at=first.get("created_at") or "", count=len(members),
                             active=sum(job_is_active(job) for job in members),
                             done=sum(job["status"] == "completed" for job in members)))
    return jsonify(sorted(rows, key=lambda item: item["created_at"], reverse=True))


@app.get("/api/batches/<batch_id>")
def get_batch(batch_id: str):
    with jobs_lock:
        members = [job for job in jobs.values() if job.get("batch_id") == batch_id]
        if not members:
            abort(404)
        members.sort(key=lambda job: job["batch_index"])
        return jsonify(batch_response(batch_id, members))


@app.post("/api/jobs/<job_id>/retry")
def retry_job(job_id):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job:
            abort(404)
        if not can_retry_job(job):
            return jsonify(error="فایل اولیه برای تلاش دوباره در دسترس نیست."), 409
        model = job.get("requested_model")
        language = job.get("requested_language")
        if model == TINYASR_MODEL_KEY and language == "fa":
            available = goya_base_ready(goya_package_for(language, job.get("goya_package", TINYASR_MODEL_KEY)))
        else:
            available = model in MODEL_SPECS and model_is_available(model, language)
        if not available:
            return jsonify(error="ابتدا مدل این فایل را آماده کنید."), 409
        if stopping or model_setup.status()["state"] == "working" or any(
                item.get("live_input") and job_is_active(item) for item in jobs.values()):
            return jsonify(error="پس از آماده شدن برنامه دوباره تلاش کنید."), 409
        # A previous live stream owns an output WAV. A retry must *read* that
        # WAV as a file, even if the user retries without restarting the app.
        retry = {key: value for key, value in job.items() if key not in JOB_RUNTIME_FIELDS}
        batch = job.get("batch_id") or uuid.uuid4().hex
        retry.update(status="queued", stage="در صف پردازش", progress=3, error=None, preserve_input=True,
                     processed_seconds=0, duration_seconds=None, eta_seconds=None, transcript="", segments=[],
                     preview="", history_saved_at=None, started_at=None, finished_at=None, transcription_seconds=None,
                     inference_device=None, inference_backend=None, cancel_event=threading.Event(),
                     history_title=job.get("direct_application"), history_title_pending=False,
                     edited_text=None, edit_revision=job.get("edit_revision", 0) + 1, updated_at=utc_now(),
                     batch_id=batch, batch_index=job.get("batch_index", 0))
        archive = None
        created = None
        try:
            retry["file_size"] = job_media(job).stat().st_size
            if job_has_result(job):
                history_id = uuid.uuid4().hex
                archive = {key: value for key, value in job.items()
                           if key not in JOB_RUNTIME_FIELDS | {"batch_id", "batch_index", "upload_path"}}
                archive.update(id=history_id, status="cancelled", cancel_event=threading.Event())
                folder = job_file(history_id).parent
                folder.mkdir()
                created = folder
                persist_job(archive)
            persist_job(retry)
        except OSError:
            if created is not None:
                shutil.rmtree(created, ignore_errors=True)
            return jsonify(error="شروع دوباره انجام نشد. فضای آزاد و دسترسی ذخیره را بررسی کنید."), 503
        if archive:
            jobs[history_id] = archive
        jobs[job_id] = retry
        remove_upload(checkpoint_file(job_id))
        executor.submit(run_jobs, [job_id])
        remember_accepted_job(batch=batch, job=job_id)
        return jsonify(public_job(retry)), 202


@app.delete("/api/batches/<batch_id>")
def delete_batch(batch_id: str):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        members = [job for job in jobs.values() if job.get("batch_id") == batch_id]
        if not members:
            abort(404)
        if any(job_is_active(job) for job in members):
            return jsonify(error="ابتدا منتظر پایان صف بمانید یا پردازش را لغو کنید."), 409
        view = read_view()
        failed = [job["id"] for job in members if not remove_from_batch(job)]
        if view.get("batch") == batch_id or any(job["id"] == view.get("job") for job in members):
            remember_view()
        if failed:
            return jsonify(error="بعضی فایل‌ها حذف نشدند. پخش فایل را ببندید و دوباره تلاش کنید."), 500
    return "", 204


@app.get("/api/jobs/<job_id>/media")
def play_input(job_id: str):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or not job_has_result(job):
            abort(404)
        media = job_media(job)
        if not media.is_file():
            abort(404)
        name = Path(job["original_name"]).name
        if job.get("live_recording") and not job.get("direct_application") and job.get("history_title"):
            name = transcript_filename(job, media.suffix.lstrip("."))
        return send_file(media, download_name=name,
                         as_attachment=request.args.get("download") == "1", conditional=True)


@app.get("/api/jobs/<job_id>")
def get_job(job_id: str):
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        return jsonify(public_job(job))


@app.put("/api/jobs/<job_id>/transcript")
def edit_transcript(job_id: str):
    request.max_content_length = 16 * 1024 * 1024
    payload = request.get_json(silent=True)
    text = payload.get("text") if isinstance(payload, dict) else None
    revision = payload.get("revision") if isinstance(payload, dict) else None
    if not isinstance(text, str) or type(revision) is not int:
        return jsonify(error="متن اصلاح‌شده معتبر نیست."), 400
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    if INVALID_DOCUMENT_CHARACTERS.search(text):
        return jsonify(error="متن حاوی نویسه‌ای است که در فایل قابل ذخیره نیست."), 400

    with jobs_lock:
        job = jobs.get(job_id)
        if not job:
            abort(404)
        current_revision = job.get("edit_revision", 0)
        if not job_has_result(job):
            return jsonify(error="نتیجهٔ این تبدیل دیگر قابل ویرایش نیست."), 409
        if text == result_text(job):
            return jsonify(revision=current_revision, history_saved_at=job.get("history_saved_at"))
        if revision != current_revision:
            return jsonify(error="این متن در پنجرهٔ دیگری تغییر کرده است. پیش از بارگذاری دوباره، ویرایش خود را کپی کنید."), 409
        saved = dict(job, edited_text=text, edit_revision=current_revision + 1)
        mark_history(saved)
        if (saved.get("history_saved_at") and not job.get("history_saved_at")
                and job["status"] == "completed" and not job.get("direct_application")):
            saved["history_title_pending"] = True
        try:
            persist_job(saved)
        except OSError:
            logger.exception("Could not save edited transcript for job %s", job_id)
            return jsonify(error="ویرایش متن ذخیره نشد. دوباره تلاش کنید."), 503
        job.update(saved)
        return jsonify(revision=saved["edit_revision"], history_saved_at=saved.get("history_saved_at"))


def conversation_response(job):
    saved = job["conversation"]
    conversation = {k: v for k, v in saved.items() if k not in {"undo_steps", "redo_steps"}}
    conversation["can_undo"] = bool(saved.get("undo_steps", saved["merges"]))
    conversation["can_redo"] = bool(saved.get("redo_steps"))
    conversation["can_split"] = bool(job.get("words"))
    return jsonify(conversation=conversation, revision=job.get("edit_revision", 0), transcript=result_text(job),
                   plain_detached=isinstance(job.get("edited_text"), str)
                   and job["edited_text"] != diarization.conversation_plain(conversation))


@app.route("/api/jobs/<job_id>/diarization", methods=["GET", "POST", "PUT"])
def job_diarization(job_id):
    if not DIARIZATION_PRODUCT:
        abort(404)
    if request.method == "POST":
        return request_diarization(job_id)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job or "conversation" not in job:
            abort(404)
        if request.method == "GET":
            if "row_words" in request.args:
                row = next((r for r in job["conversation"]["rows"] if r["id"] == request.args["row_words"]), None)
                if not row or not job.get("words"):
                    abort(404)
                begin = row["word_start"]
                return jsonify(revision=job.get("edit_revision", 0),
                               words=[dict(text=w["text"], join=bool(w.get("join")))
                                      for w in job["words"][begin:begin + row["word_count"]]])
            return conversation_response(job)
        request.max_content_length = 16 * 1024 * 1024
        data = request.get_json(silent=True)
        if not isinstance(data, dict) or type(data.get("revision")) is not int:
            return jsonify(error="ویرایش گفت‌وگو معتبر نیست."), 400
        revision = job.get("edit_revision", 0)
        if data["revision"] != revision:
            return jsonify(error="این گفت‌وگو در پنجرهٔ دیگری تغییر کرده است. پیش از بارگذاری دوباره، ویرایش خود را کپی کنید."), 409
        try:
            before = job["conversation"]
            after = diarization.apply_edits(before, data.get("operation"), INVALID_DOCUMENT_CHARACTERS, job.get("words"))
        except ValueError as error:
            return jsonify(error=str(error)), 400
        if after == before:
            return conversation_response(job)
        saved = dict(job, conversation=after, edit_revision=revision + 1)
        previous_plain = diarization.conversation_plain(before)
        revised_plain = diarization.conversation_plain(after)
        if previous_plain != revised_plain:
            saved["conversation_plain"] = revised_plain
            if saved.get("edited_text") == previous_plain:
                saved["edited_text"] = revised_plain
        try:
            persist_job(saved)
        except OSError:
            logger.exception("Could not save edited conversation for job %s", job_id)
            return jsonify(error="ویرایش گفت‌وگو ذخیره نشد. دوباره تلاش کنید."), 503
        job.update(saved)
        return conversation_response(job)


def request_diarization(job_id):
    options = request.get_json(silent=True)
    limit = options.get("speaker_limit", 0) if isinstance(options, dict) else 0
    if type(limit) is not int or not 0 <= limit <= 8:
        return jsonify(error="تعداد گویندگان معتبر نیست."), 400
    with jobs_lock:
        job = jobs.get(job_id)
        if not job:
            abort(404)
        if (job.get("diarization") or {}).get("status") in diarization.ACTIVE or "conversation" in job:
            return jsonify(public_job(job)), 202
        if not diarization_eligible(job) or not job_media(job).is_file():
            return jsonify(error="فایل اولیهٔ فارسیِ تبدیل‌شده با گویا برای تفکیک در دسترس نیست."), 409
        if limit != 1 and not diarization_ready():
            return jsonify(error="ابتدا بستهٔ تفکیک گویندگان را از تنظیمات نصب کنید."), 409
        if stopping or model_setup.status()["state"] == "working":
            return jsonify(error="پس از آماده شدن برنامه دوباره تلاش کنید."), 409
        if "words" not in job:
            if related := jobs.get(job.get("diarization_copy")):
                return jsonify(public_job(related)), 202
            if not isinstance(options, dict) or options.get("retranscribe") is not True:
                return jsonify(error="این نتیجه زمان کلمات ندارد. اجرای دوبارهٔ گویا را تأیید کنید."), 409
            if job.get("live_recording") and not model_is_available(TINYASR_MODEL_KEY, "fa"):
                return jsonify(error="برای تفکیک ضبط زنده، ابتدا بسته فارسی گویا را از تنظیمات مدل‌ها نصب کنید."), 409
            return queue_diarization_copy(job, limit)
        job["cancel_event"] = threading.Event()
        queued = update_job(job_id, speaker_limit=limit, diarization=diarization_state("queued", "در صف تفکیک گویندگان"))
        executor.submit(run_diarization, job_id)
        return jsonify(queued), 202


def queue_diarization_copy(job, limit=0):
    original = job_media(job)
    media = JOBS_DIR / uuid.uuid4().hex / original.name
    try:
        media.parent.mkdir()
        try:
            os.link(original, media)
        except OSError:
            shutil.copyfile(original, media)
        copied = queued_job(job["original_name"], media, "fa", TINYASR_MODEL_KEY, original.stat().st_size)
        copied.update(diarization_requested=True, speaker_limit=limit, batch_id=uuid.uuid4().hex, batch_index=0)
        persist_job(copied)
        update_job(job["id"], diarization_copy=copied["id"])
    except OSError:
        shutil.rmtree(media.parent, ignore_errors=True)
        return jsonify(error="ساخت نسخهٔ جداگانه برای اجرای دوباره انجام نشد."), 503
    jobs[copied["id"]] = copied
    executor.submit(run_jobs, [copied["id"]])
    return jsonify(public_job(copied)), 202


@app.post("/api/jobs/<job_id>/cancel")
def cancel_job(job_id: str):
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        if not job_is_active(job):
            return jsonify(public_job(job))
        job["cancel_event"].set()
        if job["status"] == "completed":
            job["diarization"] = {**job["diarization"], "stage": "در حال لغو تفکیک گویندگان…"}
        else:
            job["stage"] = "در حال لغو..."
        persist_job(job)
        return jsonify(public_job(job))


@app.get("/api/jobs/<job_id>/download/<format_name>")
def download_job(job_id: str, format_name: str):
    view = request.args.get("view", "plain")
    if view not in {"plain", "conversation"}:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        if not job_has_result(job):
            return jsonify(error="پردازش این فایل هنوز کامل نشده است."), 409
        if view == "conversation" and "conversation" not in job:
            return jsonify(error="گفت‌وگو هنوز آماده نیست."), 409
        snapshot = dict(job)

    try:
        if format_name == "md":
            content, mimetype = markdown_for(snapshot, view).encode("utf-8"), "text/markdown"
        elif format_name == "pdf":
            content, mimetype = pdf_for(snapshot, view), "application/pdf"
        elif format_name == "docx":
            content, mimetype = docx_for(snapshot, view), DOCX_MIME
        else:
            abort(404)
    except Exception as error:
        if format_name in {"md", "pdf", "docx"}:
            code = runtime.fault_code(error, "request")
            record_activity("export", "failed", "request", format=format_name, error=code)
            logger.exception("Transcript export failed")
            return jsonify(error=fault_message(code)), 500
        raise
    return send_file(BytesIO(content), mimetype=mimetype, as_attachment=True,
                     download_name=transcript_filename(snapshot, format_name, view=view))


def shutdown_executor() -> None:
    executor.shutdown(wait=False, cancel_futures=True)


def bind_product_socket(preferred_port: int) -> socket.socket:
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        try:
            listener.bind(("127.0.0.1", preferred_port))
        except OSError:
            logger.info("Preferred localhost port %s unavailable; using a free port", preferred_port)
            listener.bind(("127.0.0.1", 0))
        return listener
    except OSError:
        listener.close()
        raise


load_saved_jobs()
atexit.register(shutdown_executor)


if __name__ == "__main__":
    from waitress import create_server

    options = dict(threads=4, max_request_body_size=MAX_UPLOAD_BYTES)
    if reports:
        def remember_thread_error(args):
            if not isinstance(args.exc_value, SystemExit):
                reports.record(runtime.fault_code(args.exc_value, "request"), "request",
                               {"area": "app", **runtime.fault_location(args.exc_value)})
            threading.__excepthook__(args)

        threading.excepthook = remember_thread_error
    if PRODUCT_HOME:
        if os.name == "nt":
            import ctypes

            create_mutex = ctypes.windll.kernel32.CreateMutexW
            create_mutex.restype = ctypes.c_void_p
            mutex_name = "Local\\WhisperLocalPilotRunning" if os.environ.get("AVANEVIS_PILOT") else "Local\\WhisperLocalProductRunning"
            product_mutex = create_mutex(None, False, mutex_name)
        restart_port = os.environ.get("AVANEVIS_RESTART_PORT", "7861")
        preferred = int(restart_port) if restart_port.isdecimal() and 0 < int(restart_port) < 65536 else 7861
        server = create_server(app, sockets=[bind_product_socket(preferred)], **options)
        local_address = f"http://127.0.0.1:{server.effective_port}"
        endpoint = USER_ROOT / "endpoint"
        temporary = endpoint.with_suffix(".tmp")
        temporary.write_text(f"{local_address}\n{LAUNCH_TOKEN}\n", encoding="ascii")
        temporary.replace(endpoint)
    else:
        server = create_server(app, host="127.0.0.1", port=7860, **options)
        local_address = "http://127.0.0.1:7860"

    logger.info("AvaNevis listening on %s", local_address)
    server.run()
