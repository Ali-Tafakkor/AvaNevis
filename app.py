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
import threading
import time
import uuid
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from io import BytesIO
from pathlib import Path
from typing import Any, NamedTuple
from urllib.parse import urlencode

from flask import Flask, abort, g, jsonify, redirect, render_template, request, send_file
from werkzeug.datastructures import FileStorage
from werkzeug.exceptions import RequestEntityTooLarge

from model_setup import CATALOG, DOWNLOAD_SOURCES, GITHUB_RELEASE, ModelSetup, SetupError
import runtime_support as runtime
from windows_update import UpdateError, WindowsUpdate


BASE_DIR = Path(__file__).resolve().parent
PRODUCT_HOME = os.environ.get("WHISPER_PRODUCT_HOME")
ISOLATE_INFERENCE = bool(PRODUCT_HOME)
USER_ROOT = Path(PRODUCT_HOME) if PRODUCT_HOME else BASE_DIR
MODELS_DIR = BASE_DIR / "models"
DATA_DIR = USER_ROOT / "data"
JOBS_DIR = DATA_DIR / "jobs"
VIEW_FILE = DATA_DIR / "workspace.json"
LOG_DIR = USER_ROOT / "logs"
APP_VERSION = os.environ.get("WHISPER_PRODUCT_VERSION", "1.7.1")
FONT_PROFILE = USER_ROOT if PRODUCT_HOME else Path(os.environ.get("LOCALAPPDATA", BASE_DIR)) / "WhisperLocal"
LAUNCH_TOKEN = os.environ.get("WHISPER_LAUNCH_TOKEN", "")
local_address = ""
NAVA_MODEL_KEY = "nava-ct2"
SHENAVA_MODEL_KEY = runtime.SHENAVA_MODEL_KEY
LEGACY_MODEL_KEY = "large-v3"
LEGACY_MODEL_LABEL = "Faster-Whisper large-v3"
MODEL_SPECS: dict[str, dict[str, Any]] = {
    "givia-persian-turbo": {
        "label": "Givia Persian Turbo (large-v3-turbo)",
        "short_label": "جیوا توربو",
        "description": "دقت خوب اما سبک‌تر از نوا",
        "path": MODELS_DIR / "faster-whisper-large-v3-turbo-persian",
        "forced_language": "fa",
    },
    NAVA_MODEL_KEY: {
        "label": "نوا (Nava CT2)",
        "short_label": "نوا",
        "description": "بیشترین دقت",
        "path": MODELS_DIR / "nava-ct2",
        "forced_language": "fa",
    },
}
if ISOLATE_INFERENCE:
    MODEL_SPECS[SHENAVA_MODEL_KEY] = {
        "label": "شیوا",
        "short_label": "شیوا",
        "description": "بیشترین سرعت",
        "path": MODELS_DIR / SHENAVA_MODEL_KEY,
        "forced_language": "fa",
    }
DEFAULT_MODEL_KEY = NAVA_MODEL_KEY if PRODUCT_HOME else "givia-persian-turbo"

