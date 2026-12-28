"""Local resource settings, fault reports, and isolated inference processes."""
from __future__ import annotations

import base64
import contextlib
import ctypes
import errno
import json
import logging
import logging.handlers
import os
import queue
import re
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
import traceback
import uuid
from datetime import datetime, timezone
from functools import lru_cache
from pathlib import Path
from urllib.parse import urlsplit

import support_diagnostics as diagnostics

MIB = 1024 * 1024
LIVE_CHUNK_BYTES = 4 * 16000 * 2
LIVE_MAX_BYTES = 2 * 60 * 60 * 16000 * 2
FEEDBACK_MAX_LENGTH = 500
SHENAVA_MODEL_KEY = "shenava-koochik"
SHENAVA_RIZEH_PACKAGE = "shenava-rizeh-v1.6"
TINYASR_MODEL_KEY = "tinyasr-en-fa"
TINYASR_PERSIAN_PACKAGE = "tinyasr-fa"
TINYASR_ARABIC_PACKAGE = "tinyasr-ar"
GIVIA_MODEL_KEY = "givia-persian-turbo"
GIVIA_V5_PACKAGE = "givia-v5"
TARANEH_MODEL_KEY = "taraneh"
NEMOTRON_MODEL_KEY = "nemotron"
LOMBALO_MODEL_KEY = "lombalo"
LIVE_MODELS = (SHENAVA_MODEL_KEY, NEMOTRON_MODEL_KEY, TINYASR_MODEL_KEY)
TINYASR_LIVE_PACKAGES = {TINYASR_MODEL_KEY, TINYASR_PERSIAN_PACKAGE, SHENAVA_RIZEH_PACKAGE}
TINYASR_MODELS = TINYASR_LIVE_PACKAGES | {LOMBALO_MODEL_KEY}
UNPACKED_TINYASR_PACKAGES = {LOMBALO_MODEL_KEY, SHENAVA_RIZEH_PACKAGE}
TINYASR_RUNTIME = Path(__file__).resolve().parent / "tinyasr-runtime"
NATIVE_TINYASR_LIBRARY = {"linux": "libtinyasr.so", "darwin": "libtinyasr.dylib"}.get(sys.platform, "tinyasr.dll")
# Only automatic selection is exposed to users. Accept old API values during
# upgrades, but never let them force either an accelerator or a new setting.
COMPUTE_MODES = ("auto",)
LEGACY_COMPUTE_MODES = ("gpu", "cpu")
WAVE_MODES = ("auto", "off")
# Keep schema-1 reports compatible with the deployed intake's model allowlist.
REPORT_MODELS = {"nava-ct2", GIVIA_MODEL_KEY, SHENAVA_MODEL_KEY}
MODELS = REPORT_MODELS | TINYASR_MODELS | {TARANEH_MODEL_KEY, NEMOTRON_MODEL_KEY}
FAULTS = {
    "worker_exit", "engine_exit", "interrupted", "desktop_error", "webview_error",
    "low_memory", "disk_full", "media_error", "model_error", "gpu_error",
    "slow_operation", "unexpected_error", "manual_report",
}
PHASES = {"startup", "load", "decode", "transcribe", "setup", "request", "desktop", "benchmark"}
REPORT_SOURCES = {"app.py", "runtime_support.py", "inference_worker.py", "model_setup.py",
                  "product_start.py", "transcribe.py", "audio.py", "vad.py", "feature_extractor.py"}


def write_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
    try:
        with temporary.open("w", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=False, separators=(",", ":"))
            stream.flush()
            os.fsync(stream.fileno())
        # The monitoring process or antivirus can briefly hold a file open on Windows.
        for attempt in range(5):
            try:
                temporary.replace(path)
                break
            except PermissionError:
                if attempt == 4:
                    raise
                time.sleep(0.03)
    finally:
        temporary.unlink(missing_ok=True)


def read_json(path: Path) -> dict:
    try:
        with path.open(encoding="utf-8") as stream:
            value = json.loads(stream.read(32768))
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


@lru_cache(maxsize=1)
def macos_memory_size() -> int:
    return int(subprocess.check_output(["/usr/sbin/sysctl", "-n", "hw.memsize"], timeout=2))


