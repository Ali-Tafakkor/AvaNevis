from __future__ import annotations

import atexit
import gc
import hmac
import json
import logging
import math
import os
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

from flask import Flask, abort, jsonify, redirect, render_template, request, send_file
from werkzeug.datastructures import FileStorage
from werkzeug.exceptions import RequestEntityTooLarge

from model_setup import DOWNLOAD_SOURCES, GITHUB_RELEASE, ModelSetup, SetupError


BASE_DIR = Path(__file__).resolve().parent
PRODUCT_HOME = os.environ.get("WHISPER_PRODUCT_HOME")
USER_ROOT = Path(PRODUCT_HOME) if PRODUCT_HOME else BASE_DIR
MODELS_DIR = BASE_DIR / "models"
DATA_DIR = USER_ROOT / "data"
JOBS_DIR = DATA_DIR / "jobs"
VIEW_FILE = DATA_DIR / "workspace.json"
LOG_DIR = USER_ROOT / "logs"
APP_VERSION = os.environ.get("WHISPER_PRODUCT_VERSION", "1.5.0")
FONT_PROFILE = USER_ROOT if PRODUCT_HOME else Path(os.environ.get("LOCALAPPDATA", BASE_DIR)) / "WhisperLocal"
LAUNCH_TOKEN = os.environ.get("WHISPER_LAUNCH_TOKEN", "")
local_address = ""
NAVA_MODEL_KEY = "nava-ct2"
LEGACY_MODEL_KEY = "large-v3"
LEGACY_MODEL_LABEL = "Faster-Whisper large-v3"
MODEL_SPECS: dict[str, dict[str, Any]] = {
    "givia-persian-turbo": {
        "label": "Givia Persian Turbo (large-v3-turbo)",
        "description": "مدل سریع‌تر و بهینه‌شده برای گفتار فارسی ایران",
        "path": MODELS_DIR / "faster-whisper-large-v3-turbo-persian",
        "forced_language": "fa",
    },
    NAVA_MODEL_KEY: {
        "label": "نوا (Nava CT2)",
        "description": "مدل فارسی با زمان‌بندی بر اساس قطعه‌های گفتار",
        "path": MODELS_DIR / "nava-ct2",
        "forced_language": "fa",
    },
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
JOB_RUNTIME_FIELDS = {"cancel_event", "pending_segments", "transcription_started"}
LANGUAGES = {"auto": None, "fa": "fa", "en": "en"}
CPU_THREADS = max(1, int(os.environ.get("WHISPER_CPU_THREADS", "8")))

jobs: dict[str, dict[str, Any]] = {}
jobs_lock = threading.RLock()
executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="whisper-job")
model_lock = threading.Lock()
model_instance = None
loaded_model_key: str | None = None
stopping = False
model_state: dict[str, Any] = {
    "state": "idle",
    "message": "مدل انتخابی هنگام شروع پردازش بارگذاری می‌شود",
    "model_key": None,
    "model_label": None,
    "loaded_at": None,
}


def verify_model_load(path: Path) -> None:
    global model_instance, loaded_model_key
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
    return response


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
    return job["status"] == "completed" or (job["status"] == "cancelled" and bool(job.get("transcript")))


def public_job(job: dict[str, Any]) -> dict[str, Any]:
    hidden = JOB_RUNTIME_FIELDS | {"upload_path"}
    result = {key: value for key, value in job.items() if key not in hidden}
    if PRODUCT_HOME and job_has_result(job):
        result["media_available"] = job_media(job).is_file()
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


def load_saved_jobs() -> None:
    for path in JOBS_DIR.glob("*/job.json"):
        try:
            job = json.loads(path.read_text(encoding="utf-8"))
            previous = job.copy()
            if job.get("status") in ACTIVE_JOB_STATUSES:
                job.update(
                    status="failed",
                    stage="متوقف‌شده",
                    error="اجرای قبلی پیش از پایان بسته شده است. فایل را دوباره ارسال کنید.",
                    finished_at=utc_now(),
                )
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
        segments = list(job.get("pending_segments", ()))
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