for directory in (JOBS_DIR, LOG_DIR):
    directory.mkdir(parents=True, exist_ok=True)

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
LANGUAGES = {"auto": None, "fa": "fa", "en": "en"}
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
updater = WindowsUpdate(USER_ROOT, BASE_DIR, APP_VERSION, os.environ.get("AVANEVIS_PILOT") == "1") if ISOLATE_INFERENCE else None
benchmark_state: dict[str, Any] = {"state": "idle"}
gpu_probe: dict[str, Any] = {"state": "idle"}
benchmark_stop = threading.Event()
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
        try:
            verified = False
            for event in runtime.worker_events(
                {"action": "verify", "model": model, "model_path": str(path), "device": "cpu",
                 "threads": runtime.effective_threads(USER_ROOT)}, benchmark_stop, timeout=180,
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


model_setup = ModelSetup(
    {key: item["path"] for key, item in MODEL_SPECS.items()},
    verify_model_load,
    legacy_root=USER_ROOT / "models" if PRODUCT_HOME else None,
)


def selected_default_model() -> str:
    if PRODUCT_HOME and not model_is_available(DEFAULT_MODEL_KEY):
        return next((key for key in MODEL_SPECS if model_is_available(key)), DEFAULT_MODEL_KEY)
    return DEFAULT_MODEL_KEY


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
    cookie = request.cookies.get("whisper_local_session", "").encode("utf-8")
    if not hmac.compare_digest(cookie, LAUNCH_TOKEN.encode("utf-8")):
        return "آوانویس را از آیکون AvaNevis باز کنید.", 403


@app.after_request
def local_response_headers(response):
    if PRODUCT_HOME:
        response.headers["Cache-Control"] = "no-store"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["X-Frame-Options"] = "DENY"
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
    response.set_cookie("whisper_local_session", LAUNCH_TOKEN, httponly=True, samesite="Lax")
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
    temporary = path.with_suffix(".tmp")
    temporary.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    temporary.replace(path)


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


def job_file(job_id: str) -> Path:
    return JOBS_DIR / job_id / "job.json"


def persist_job(job: dict[str, Any]) -> None:
    serializable = {key: value for key, value in job.items() if key not in JOB_RUNTIME_FIELDS}
    atomic_json_write(job_file(job["id"]), serializable)


def job_has_result(job: dict[str, Any]) -> bool:
    return job["status"] == "completed" or (
        job["status"] in {"cancelled", "interrupted"} and bool(job.get("transcript"))
    )


def public_job(job: dict[str, Any]) -> dict[str, Any]:
    hidden = JOB_RUNTIME_FIELDS | {"upload_path"}
    result = {key: value for key, value in job.items() if key not in hidden}
    if PRODUCT_HOME and job_has_result(job):
        result["media_available"] = job_media(job).is_file()
    result["can_retry"] = bool(PRODUCT_HOME and job["status"] == "interrupted" and job_media(job).is_file())
    return result


def job_media(job: dict[str, Any]) -> Path:
    suffix = Path(job.get("upload_path") or job.get("original_name") or "").suffix.lower()
    return job_file(job["id"]).parent / ("input" + suffix if suffix in ALLOWED_EXTENSIONS else "input")


def remove_upload(path: Path) -> None:
    try:
        path.unlink(missing_ok=True)
    except OSError:
        logger.warning("Could not remove temporary upload %s", path)


def model_is_available(model_key: str) -> bool:
    model_path = Path(MODEL_SPECS[model_key]["path"])
    if model_key == SHENAVA_MODEL_KEY:
        try:
            return all((model_path / name).stat().st_size == size and (model_path / name).is_file()
                       for name, (size, _) in CATALOG[model_key]["files"].items())
        except OSError:
            return False
    for name in ("config.json", "model.bin", "tokenizer.json", "vocabulary.json"):
        path = model_path / name
        if not path.is_file() or path.stat().st_size == 0:
            return False
    return True


def public_model_specs() -> list[dict[str, Any]]:
    return [
        {
            "key": key,
            "label": spec["label"],
            "short_label": spec["short_label"],
            "description": spec["description"],
            "forced_language": spec["forced_language"],
            "available": model_is_available(key),
        }
        for key, spec in MODEL_SPECS.items()
    ]


def job_model_label(job: dict[str, Any]) -> str:
    model_key = job.get("requested_model", DEFAULT_MODEL_KEY)
    if model_key == LEGACY_MODEL_KEY:
        return str(job.get("model_label") or LEGACY_MODEL_LABEL)
    return str(
        job.get("model_label")
        or MODEL_SPECS.get(model_key, MODEL_SPECS[DEFAULT_MODEL_KEY])["label"]
    )


def checkpoint_file(job_id: str) -> Path:
    return job_file(job_id).with_name("partial.jsonl")


def saved_segments(job_id: str) -> list[dict]:
    result = []
    try:
        with checkpoint_file(job_id).open(encoding="utf-8") as stream:
            for line in stream:
                try:
                    item = json.loads(line)
                except ValueError:
                    break
                if isinstance(item, dict) and all(key in item for key in ("start", "end", "text")):
                    result.append(item)
    except OSError:
        pass
    return result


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
            job = json.loads(path.read_text(encoding="utf-8"))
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
            elif job["status"] == "cancelled" and not job_has_result(job):
                remove_upload(job_media(job))
            model_key = job.get("requested_model", LEGACY_MODEL_KEY)
            if model_key not in MODEL_SPECS and model_key != LEGACY_MODEL_KEY:
                model_key = DEFAULT_MODEL_KEY
            job["requested_model"] = model_key
            job["model_label"] = job_model_label(job)
            if PRODUCT_HOME and job["status"] == "completed":
                job.setdefault("history_saved_at", job.get("finished_at") or job.get("created_at") or utc_now())
            if job != previous:
                persist_job(job)
            if PRODUCT_HOME and job["status"] not in ACTIVE_JOB_STATUSES:
                remove_upload(checkpoint_file(job["id"]))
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
        if not PRODUCT_HOME or not job_has_result(job):
            remove_upload(upload_path)
        release_model()


FAULT_MESSAGES = {
    "worker_exit": "موتور تبدیل ناگهان متوقف شد. می‌توانید همین فایل را دوباره امتحان کنید.",
    "engine_exit": "در اجرای قبلی بخش پردازش برنامه متوقف شد.",
    "interrupted": "اجرای قبلی برنامه پیش از پایان قطع شد.",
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
    if code == "gpu_error":
        return "برای علت و راه‌حل، وضعیت گرافیک را در «تنظیمات ← منابع و شیوهٔ اجرا» بررسی کنید."
    if code in {"webview_error", "desktop_error"}:
        return "آوانویس را دوباره باز کنید. در صورت تکرار، Microsoft Edge WebView2 Runtime را بررسی کنید."
    if code == "low_memory" or report.get("min_available_mib", 1024) < 500:
        return "حافظهٔ در دسترس پایین بوده است. برنامه‌های سنگین را ببندید و در تنظیمات منابع، حالت ۲ یا ۴ رشته را امتحان کنید."
    return "اگر کندی تکرار شد، در تنظیمات منابع تعداد رشته‌ها را کمتر کنید و همان فایل را دوباره امتحان کنید."


def gpu_results() -> dict:
    return runtime.read_json(USER_ROOT / "gpu-results.json")


def model_signature(model: str) -> str:
    weight = (Path(MODEL_SPECS[model]["path"]) / "model.bin").stat()
    return f"{weight.st_size}:{weight.st_mtime_ns}:{APP_VERSION}:benchmark-v2"


def gpu_valid(model: str, threads: int) -> bool:
    if model == SHENAVA_MODEL_KEY:
        return False
    result = gpu_results().get(model)
    try:
        return bool(isinstance(result, dict) and result.get("faster") is True
                    and result.get("threads") == threads and result.get("signature") == model_signature(model))
    except OSError:
        return False


def run_isolated_transcription(job_id: str) -> None:
    with jobs_lock:
        job = jobs[job_id]
        stop = job["cancel_event"]
        model = job["requested_model"]
        media = job_media(job)
        live = job.get("live_input")
        collected = []
        job["pending_segments"] = collected
    threads = runtime.effective_threads(USER_ROOT)
    device = "cuda" if runtime.settings(USER_ROOT)["gpu"] and gpu_valid(model, threads) else "cpu"
    context = {"model": model, "threads": threads, "device": device}
    active_file = reports.folder / "active.json"
    phase = "load"
    duration = processed = 0.0
    started = time.monotonic()
    last_sample = last_progress = 0.0
    slow_reported = memory_reported = terminal = False

    def observe(current_phase: str, waited: float = 0.0) -> None:
        nonlocal last_sample, slow_reported, memory_reported
        now = time.monotonic()
        if now - last_sample < 3:
            return
        last_sample = now
        sample = runtime.resources(USER_ROOT)
        available = sample.get("available_mib", 1024)
        context.update(duration_seconds=int(duration), processed_seconds=int(processed),
                       min_available_mib=min(available, context.get("min_available_mib", available)))
        try:
            runtime.write_json(active_file, {**context, "phase": current_phase})
        except OSError:
            pass
        if not memory_reported and (available < 128 or sample.get("commit_available_mib", 1024) < 256):
            memory_reported = True
            reports.record("low_memory", current_phase, context)
        if not slow_reported and waited >= 120 and not (live and current_phase == "decode"):
            slow_reported = True
            reports.record("slow_operation", current_phase, context)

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
        update_job(job_id, processing=True, status="loading_model",
                   stage=f"بارگذاری {job_model_label(job)}", progress=7, started_at=utc_now())
        observe(phase)
        with checkpoint_file(job_id).open("w", encoding="utf-8", buffering=1) as checkpoint:
            for selected in (("cuda", "cpu") if device == "cuda" else ("cpu",)):
                context["device"] = selected
                if selected == "cuda":
                    context["graphics"] = {"status": "running", "stage": "probe"}
                else:
                    context.pop("graphics", None)
                payload = {"action": "live" if live else "convert", "model": model, "model_path": str(MODEL_SPECS[model]["path"]),
                           "media": str(media), "threads": threads, "device": selected}
                try:
                    options = {"live": live} if live else {}
                    for event in runtime.worker_events(payload, stop, observe, **options):
                        kind = event["kind"]
                        if kind == "phase":
                            phase = event["phase"]
                            if selected == "cuda" and phase in {"load", "transcribe"}:
                                context["graphics"]["stage"] = "load" if phase == "load" else "inference"
                        elif kind == "graphics":
                            context["graphics"].update(runtime.graphics_diagnostic(event))
                        elif kind == "loaded":
                            started = time.monotonic()
                            with jobs_lock:
                                update_job(job_id, processing=True, status="transcribing",
                                           stage="تحلیل صدا و تشخیص گفتار", progress=10, eta_seconds=None,
                                           transcription_started=started, detected_language="fa")
                                model_state.update(state="ready", model_key=model, model_label=job_model_label(job),
                                                   loaded_at=utc_now(), message="مدل آماده است")
                            if selected == "cpu":
                                logger.info("%s loaded on CPU with int8 and %s threads", model, threads)
                            else:
                                logger.info("%s loaded on CUDA", model)
                        elif kind in {"audio", "done"}:
                            duration = float(event["duration"])
                        elif kind == "segment":
                            with jobs_lock:
                                if stop.is_set():
                                    raise JobCancelled()
                                part = {"start": round(event["start"], 3), "end": round(event["end"], 3),
                                        "text": event["text"]}
                                checkpoint.write(json.dumps(part, ensure_ascii=False) + "\n")
                                collected.append(part)
                                processed = max(processed, event["end"])
                        elif kind == "progress":
                            processed = max(processed, event["seconds"])
                        observe(phase)
                        if kind in {"audio", "segment", "progress"}:
                            progress()
                    break
                except runtime.WorkerFailure as error:
                    if selected != "cuda" or stop.is_set():
                        raise
                    context["graphics"].update(status="failed", reason=error.reason or error.code)
                    if error.code in {"disk_full", "media_error"}:
                        raise
                    try:
                        with runtime.CONFIG_LOCK:
                            results = gpu_results()
                            results.pop(model, None)
                            runtime.write_json(USER_ROOT / "gpu-results.json", results)
                    except OSError:
                        logger.exception("Could not disable GPU for the current model")
                    if collected:
                        raise runtime.WorkerFailure("gpu_error", error.phase, error.exit_code, error.location,
                                                    reason=error.reason) from error
                    reports.record("gpu_error", error.phase, {**context, **error.location}, error.exit_code)
                    phase = "load"
                    update_job(job_id, processing=True, status="loading_model", progress=7,
                               stage="گرافیک در دسترس نبود، تلاش دوباره با پردازنده")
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
        update_job(job_id, processing=True, status="completed", stage="تکمیل شد", progress=100, eta_seconds=0,
                   duration_seconds=round(duration, 2), processed_seconds=round(duration, 2), transcript=text,
                   segments=collected, transcription_seconds=elapsed, finished_at=finished, preview=text[-500:], **extra)
        logger.info("Job %s completed in %.2f seconds", job_id, elapsed)
        terminal = True
    except JobCancelled:
        finish_cancelled_job(job_id)
        terminal = True
    except Exception as error:
        if stop.is_set():
            finish_cancelled_job(job_id)
        else:
            if isinstance(error, runtime.WorkerFailure):
                code, phase, exit_code = error.code, error.phase, error.exit_code
                context.update(error.location)
            else:
                code, exit_code = runtime.fault_code(error, phase, context["device"]), None
                context.update(runtime.fault_location(error))
                logger.exception("Unexpected transcription error")
            reports.record(code, phase, context, exit_code)
            if code == "media_error" and not collected:
                update_job(job_id, status="failed", stage="خطا", error=fault_message(code), eta_seconds=None, finished_at=utc_now())
                remove_upload(media)
            else:
                update_job(job_id, **interrupted_result(job, collected, fault_message(code)))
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
            remove_upload(active_file)
            remove_upload(checkpoint_file(job_id))
            if job["status"] == "cancelled" and not job_has_result(job):
                remove_upload(media)


def run_jobs(job_ids: list[str]) -> None:
    for job_id in job_ids:
        with jobs_lock:
            if stopping:
                return
        try:
            run_transcription(job_id)
        except Exception:
            logger.exception("Unexpected error while processing queued job %s", job_id)
            if reports:
                reports.record("unexpected_error", "transcribe")


def timestamp(seconds: float) -> str:
    whole = max(0, round(seconds))
    hours, remainder = divmod(whole, 3600)
    minutes, secs = divmod(remainder, 60)
    return f"{hours:02d}:{minutes:02d}:{secs:02d}"


def markdown_for(job: dict[str, Any]) -> str:
    title = Path(job["original_name"]).stem
    lines = [
        f"# متن پیاده‌سازی‌شده: {title}",
        "",
        f"- مدل: {job_model_label(job)}",
        f"- زبان تشخیص‌داده‌شده: {job.get('detected_language') or 'نامشخص'}",
        f"- مدت فایل: {timestamp(float(job.get('duration_seconds') or 0))}",
        "",
        "## متن",
        "",
    ]
    if job["status"] in {"cancelled", "interrupted"}:
        lines[2:2] = ["**متن ناتمام — تبدیل لغو شد.**", ""]
    for segment in job.get("segments", []):
        lines.append(
            f"**[{timestamp(float(segment['start']))} - "
            f"{timestamp(float(segment['end']))}]** {segment['text']}"
        )
        lines.append("")
    if not job.get("segments"):
        lines.extend([job.get("transcript", ""), ""])
    return "\n".join(lines)


def find_pdf_font() -> tuple[Path, Path]:
    candidates = [
        (Path(r"C:\Windows\Fonts\tahoma.ttf"), Path(r"C:\Windows\Fonts\tahomabd.ttf")),
        (Path(r"C:\Windows\Fonts\arial.ttf"), Path(r"C:\Windows\Fonts\arialbd.ttf")),
        (Path(r"C:\Windows\Fonts\segoeui.ttf"), Path(r"C:\Windows\Fonts\segoeuib.ttf")),
    ]
    for regular, bold in candidates:
        if regular.exists():
            return regular, bold if bold.exists() else regular
    raise FileNotFoundError("فونت Unicode مناسب برای ساخت PDF پیدا نشد.")


def is_rtl(text: str) -> bool:
    return bool(re.search(r"[\u0600-\u06ff]", text))


def pdf_for(job: dict[str, Any]) -> bytes:
    from fpdf import FPDF

    regular_font, bold_font = find_pdf_font()

    class TranscriptPDF(FPDF):
        def footer(self) -> None:
            self.set_y(-12)
            self.set_font("Transcript", size=8)
            self.set_text_color(120, 126, 138)
            self.set_text_shaping(False)
            self.cell(0, 6, f"Page {self.page_no()}", align="C")
            self.set_text_shaping(True)

    pdf = TranscriptPDF(format="A4", unit="mm")
    pdf.set_margins(18, 18, 18)
    pdf.set_auto_page_break(auto=True, margin=18)
    pdf.add_font("Transcript", fname=str(regular_font))
    pdf.add_font("Transcript", style="B", fname=str(bold_font))
    pdf.set_title(f"Transcript - {job['original_name']}")
    pdf.set_author("AvaNevis")
    pdf.set_creator("AvaNevis")
    pdf.set_text_shaping(True)
    pdf.add_page()

    title = f"متن پیاده‌سازی‌شده: {Path(job['original_name']).stem}"
    pdf.set_font("Transcript", style="B", size=16)
    pdf.set_text_color(20, 31, 51)
    pdf.multi_cell(0, 10, title, align="R" if is_rtl(title) else "L")
    pdf.ln(2)

    metadata = (
        f"مدل: {job_model_label(job)}\n"
        f"زبان تشخیص‌داده‌شده: {job.get('detected_language') or 'نامشخص'}\n"
        f"مدت فایل: {timestamp(float(job.get('duration_seconds') or 0))}"
    )
    if job["status"] in {"cancelled", "interrupted"}:
        metadata = "متن ناتمام — تبدیل لغو شد.\n" + metadata
    pdf.set_font("Transcript", size=10)
    pdf.set_text_color(82, 91, 108)
    pdf.multi_cell(0, 7, metadata, align="R")
    pdf.ln(4)

    pdf.set_font("Transcript", size=11)
    pdf.set_text_color(24, 31, 43)
    segments = job.get("segments", [])
    if segments:
        for segment in segments:
            time_line = (
                f"{timestamp(float(segment['start']))} - "
                f"{timestamp(float(segment['end']))}"
            )
            pdf.set_text_shaping(False)
            pdf.set_font("Transcript", size=8)
            pdf.set_text_color(82, 91, 108)
            pdf.set_x(pdf.l_margin)
            pdf.multi_cell(0, 5, time_line, align="R")
            pdf.set_text_shaping(True)
            pdf.set_font("Transcript", size=11)
            pdf.set_text_color(24, 31, 43)
            segment_text = segment["text"]
            pdf.set_x(pdf.l_margin)
            pdf.multi_cell(
                0,
                7,
                segment_text,
                align="R" if is_rtl(segment_text) else "L",
            )
            pdf.ln(2)
    else:
        transcript = job.get("transcript", "") or "متنی تشخیص داده نشد."
        pdf.multi_cell(0, 7, transcript, align="R" if is_rtl(transcript) else "L")

    result = pdf.output()
    return bytes(result)


@app.errorhandler(RequestEntityTooLarge)
def file_too_large(_error):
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
        models=models,
        has_models=any(model["available"] for model in models),
        default_model=selected_default_model(),
        product=bool(PRODUCT_HOME),
        cpu_only_model=SHENAVA_MODEL_KEY,
        feedback_max_length=runtime.FEEDBACK_MAX_LENGTH,
        version=APP_VERSION,
        catalog=model_setup.catalog() if PRODUCT_HOME else {},
        github_model_release=GITHUB_RELEASE,
        models_dir=MODELS_DIR,
        has_iransans=interface_font() is not None,
        visual_quality=visual_quality,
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
        active = next((job for job in jobs.values() if job["status"] in ACTIVE_JOB_STATUSES), None)
        last_batch = next((job["batch_id"] for job in sorted(
            jobs.values(), key=lambda item: item.get("created_at", ""), reverse=True
        ) if job.get("batch_id")), None)
    return jsonify(
        model=selected_default_model(),
        default_model=selected_default_model(),
        models=public_model_specs(),
        device="CPU",
        compute_type="int8",
        cpu_threads=runtime.effective_threads(USER_ROOT) if ISOLATE_INFERENCE else CPU_THREADS,
        model_state=dict(model_state),
        transcription_active=bool(active and not active.get("live_input")),
        active_model=active["requested_model"] if active and not active.get("live_input") else None,
        last_batch=last_batch,
        version=APP_VERSION,
    )


@app.get("/api/performance")
def performance():
    if not ISOLATE_INFERENCE:
        abort(404)
    system = runtime.resources(USER_ROOT)
    maximum = runtime.thread_limit(system)
    threads = runtime.effective_threads(USER_ROOT, system)
    settings = runtime.settings(USER_ROOT)
    settings["threads"] = min(settings["threads"], maximum)
    with jobs_lock:
        if gpu_probe["state"] == "idle":
            gpu_probe["state"] = "checking"
            threading.Thread(target=probe_graphics, name="graphics-capability", daemon=True).start()
        return jsonify(resources=system, recommended=runtime.recommendation(system), threads=threads,
                       maximum_threads=maximum, settings=settings, benchmark=benchmark_state.copy(),
                       graphics=gpu_probe.copy(),
                       gpu_ready=[key for key in MODEL_SPECS if gpu_valid(key, threads)],
                       override=bool(re.fullmatch(r"[1-9][0-9]?", os.environ.get("WHISPER_CPU_THREADS", ""))))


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
        if action == "check":
            updater.check()
        elif action == "download" and payload.get("confirmed") is True:
            updater.start_download()
        elif action == "cancel":
            updater.cancelled.set()
        elif action == "install" and payload.get("confirmed") is True:
            with jobs_lock:
                if stopping or uploads_active or benchmark_state["state"] == "running" or model_setup.status()["state"] == "working" or any(
                    job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()
                ):
                    raise UpdateError("پس از پایان بارگذاری فایل‌ها یا پردازش جاری، نسخهٔ تازه را نصب کنید.")
                updater.begin_install()
                stopping = True
                benchmark_stop.set()
            threading.Timer(1, os._exit, args=(0,)).start()
        else:
            abort(400)
    except UpdateError as error:
        return jsonify(error=str(error)), 409
    return jsonify(updater.public()), 202


@app.put("/api/performance")
def save_performance():
    if not ISOLATE_INFERENCE:
        abort(404)
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict) or type(payload.get("threads")) is not int or type(payload.get("gpu")) is not bool:
        abort(400)
    system = runtime.resources(USER_ROOT)
    if not 0 <= payload["threads"] <= runtime.thread_limit(system):
        return jsonify(error="تعداد رشته‌ها را در محدودهٔ نمایش‌داده‌شده برای این دستگاه انتخاب کنید."), 400
    with runtime.CONFIG_LOCK:
        threads = runtime.effective_threads(USER_ROOT, system, configured=payload["threads"])
        if payload["gpu"] and not any(gpu_valid(key, threads) for key in MODEL_SPECS):
            return jsonify(error="ابتدا آزمون شتاب گرافیک را برای یک مدل با موفقیت انجام دهید."), 409
        runtime.write_json(USER_ROOT / "performance.json", {"threads": payload["threads"], "gpu": payload["gpu"]})
    return performance()


def probe_graphics() -> None:
    capability = {"state": "unavailable"}
    try:
        for event in runtime.worker_events(
            {"action": "capability", "device": "cuda"}, threading.Event(), timeout=25,
        ):
            if event["kind"] == "graphics":
                capability.update(runtime.graphics_diagnostic(event))
            if event["kind"] == "done":
                capability.update(runtime.graphics_diagnostic(event))
                capability["state"] = "available" if event["supported"] else "unavailable"
    except runtime.WorkerFailure as error:
        capability.update(state="unavailable", reason=error.reason or error.code)
    except OSError:
        capability.update(state="unavailable", reason="unexpected_error")
    with jobs_lock:
        gpu_probe.clear()
        gpu_probe.update(capability)


def run_gpu_benchmark(model: str, threads: int, configured_threads: int) -> None:
    graphics = {"status": "running", "stage": "probe"}
    context = {"phase": "benchmark", "model": model, "threads": threads, "device": "cuda", "graphics": graphics}
    active = reports.folder / "active.json"
    result = {"state": "unavailable", "model": model, "device": "cuda"}
    exit_code = None

    def checkpoint() -> None:
        try:
            runtime.write_json(active, context)
        except OSError:
            pass

    try:
        checkpoint()
        signature = model_signature(model)
        base = {"action": "benchmark", "model": model,
                "model_path": str(MODEL_SPECS[model]["path"]), "threads": threads}
        timings = {}
        for device in ("cuda", "cpu"):
            context["device"] = device
            graphics["stage"] = "probe" if device == "cuda" else "load"
            checkpoint()
            for event in runtime.worker_events({**base, "device": device}, benchmark_stop, timeout=160):
                kind = event["kind"]
                if kind == "graphics":
                    graphics.update(runtime.graphics_diagnostic(event))
                elif kind == "phase" and event["phase"] == "load":
                    graphics["stage"] = "load"
                elif kind == "loaded":
                    graphics["stage"] = "inference"
                elif kind == "done":
                    timings[device] = event["seconds"]
                    graphics.update(stage="cleanup", **{f"{device}_ms": round(event["seconds"] * 1000)})
                checkpoint()
            if benchmark_stop.is_set():
                return
        graphics.update(stage="compare")
        faster = 0 < timings["cuda"] <= timings["cpu"] * 0.85
        completed = {"state": "completed", "model": model, "faster": faster, "threads": threads,
                     "signature": signature, "cpu_seconds": timings["cpu"], "gpu_seconds": timings["cuda"],
                     "configured_threads": configured_threads}
        with runtime.CONFIG_LOCK:
            results = gpu_results()
            results[model] = completed
            runtime.write_json(USER_ROOT / "gpu-results.json", results)
        context["device"] = "cuda"
        graphics.update(status="completed")
        result = completed
    except runtime.WorkerFailure as error:
        if benchmark_stop.is_set():
            return
        reason = error.reason or error.code
        result.update(device=context["device"], reason=reason)
        graphics.update(status="failed", reason=reason)
        context.update(error.location)
        exit_code = error.exit_code
        if error.reason not in {"no_cuda_device", "unsupported_cuda"}:
            reports.record(error.code, "benchmark", context, exit_code)
    except Exception as error:
        logger.exception("GPU benchmark failed")
        result.update(device=context["device"], reason="unexpected_error")
        graphics.update(status="failed", reason="unexpected_error")
        context.update(runtime.fault_location(error))
        reports.record("unexpected_error", "benchmark", context)
    finally:
        try:
            if not benchmark_stop.is_set():
                runtime.write_json(reports.folder / "graphics-benchmark.json", {**context, "exit_code": exit_code})
        except OSError:
            logger.exception("Could not save the latest graphics diagnostic")
        finally:
            try:
                active.unlink(missing_ok=True)
            except OSError:
                logger.exception("Could not clear the graphics benchmark checkpoint")
    if result["state"] == "unavailable":
        try:
            with runtime.CONFIG_LOCK:
                results = gpu_results()
                if results.pop(model, None):
                    runtime.write_json(USER_ROOT / "gpu-results.json", results)
        except OSError:
            logger.exception("Could not invalidate graphics benchmark")
    with jobs_lock:
        benchmark_state.clear()
        benchmark_state.update(result)


@app.post("/api/performance/benchmark")
def start_gpu_benchmark():
    if not ISOLATE_INFERENCE:
        abort(404)
    payload = request.get_json(silent=True)
    model = payload.get("model") if isinstance(payload, dict) else None
    if not isinstance(model, str) or model not in MODEL_SPECS or not model_is_available(model):
        return jsonify(error="ابتدا مدل انتخاب‌شده را نصب کنید."), 400
    if model == SHENAVA_MODEL_KEY:
        return jsonify(error="شیوا در این نسخه روی پردازنده اجرا می‌شود."), 400
    system = runtime.resources(USER_ROOT)
    maximum = runtime.thread_limit(system)
    configured = payload.get("threads", min(runtime.settings(USER_ROOT)["threads"], maximum))
    if type(configured) is not int or not 0 <= configured <= maximum:
        return jsonify(error="تعداد رشته‌ها را در محدودهٔ نمایش‌داده‌شده برای این دستگاه انتخاب کنید."), 400
    threads = runtime.effective_threads(USER_ROOT, system, configured=configured)
    with jobs_lock:
        if stopping or benchmark_state["state"] == "running" or model_setup.status()["state"] == "working" or any(
            job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()
        ):
            return jsonify(error="پس از پایان تبدیل یا آماده‌سازی مدل، آزمون گرافیک را شروع کنید."), 409
        benchmark_state.clear()
        benchmark_state.update(state="running", model=model, threads=threads)
        benchmark_stop.clear()
        executor.submit(run_gpu_benchmark, model, threads, configured)
    return jsonify(ok=True), 202


def describe_report(report):
    if not report:
        return jsonify(report=None)
    manual = report["code"] == "manual_report"
    return jsonify(report=report,
                   message="گزارش فنی به درخواست شما آماده شد." if manual else fault_message(report["code"]),
                   guidance="" if manual else report_guidance(report),
                   online=bool(reports.endpoint), destination=runtime.urlsplit(reports.endpoint).hostname if reports.endpoint else None)


@app.get("/api/reports/pending")
def pending_report():
    if not reports:
        abort(404)
    return describe_report(reports.oldest())


@app.post("/api/reports/manual")
def manual_report():
    if not reports:
        abort(404)
    with jobs_lock:
        context = runtime.read_json(reports.folder / "graphics-benchmark.json")
        if not context:
            context = {"threads": runtime.effective_threads(USER_ROOT)}
            if gpu_probe["state"] in {"available", "unavailable"}:
                context.update(device="cuda", graphics={
                    **gpu_probe, "stage": "probe", "status": "ready" if gpu_probe["state"] == "available" else "unavailable",
                })
    exit_code = context.get("exit_code")
    report = reports.record("manual_report", "request", context, exit_code if type(exit_code) is int else None)
    if not report:
        return jsonify(error="آماده‌سازی گزارش انجام نشد. فضای خالی دیسک را بررسی کنید و دوباره تلاش کنید."), 507
    return describe_report(report), 201


@app.get("/api/reports/<report_id>/download")
def download_report(report_id):
    report = reports.get(report_id) if reports else {}
    if not report:
        abort(404)
    return send_file(BytesIO(json.dumps(report, ensure_ascii=False, indent=2).encode("utf-8")),
                     mimetype="application/json", as_attachment=True, download_name=f"AvaNevis-report-{report_id}.json")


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
    if not reports or not reports.get(report_id):
        abort(404)
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        abort(400)
    if payload.get("action") == "discard":
        reports.discard(report_id)
        return "", 204
    if payload.get("action") == "send" and payload.get("confirmed") is True:
        if not reports.endpoint:
            return jsonify(error="نشانی دریافت گزارش تنظیم نشده است. می‌توانید فایل گزارش را ذخیره کنید."), 503
        if reports.send(report_id):
            return "", 204
        return jsonify(error="ارسال انجام نشد. گزارش روی همین دستگاه برای تلاش دوباره باقی ماند."), 502
    abort(400)


@app.errorhandler(500)
def unexpected_request_error(_error):
    if reports:
        cause = getattr(_error, "original_exception", None)
        reports.record("unexpected_error", "request", runtime.fault_location(cause) if cause else None)
    return jsonify(error=fault_message("unexpected_error")), 500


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
    try:
        source = request.args.get("source")
        upload = None
        if source == "upload":
            if not request.content_length or request.content_length > 1_650_000_000:
                raise SetupError("حجم فایل ZIP مدل معتبر نیست.")
            upload = request.files.get("archive")
            if not upload or not upload.filename.lower().endswith(".zip"):
                raise SetupError("فایل ZIP مدل را انتخاب کنید.")
        with jobs_lock:
            if stopping or benchmark_state["state"] == "running" or any(job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()):
                raise SetupError("برای نصب مدل ابتدا منتظر پایان صف پردازش بمانید.")
            model_setup.start(request.args.get("key"), source, upload)
    except SetupError as exc:
        return jsonify(error=str(exc)), 400
    return jsonify(model_setup.status()), 202


@app.post("/api/setup/control")
def control_model_setup():
    if not PRODUCT_HOME:
        abort(404)
    action = request.args.get("action")
    with jobs_lock:
        if action == "resume" and (stopping or benchmark_state["state"] == "running" or any(
            job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()
        )):
            return jsonify(error="پس از پایان پردازش فایل‌ها دانلود را ادامه دهید."), 409
        try:
            model_setup.control(action, request.args.get("key"))
        except SetupError as exc:
            return jsonify(error=str(exc)), 409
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
        if stopping or not job or (batch is not None and batch != job.get("batch_id")):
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
        active = [job for job in jobs.values() if job["status"] in ACTIVE_JOB_STATUSES]
        setup = model_setup.status()
        setting_up = setup["state"] == "working"
        benchmarking = benchmark_state["state"] == "running"
        if not confirmed and (active or setting_up or benchmarking):
            message = (
                "تبدیل در جریان است و متن آماده‌شده در تاریخچه ذخیره می‌شود. از برنامه خارج می‌شوید؟"
                if active else "آماده‌سازی مدل یا آزمون گرافیک هنوز در جریان است. از برنامه خارج می‌شوید؟"
            )
            return jsonify(confirm_exit=True, error=message), 409
        for job in active:
            job["cancel_event"].set()
            finish_cancelled_job(job["id"])
        if setting_up and setup["source"] in DOWNLOAD_SOURCES:
            try:
                model_setup.control("pause", setup["key"])
            except SetupError:
                pass  # The download may have finished while processing the request.
        remember_view()
        stopping = True
        if ISOLATE_INFERENCE:
            benchmark_stop.set()
    threading.Timer(1, os._exit, args=(0,)).start()
    return jsonify(ok=True)


@app.get("/api/history")
def saved_results():
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        results = [
            {field: job.get(field) for field in ("id", "original_name", "created_at", "history_saved_at", "model_label", "status")}
            for job in jobs.values() if job.get("history_saved_at")
        ]
    return jsonify(sorted(results, key=lambda job: job["history_saved_at"], reverse=True))


@app.put("/api/history/<job_id>")
def save_result(job_id):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        job = jobs.get(job_id)
        if not job:
            abort(404)
        if not job_has_result(job) or not job.get("transcript"):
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
    if not job.get("history_saved_at"):
        return remove_result(job["id"])
    archived = job.copy()
    for field in ("batch_id", "batch_index", "upload_path"):
        archived.pop(field, None)
    try:
        job_media(job).unlink(missing_ok=True)
        persist_job(archived)
    except OSError:
        logger.exception("Could not archive transcript for job %s", job["id"])
        return False
    jobs[job["id"]] = archived
    return True


@app.get("/api/jobs")
def list_jobs():
    with jobs_lock:
        saved = sorted(
            (public_job(job) for job in jobs.values()),
            key=lambda item: item.get("created_at", ""),
            reverse=True,
        )
    return jsonify(saved[:20])


def queued_job(original_name: str, upload_path: Path, requested_language: str,
               requested_model: str, file_size: int) -> dict[str, Any]:
    return {
        "id": upload_path.parent.name,
        "original_name": original_name,
        "file_size": file_size,
        "requested_language": requested_language,
        "requested_model": requested_model,
        "model_label": MODEL_SPECS[requested_model]["label"],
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
    with jobs_lock:
        if not model_is_available(SHENAVA_MODEL_KEY):
            return jsonify(error="برای تبدیل در لحظه ابتدا مدل شیوا را نصب کنید."), 409
        if stopping or uploads_active or model_setup.status()["state"] == "working" or benchmark_state["state"] == "running" or any(
            job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()
        ):
            return jsonify(error="پس از پایان پردازش جاری می‌توانید ضبط را شروع کنید."), 409
        if runtime.resources(USER_ROOT).get("disk_free_mib", 256) < 64:
            return jsonify(error=fault_message("disk_full")), 507
        job_id = uuid.uuid4().hex
        media = JOBS_DIR / job_id / "input.wav"
        media.parent.mkdir()
        name = datetime.now().strftime("ضبط زنده %Y-%m-%d %H-%M-%S.wav")
        job = queued_job(name, media, "fa", SHENAVA_MODEL_KEY, 0)
        job["live_input"] = runtime.LiveAudio()
        persist_job(job)
        jobs[job_id] = job
        executor.submit(run_jobs, [job_id])
    return jsonify(id=job_id), 201


@app.get("/api/live/<job_id>")
def live_capture_status(job_id):
    with jobs_lock:
        job = jobs.get(job_id)
        if not PRODUCT_HOME or not job or not (live := job.get("live_input")):
            abort(404)
        live.last_seen = time.monotonic()
        parts = job.get("pending_segments", job["segments"]) if job["status"] in ACTIVE_JOB_STATUSES else job["segments"]
        offset = max(0, request.args.get("from", 0, type=int))
        return jsonify(status=job["status"], text=[part["text"] for part in parts[offset:]],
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
        if job["status"] not in ACTIVE_JOB_STATUSES or live.finished.is_set() or index != live.next_index:
            return jsonify(error="این ضبط دیگر صدا دریافت نمی‌کند."), 409
        if live.received + len(packet) > runtime.LIVE_MAX_BYTES:
            live.finished.set()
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
    if requested_language not in LANGUAGES:
        requested_language = "auto"
    requested_model = request.form.get("model", selected_default_model())
    if requested_model not in MODEL_SPECS:
        raise ValueError("مدل انتخاب‌شده معتبر نیست.")
    if not model_is_available(requested_model):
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
            if job["file_size"] == 0:
                raise ValueError(f"فایل «{upload.filename}» خالی است.")
            if batch_id is not None:
                job.update(batch_id=batch_id, batch_index=index)
            persist_job(job)
            pending[job["id"]] = job

        with jobs_lock:
            if PRODUCT_HOME and (stopping or model_setup.status()["state"] == "working" or benchmark_state["state"] == "running"):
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
    return {"id": batch_id, "jobs": [
        {**{field: job[field] for field in fields},
         "has_partial_text": job["status"] in {"cancelled", "interrupted"} and job_has_result(job),
         "can_retry": bool(PRODUCT_HOME and job["status"] == "interrupted" and job_media(job).is_file())}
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
            remember_view(job=job["id"])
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
            remember_view(batch=batch_id)
        return jsonify(batch_response(batch_id, members)), 202


def disk_space_response():
    if ISOLATE_INFERENCE and request.content_length:
        system = runtime.resources(USER_ROOT)
        free = system.get("disk_free_mib")
        if free is not None and free * runtime.MIB < request.content_length + 64 * runtime.MIB:
            reports.record("disk_full", "request")
            return jsonify(error=fault_message("disk_full")), 507
    return None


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
        if job["status"] != "interrupted" or not job_media(job).is_file():
            return jsonify(error="فایل اولیه برای تلاش دوباره در دسترس نیست."), 409
        model = job.get("requested_model")
        if model not in MODEL_SPECS or not model_is_available(model):
            return jsonify(error="ابتدا مدل این فایل را آماده کنید."), 409
        if stopping or benchmark_state["state"] == "running" or model_setup.status()["state"] == "working":
            return jsonify(error="پس از آماده شدن برنامه دوباره تلاش کنید."), 409
        if job_has_result(job):
            history_id = uuid.uuid5(uuid.UUID(job_id), job["finished_at"]).hex
            archive = {key: value for key, value in job.items()
                       if key not in JOB_RUNTIME_FIELDS | {"batch_id", "batch_index", "upload_path"}}
            archive.update(id=history_id, status="cancelled")
            job_file(history_id).parent.mkdir(exist_ok=True)
            persist_job(archive)
            archive["cancel_event"] = threading.Event()
            jobs[history_id] = archive
        remove_upload(checkpoint_file(job_id))
        job["cancel_event"] = threading.Event()
        batch = job.get("batch_id") or uuid.uuid4().hex
        update_job(job_id, status="queued", stage="در صف پردازش", progress=3, error=None,
                   processed_seconds=0, duration_seconds=None, eta_seconds=None, transcript="", segments=[],
                   preview="", history_saved_at=None, started_at=None, finished_at=None, transcription_seconds=None,
                   batch_id=batch, batch_index=job.get("batch_index", 0))
        remember_view(batch=batch, job=job_id)
        executor.submit(run_jobs, [job_id])
        return jsonify(public_job(job)), 202


@app.delete("/api/batches/<batch_id>")
def delete_batch(batch_id: str):
    if not PRODUCT_HOME:
        abort(404)
    with jobs_lock:
        members = [job for job in jobs.values() if job.get("batch_id") == batch_id]
        if not members:
            abort(404)
        if any(job["status"] in ACTIVE_JOB_STATUSES for job in members):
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
        return send_file(media, download_name=Path(job["original_name"]).name,
                         as_attachment=request.args.get("download") == "1", conditional=True)


@app.get("/api/jobs/<job_id>")
def get_job(job_id: str):
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        return jsonify(public_job(job))


@app.post("/api/jobs/<job_id>/cancel")
def cancel_job(job_id: str):
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        if job["status"] not in ACTIVE_JOB_STATUSES:
            return jsonify(public_job(job))
        job["cancel_event"].set()
        job["stage"] = "در حال لغو..."
        persist_job(job)
        return jsonify(public_job(job))


@app.get("/api/jobs/<job_id>/download/<format_name>")
def download_job(job_id: str, format_name: str):
    with jobs_lock:
        job = jobs.get(job_id)
        if job is None:
            abort(404)
        if not job_has_result(job):
            return jsonify(error="پردازش این فایل هنوز کامل نشده است."), 409
        snapshot = public_job(job)

    base_name = re.sub(r"[^\w\-]+", "-", Path(snapshot["original_name"]).stem).strip("-")
    base_name = base_name or "transcript"
    if format_name == "md":
        content = markdown_for(snapshot).encode("utf-8")
        return send_file(
            BytesIO(content),
            mimetype="text/markdown; charset=utf-8",
            as_attachment=True,
            download_name=f"{base_name}-transcript.md",
        )
    if format_name == "pdf":
        content = pdf_for(snapshot)
        return send_file(
            BytesIO(content),
            mimetype="application/pdf",
            as_attachment=True,
            download_name=f"{base_name}-transcript.pdf",
        )
    abort(404)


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
            logger.info("Preferred localhost port %s unavailable; asking Windows for a free port", preferred_port)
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
    if PRODUCT_HOME:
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