def resources(root: Path) -> dict:
    values = {"logical_cpus": getattr(os, "process_cpu_count", os.cpu_count)() or 1}
    if os.name == "nt":
        class Memory(ctypes.Structure):
            _fields_ = [("size", ctypes.c_ulong), ("load", ctypes.c_ulong)] + [
                (key, ctypes.c_ulonglong) for key in (
                    "total", "available", "commit_limit", "commit_available",
                    "virtual_total", "virtual_available", "extended_available",
                )
            ]

        memory = Memory()
        memory.size = ctypes.sizeof(memory)
        if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)):
            values.update(ram_mib=memory.total // MIB, available_mib=memory.available // MIB,
                          commit_available_mib=memory.commit_available // MIB)
        values["windows_build"] = sys.getwindowsversion().build
    elif sys.platform == "linux":
        try:
            with Path("/proc/meminfo").open(encoding="ascii") as source:
                memory = {key: int(kib) // 1024 for key, kib in
                          re.findall(r"^(MemTotal|MemAvailable):\s+(\d+)\s+kB", source.read(), re.MULTILINE)}
            values.update(ram_mib=memory["MemTotal"], available_mib=memory["MemAvailable"])
        except (OSError, KeyError, ValueError):
            pass
    elif sys.platform == "darwin":
        try:
            total = macos_memory_size()
            values["ram_mib"] = total // MIB
            stats = subprocess.check_output(["/usr/bin/vm_stat"], text=True, timeout=2)
            page_size = re.search(r"page size of (\d+) bytes", stats)
            pages = re.findall(r"^Pages (?:free|inactive):\s+(\d+)\.", stats, re.MULTILINE)
            if page_size and len(pages) == 2:
                # Inactive pages can be reclaimed, so free pages alone understate available RAM.
                values["available_mib"] = min(total, int(page_size[1]) * sum(map(int, pages))) // MIB
        except (OSError, ValueError, subprocess.SubprocessError):
            pass
    try:
        values["disk_free_mib"] = shutil.disk_usage(root).free // MIB
    except OSError:
        pass
    return values


def recommendation(system: dict) -> int:
    count = system["logical_cpus"]
    limit = 2 if system.get("available_mib", 8192) < 1800 or system.get("ram_mib", 8192) < 7000 else 4
    if count >= 12 and system.get("available_mib", 0) >= 6500 and system.get("ram_mib", 0) >= 15000:
        limit = 6
    return max(1, min(limit, count // 2, thread_limit(system)))


def thread_limit(system: dict) -> int:
    count = system["logical_cpus"]
    cpu_limit = count - max(1, count // 8)
    memory_limit = max(2, system.get("ram_mib", 8192) // 1024)
    return max(1, min(cpu_limit, memory_limit))


def goya_limits(system: dict) -> dict[str, int]:
    ram = system.get("ram_mib", 8192)
    cpus = system["logical_cpus"]
    beam = 1 if cpus <= 2 else 2 if cpus <= 4 else 4 if cpus <= 8 or ram < 3072 else 8
    return {"threads": min(thread_limit(system), 16 if ram >= 3072 else 6), "beam": beam}


def goya_runtime_limits(system: dict, *, manual=False) -> dict[str, int]:
    limits = goya_limits(system)
    available = system.get("available_mib", 2048)
    available = min(available, system.get("commit_available_mib", available))
    if available < 768:
        return {"threads": 1, "beam": 1}
    if available < 1536:
        return {"threads": min(3, limits["threads"]), "beam": min(2, limits["beam"])}
    if not manual and available < 3072:
        return {"threads": min(6, limits["threads"]), "beam": min(4, limits["beam"])}
    return limits


def goya_profile(root: Path, system: dict, base=TINYASR_MODEL_KEY) -> dict:
    limits = goya_limits(system)
    automatic_limits = goya_runtime_limits(system)
    manual_limits = goya_runtime_limits(system, manual=True)
    saved = read_json(root / ("goya-persian-performance.json" if base == TINYASR_PERSIAN_PACKAGE else "goya-performance.json"))
    automatic = {"threads": min(4, automatic_limits["threads"], recommendation(system)),
                 "beam": max(1, automatic_limits["beam"] // 2)}
    if base == TINYASR_PERSIAN_PACKAGE:
        automatic["beam"] = min(4, automatic_limits["beam"])
    profile = {}
    for field, limit in limits.items():
        preference = saved.get(field)
        choice = min(preference, limit) if type(preference) is int and preference > 0 else 0
        effective = min(choice, manual_limits[field]) if choice else automatic[field]
        profile[field] = {"choice": choice, "limit": limit, "auto": automatic[field], "effective": effective}
    return profile


def report_endpoint(base: Path) -> str | None:
    raw = os.environ.get("WHISPER_REPORT_URL") or read_json(base / "support.json").get("report_url")
    if not isinstance(raw, str):
        return None
    try:
        parsed = urlsplit(raw)
        if parsed.scheme == "https" and parsed.hostname and not (
            parsed.username or parsed.password or parsed.query or parsed.fragment
        ):
            return raw
    except ValueError:
        pass
    return None


def fault_code(error: Exception, phase: str) -> str:
    message = str(error).lower()
    if isinstance(error, OSError) and (error.errno == errno.ENOSPC or getattr(error, "winerror", 0) == 112):
        return "disk_full"
    if isinstance(error, MemoryError) or any(token in message for token in (
        "mkl_malloc", "bad_alloc", "out of memory", "failed to allocate", "paging file is too small",
    )):
        return "low_memory"
    if phase == "decode" or type(error).__module__.startswith("av."):
        return "media_error"
    return "model_error" if phase in {"load", "setup"} else "unexpected_error"


def fault_location(error: Exception) -> dict:
    for frame in reversed(traceback.extract_tb(error.__traceback__)):
        name = Path(frame.filename).name
        if name in REPORT_SOURCES:
            return {"source": name, "line": frame.lineno}
    return {}


def desktop_error_summary(error: BaseException) -> str:
    """Keep enough information for triage without exception messages or paths."""
    location = fault_location(error)
    source = f" at {location['source']}:{location['line']}" if location else ""
    # Avoid arbitrary names from third-party exception classes.
    kind = next((base.__name__ for base in type(error).__mro__ if base.__module__ == "builtins"), "Exception")
    return kind + source


class DesktopLogFormatter(logging.Formatter):
    """Only log known events. Never expand request URLs, job names or dependency output."""
    events = {
        "AvaNevis listening on %s": "local server started",
        "Preferred localhost port %s unavailable; using a free port": "local port changed",
        "Could not save workspace": "workspace save failed",
        "Could not remove temporary upload %s": "temporary upload cleanup failed",
        "Could not restore job from %s": "job restore failed",
        "Model loading failed": "model load failed",
        "Job %s completed in %.2f seconds": "job completed",
        "Job %s failed": "job failed",
        "%s: %s failed (%s), trying the next backend": "backend fallback",
        "%s loaded using %s with %s CPU threads": "model loaded",
        "Unexpected transcription error": "transcription failed",
        "Diarization failed: phase=%s code=%s elapsed=%.3f": "diarization failed",
        "Unexpected error while processing queued job %s": "queue processing failed",
        "Could not save transcript to history for job %s": "history save failed",
        "Could not archive transcript for job %s": "archive failed",
        "Could not clean up rejected upload in %s": "rejected upload cleanup failed",
        "Could not save edited transcript for job %s": "transcript edit failed",
        "Could not save edited conversation for job %s": "conversation edit failed",
        "Transcript export failed": "export failed",
        "Could not discard partial model files": "model cleanup failed",
        "Could not stage model package": "model staging failed",
        "Model preparation failed from %s": "model preparation failed",
        "Could not remove invalid GitHub archive": "archive cleanup failed",
    }

    def format(self, record):
        source = record.filename if record.filename in REPORT_SOURCES else "dependency"
        event = self.events.get(record.msg, "event") if isinstance(record.msg, str) else "event"
        if event in {"model loaded", "backend fallback"} and isinstance(record.args, tuple) and len(record.args) >= 2:
            model, backend = record.args[:2]
            if model in MODELS and backend in {"cpu", "native", "cuda", "direct3d", "wasm"}:
                event += f" {model} {backend}"
        if record.exc_info and record.exc_info[1] is not None:
            event += " " + desktop_error_summary(record.exc_info[1])
        return f"{self.formatTime(record)} | {record.levelname} | {source}:{record.lineno} | {event}"


def configure_desktop_logging(folder: Path) -> None:
    handler = logging.handlers.RotatingFileHandler(
        folder / "server.log", maxBytes=1024 * 1024, backupCount=2, encoding="utf-8"
    )
    handler.setFormatter(DesktopLogFormatter())
    # Handler failures must not print a record's raw arguments to stderr.
    logging.raiseExceptions = False
    logging.basicConfig(level=logging.INFO, handlers=[handler], force=True)


class ReportRejected(Exception):
    """The inbox received the request and rejected the full report."""


class Reports:
    def __init__(self, root: Path, base: Path, version: str) -> None:
        self.root = root
        self.folder = root / "diagnostics"
        self.pending = self.folder / "pending"
        self.recovery = self.folder / "journal-recovery"
        self.version = re.sub(r"[^0-9.]", "", version)[:24] or "0"
        self.endpoint = report_endpoint(base)
        self.lock = threading.RLock()
        self.journal = diagnostics.ReportJournal(self.folder / "reports.sqlite3")
        self.connectivity = (0.0, False)
        self.desktop_platform = {"darwin": "macos", "linux": "linux", "win32": "windows"}.get(sys.platform)
        self.accepts_platform = False

    def remember(self, group, data):
        types = {"conversions": "conversion", "activity": "activity"}
        rule = diagnostics.SCHEMA["objects"]["details"][group]
        item = diagnostics.sanitize({"at": diagnostics.timestamp(), **data}, types[group])
        if item is None:
            return
        path = self.folder / "activity.json"
        try:
            with self.lock:
                journal = read_json(path)
                previous = diagnostics.sanitize(journal.get(group), rule) or []
                # Lifecycle events can repeat when a dialog retries the same action.
                if group == "activity" and previous and previous[0] == item:
                    return
                journal[group] = [item, *previous][:rule["max"]]
                write_json(path, journal)
        except OSError:
            pass

    def event(self, area, event, phase, *, archive=True, **fields):
        self.remember("activity", dict(area=area, event=event, phase=phase, **fields))
        if archive and event in {"failed", "interrupted"}:
            error = fields.get("error") or ("interrupted" if event == "interrupted" else "unexpected_error")
            self.record(error, phase, {**fields, "area": area}, prompt=area != "update")

    def report_details(self, *, hardware=False, include_active=True):
        details = read_json(self.folder / "activity.json")
        if include_active:
            active = read_json(self.folder / "active.json").get("diagnostic_conversion")
            if active:
                details["active_conversion"] = active
        # Freeze the platform with the report. Legacy receivers reject unknown
        # fields, and a pending report must never change after user review.
        if self.desktop_platform and (self.accepts_platform or not self.endpoint):
            details["desktop_platform"] = self.desktop_platform
        if hardware:
            details["machine"] = diagnostics.machine_details()
        return diagnostics.sanitize(details, "details")

    def record(self, code: str, phase: str, context: dict | None = None, exit_code: int | None = None,
               *, prompt=True, report_id=None, at=None) -> dict | None:
        try:
            context = context or {}
            values = resources(self.root)
            with self.lock:
                interrupted_run = context.get("diagnostic_conversion") if code in {"engine_exit", "interrupted"} else None
                if isinstance(interrupted_run, dict):
                    self.remember("conversions", {
                        **interrupted_run, "at": diagnostics.timestamp(),
                        "status": "interrupted", "error": code, "last_phase": phase,
                    })
                model = context.get("model")
                device = context.get("device")
                report = {
                    "schema": 1, "id": report_id or uuid.uuid4().hex, "version": self.version,
                    "at": at or diagnostics.timestamp(),
                    "code": code if code in FAULTS else "unexpected_error",
                    "phase": phase if phase in PHASES else "request",
                    **values,
                }
                details = self.report_details(hardware=code == "manual_report", include_active=not interrupted_run)
                if activity := diagnostics.sanitize(context.get("active_activity"), "activity"):
                    details["activity"] = [activity, *details.get("activity", [])][:18]
                if details:
                    report.update(schema=2, details=details)
                if isinstance(model, str) and model in REPORT_MODELS:
                    report["model"] = model
                if device in {"cpu", "cuda"}:
                    report["device"] = device
                if context.get("source") in REPORT_SOURCES:
                    report["source"] = context["source"]
                for key in ("threads", "duration_seconds", "processed_seconds", "min_available_mib", "line"):
                    value = context.get(key)
                    if type(value) is int and 0 <= value <= 100_000_000:
                        report[key] = value
                if exit_code is not None:
                    report["exit_code"] = f"{exit_code & 0xffffffff:08X}"
                fault = None if code == "manual_report" else self.fault_fact(
                    report, {**context, "code": code, "phase": phase})
                try:
                    self.journal.add(report, fault, prompt=prompt)
                except (OSError, sqlite3.Error):
                    write_json(self.recovery / f"{report['id']}.json",
                               {"report": report, "fault": fault, "prompt": prompt})
                return report
        except (OSError, sqlite3.Error):
            # Reporting must never turn an I/O failure into an engine failure.
            pass

    @staticmethod
    def fault_fact(report, context=None):
        source = {**report, **(context or {})}
        source.update(id=report["id"], at=report["at"], version=report["version"])
        if source.get("code") not in diagnostics.SCHEMA["enums"]["failure"]:
            source["code"] = "unexpected_error"
        if source.get("phase") not in diagnostics.SCHEMA["enums"]["phase"]:
            source["phase"] = "request"
        for seconds, millis in (("duration_seconds", "audio_ms"), ("processed_seconds", "processed_ms")):
            if millis not in source and type(source.get(seconds)) is int:
                source[millis] = source[seconds] * 1000
        return diagnostics.sanitize(source, "fault")

    def prepare(self, report_id: str, revision=None):
        if not re.fullmatch(r"[0-9a-f]{32}", report_id):
            return {}, None
        self.import_faults()
        return self.journal.prepare(report_id, revision)

    def import_faults(self):
        with self.lock:
            for path in self.recovery.glob("*.json"):
                try:
                    entry = read_json(path)
                    report = entry.get("report", {})
                    if not isinstance(report, dict) or report.get("id") != path.stem:
                        continue
                    self.journal.add(report, entry.get("fault"), prompt=entry.get("prompt") is True)
                    path.unlink(missing_ok=True)
                except (OSError, sqlite3.Error):
                    continue
            for path in self.pending.glob("*.json"):
                try:
                    report = read_json(path)
                    if report.get("id") != path.stem or report.get("code") not in FAULTS:
                        continue
                    if any(diagnostics.sanitize(report.get(key), rule) is None for key, rule in (
                        ("id", "report_id"), ("at", "timestamp"), ("version", "version"),
                    )):
                        continue
                    fault = None if report["code"] == "manual_report" else self.fault_fact(report)
                    safe = {key: report[key] for key in ("id", "version", "at", "code", "phase") if key in report}
                    safe["phase"] = safe.get("phase") if safe.get("phase") in PHASES else "request"
                    for key in ("logical_cpus", "ram_mib", "available_mib", "commit_available_mib",
                                "disk_free_mib", "windows_build", "threads", "duration_seconds",
                                "processed_seconds", "min_available_mib", "line"):
                        if type(report.get(key)) is int and 0 <= report[key] <= 100_000_000:
                            safe[key] = report[key]
                    for key, values in (("model", REPORT_MODELS), ("device", {"cpu", "cuda"}), ("source", REPORT_SOURCES)):
                        if isinstance(report.get(key), str) and report[key] in values:
                            safe[key] = report[key]
                    if diagnostics.sanitize(report.get("exit_code"), "hex_code"):
                        safe["exit_code"] = report["exit_code"]
                    if details := diagnostics.sanitize(report.get("details"), "details"):
                        safe["details"] = details
                    self.journal.add(safe, fault)
                    path.unlink(missing_ok=True)
                except (OSError, sqlite3.Error):
                    continue
            self.import_native_faults()

    def import_native_faults(self) -> None:
        try:
            for path in self.folder.glob("native-*.txt"):
                code = path.read_text(encoding="utf-8-sig")[:48].strip()
                report_id = path.stem.removeprefix("native-")
                if code in {"desktop_error", "webview_error"} and re.fullmatch(r"[0-9a-f]{32}", report_id):
                    at = datetime.fromtimestamp(path.stat().st_mtime, timezone.utc).isoformat(timespec="seconds")
                    if self.record(code, "desktop", report_id=report_id, at=at):
                        path.unlink(missing_ok=True)
        except OSError:
            pass

    @staticmethod
    def eligible_size(report):
        return len(json.dumps(report, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) <= diagnostics.REPORT_LIMIT

    def online(self, *, refresh=False):
        if not self.endpoint:
            return False
        until, available = self.connectivity
        if not refresh and time.monotonic() < until:
            return available
        import httpx

        available = False
        accepts_platform = False
        try:
            endpoint = urlsplit(self.endpoint)
            response = httpx.get(f"{endpoint.scheme}://{endpoint.netloc}/v1/capabilities",
                                 timeout=3.0, follow_redirects=False)
            capabilities = response.json() if response.status_code == 200 else {}
            available = 3 in capabilities.get("report_schemas", ())
            accepts_platform = available and capabilities.get("desktop_platform") is True
        except (httpx.HTTPError, ValueError, TypeError, AttributeError):
            pass
        self.accepts_platform = accepts_platform
        self.connectivity = (time.monotonic() + (30 if available else 12), available)
        return available

    def deliver(self, report: dict) -> bool:
        if not self.endpoint:
            return False
        import httpx

        try:
            response = httpx.post(self.endpoint, json=report, timeout=8.0, follow_redirects=False)
            if report.get("schema") in {2, 3} and response.status_code in {400, 413}:
                raise ReportRejected()
            return response.status_code in (200, 201, 202) and response.json().get("id") == report["id"]
        except (httpx.HTTPError, ValueError, AttributeError):
            if report.get("schema") == 3:
                self.connectivity = (time.monotonic() + 12, False)
            return False

    def send_feedback(self, report_id: str, message: str) -> bool:
        return self.deliver({
            "schema": 1, "id": report_id, "version": self.version,
            "at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "code": "feedback", "phase": "request", "message": message,
        })



def configured_threads(root: Path, system: dict) -> int:
    value = read_json(root / "performance.json").get("threads")
    return min(value, thread_limit(system)) if type(value) is int and value > 0 else 0


def effective_threads(root: Path, system: dict | None = None) -> int:
    system = system or resources(root)
    if chosen := configured_threads(root, system):
        return chosen
    override = os.environ.get("WHISPER_CPU_THREADS", "")
    if re.fullmatch(r"[0-9]{1,2}", override) and int(override):
        return min(int(override), system["logical_cpus"])
    return recommendation(system)


def compute_mode(root: Path) -> str:
    # Old profiles can keep their other performance settings. The old compute
    # choice is intentionally ignored so even a saved GPU preference is safe.
    return "auto"


def wave_mode(root: Path) -> str:
    mode = read_json(root / "performance.json").get("wave")
    return mode if mode in WAVE_MODES else "auto"


def has_gpu_package() -> bool:
    return (os.name == "nt" and (TINYASR_RUNTIME / NATIVE_TINYASR_LIBRARY).is_file()
            and (TINYASR_RUNTIME / "projection.cso").is_file())


def has_nvidia_driver() -> bool:
    windows = os.environ.get("SystemRoot")
    return os.name == "nt" and bool(windows) and (Path(windows) / "System32" / "nvcuda.dll").is_file()


def tinyasr_events(payload, stop, on_wait, mode, *, live=None):
    """Try compatible backends without replaying audio already consumed from a microphone."""
    backends = []
    # The full-context accelerator is eligible for files only, and always has
    # to pass the automatic CPU comparison. A legacy GPU request is auto too.
    # Live previews and models restricted to CPU never try a GPU backend.
    if mode in ("auto", "gpu") and live is None and has_gpu_package():
        if has_nvidia_driver() and (TINYASR_RUNTIME / "projection.ptx").is_file():
            backends.append("cuda")
        backends.append("direct3d")
    if (TINYASR_RUNTIME / NATIVE_TINYASR_LIBRARY).is_file():
        backends.append("native")
    backends.append("wasm")
    for backend in backends:
        if stop.is_set():
            return
        yield {"kind": "backend", "backend": backend}
        loaded = False
        try:
            with contextlib.closing(worker_events(
                {**payload, "backend": backend, "automatic": backend in {"cuda", "direct3d"}}, stop, on_wait,
                timeout=60 if backend in {"cuda", "direct3d"} else 600,
                **({"live": live} if live is not None else {}),
            )) as events:
                for event in events:
                    loaded |= event["kind"] == "loaded"
                    yield event
            return
        except WorkerFailure as error:
            if ((live is not None and loaded) or backend == "wasm"
                    or error.code in {"media_error", "disk_full"} or stop.is_set()):
                raise
            yield {"kind": "fallback", "backend": backend, "code": error.code, "phase": error.phase,
                   "exit_code": error.exit_code, "location": error.location}


def child_command(module: str) -> list[str]:
    runtime = Path(sys.executable)
    console = runtime.with_name("python.exe")
    return [str(console if console.is_file() else runtime), "-B", "-u", "-X", "faulthandler", "-m", module]


class WorkerFailure(Exception):
    def __init__(self, code: str, phase: str, exit_code: int | None = None, location: dict | None = None) -> None:
        super().__init__(code)
        self.code = code
        self.phase = phase
        self.exit_code = exit_code
        self.location = location or {}


class LiveAudio:
    def __init__(self, *, buffer_before_load: bool = False) -> None:
        self.buffer_before_load = buffer_before_load
        self.packets: queue.Queue[bytes] = queue.Queue(maxsize=48 if buffer_before_load else 8)
        self.next_index = 0
        self.received = 0
        self.last_seen = time.monotonic()
        self.finished = threading.Event()
        self.discard = False
        self.preview = None


def worker_events(payload: dict, stop: threading.Event, on_wait=None, timeout: int = 600, *, live: LiveAudio | None = None):
    """Read a bounded event stream, killing a worker that fails or stops responding."""
    events: queue.Queue = queue.Queue(maxsize=128)
    abandon = threading.Event()
    model_loaded = threading.Event()
    environment = {key: value for key, value in os.environ.items() if key != "WHISPER_LAUNCH_TOKEN"}
    environment.update(AVANEVIS_PARENT_PID=str(os.getpid()), OMP_WAIT_POLICY="PASSIVE")
    with subprocess.Popen(
        child_command("inference_worker"), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL, encoding="utf-8", errors="replace",
        env=environment, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        cwd=Path(__file__).resolve().parent,
    ) as process:
        def forward() -> None:
            for line in iter(process.stdout.readline, ""):
                while not abandon.is_set():
                    try:
                        events.put(line, timeout=0.2)
                        break
                    except queue.Full:
                        pass
                if abandon.is_set():
                    return

        reader = threading.Thread(target=forward, daemon=True)
        reader.start()

        def feed() -> None:
            try:
                process.stdin.write(json.dumps(payload) + "\n")
                process.stdin.flush()
                if live is not None:
                    # Preserve buffered audio if this backend fails before it can read it.
                    while not model_loaded.wait(0.1):
                        if abandon.is_set() or stop.is_set():
                            return
                    heartbeat = time.monotonic()
                    while not abandon.is_set() and not stop.is_set():
                        try:
                            packet = live.packets.get(timeout=0.25)
                        except queue.Empty:
                            now = time.monotonic()
                            if live.finished.is_set() or now - live.last_seen >= 60:
                                break
                            if now - heartbeat >= 5:
                                process.stdin.write("\n")
                                process.stdin.flush()
                                heartbeat = now
                        else:
                            process.stdin.write(base64.b64encode(packet).decode("ascii") + "\n")
                            process.stdin.flush()
            except (BrokenPipeError, OSError):
                pass
            finally:
                try:
                    process.stdin.close()
                except OSError:
                    pass

        writer = None
        if live is None:
            feed()
        else:
            writer = threading.Thread(target=feed, daemon=True)
            writer.start()
        try:
            phase = "load"
            latest = time.monotonic()
            while not stop.is_set():
                try:
                    line = events.get(timeout=0.25)
                except queue.Empty:
                    if not reader.is_alive():
                        raise WorkerFailure("worker_exit", phase, process.wait(timeout=5))
                    waited = time.monotonic() - latest
                    if on_wait:
                        on_wait(phase, waited)
                    if waited >= timeout:
                        raise WorkerFailure("slow_operation", phase)
                    continue
                try:
                    event = json.loads(line)
                except ValueError:
                    continue
                if not isinstance(event, dict):
                    continue
                latest = time.monotonic()
                if event.get("kind") == "loaded":
                    model_loaded.set()
                if event.get("kind") == "phase":
                    phase = event["phase"]
                if event.get("kind") == "error":
                    raise WorkerFailure(event["code"], phase, location=event.get("location"))
                yield event
                if event.get("kind") == "done":
                    # Failure during native cleanup is still a failed worker run.
                    try:
                        exit_code = process.wait(timeout=15)
                    except subprocess.TimeoutExpired as error:
                        raise WorkerFailure("slow_operation", phase) from error
                    if exit_code:
                        raise WorkerFailure("worker_exit", phase, exit_code)
                    return
        finally:
            abandon.set()
            if process.poll() is None:
                process.kill()
            process.wait()
            reader.join(timeout=2)
            if writer is not None:
                writer.join(timeout=2)