def run_jobs(job_ids: list[str]) -> None:
    for job_id in job_ids:
        with jobs_lock:
            if stopping:
                return
        try:
            run_transcription(job_id)
        except Exception:
            logger.exception("Unexpected error while processing queued job %s", job_id)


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
    if job["status"] == "cancelled":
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
    if job["status"] == "cancelled":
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
    return render_template(
        "index.html",
        models=models,
        has_models=any(model["available"] for model in models),
        default_model=selected_default_model(),
        product=bool(PRODUCT_HOME),
        version=APP_VERSION,
        catalog=model_setup.catalog() if PRODUCT_HOME else {},
        github_model_release=GITHUB_RELEASE,
        models_dir=MODELS_DIR,
        has_iransans=interface_font() is not None,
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
        transcription_active = any(job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values())
        last_batch = next((job["batch_id"] for job in sorted(
            jobs.values(), key=lambda item: item.get("created_at", ""), reverse=True
        ) if job.get("batch_id")), None)
    return jsonify(
        model=selected_default_model(),
        default_model=selected_default_model(),
        models=public_model_specs(),
        device="CPU",
        compute_type="int8",
        cpu_threads=CPU_THREADS,
        model_state=dict(model_state),
        transcription_active=transcription_active,
        last_batch=last_batch,
        version=APP_VERSION,
    )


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
        github_token = None
        if source == "upload":
            if not request.content_length or request.content_length > 1_650_000_000:
                raise SetupError("حجم فایل ZIP مدل معتبر نیست.")
            upload = request.files.get("archive")
            if not upload or not upload.filename.lower().endswith(".zip"):
                raise SetupError("فایل ZIP مدل را انتخاب کنید.")
        elif source == "github":
            payload = request.get_json(silent=True)
            if isinstance(payload, dict):
                github_token = payload.get("token")
        with jobs_lock:
            if stopping or any(job["status"] in ACTIVE_JOB_STATUSES for job in jobs.values()):
                raise SetupError("برای نصب مدل ابتدا منتظر پایان صف پردازش بمانید.")
            model_setup.start(request.args.get("key"), source, upload, github_token=github_token)
    except SetupError as exc:
        return jsonify(error=str(exc)), 400
    return jsonify(model_setup.status()), 202


@app.post("/api/setup/control")
def control_model_setup():
    if not PRODUCT_HOME:
        abort(404)
    action = request.args.get("action")
    with jobs_lock:
        if action == "resume" and (stopping or any(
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
        if not confirmed and (active or setting_up):
            message = (
                "تبدیل در جریان است و متن آماده‌شده در تاریخچه ذخیره می‌شود. از برنامه خارج می‌شوید؟"
                if active else "آماده‌سازی مدل هنوز در جریان است. از برنامه خارج می‌شوید؟"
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


def queued_job(
    upload: FileStorage, upload_path: Path, requested_language: str, requested_model: str
) -> dict[str, Any]:
    return {
        "id": upload_path.parent.name,
        "original_name": upload.filename,
        "file_size": upload_path.stat().st_size,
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
            job = queued_job(upload, upload_path, requested_language, requested_model)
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
        "processed_seconds", "eta_seconds", "preview", "error",
    )
    return {"id": batch_id, "jobs": [
        {**{field: job[field] for field in fields},
         "has_partial_text": job["status"] == "cancelled" and job_has_result(job)}
        for job in members
    ]}


@app.post("/api/jobs")
def create_job():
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
    batch_id = uuid.uuid4().hex
    try:
        members = queue_uploads(request.files.getlist("files"), batch_id)
    except ValueError as exc:
        return jsonify(error=str(exc)), 400
    with jobs_lock:
        if PRODUCT_HOME:
            remember_view(batch=batch_id)
        return jsonify(batch_response(batch_id, members)), 202


@app.get("/api/batches/<batch_id>")
def get_batch(batch_id: str):
    with jobs_lock:
        members = [job for job in jobs.values() if job.get("batch_id") == batch_id]
        if not members:
            abort(404)
        members.sort(key=lambda job: job["batch_index"])
        return jsonify(batch_response(batch_id, members))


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
        product_mutex = create_mutex(None, False, "Local\\WhisperLocalProductRunning")
        server = create_server(app, sockets=[bind_product_socket(7861)], **options)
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
