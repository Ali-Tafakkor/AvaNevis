"""Local resource settings, fault reports, and isolated inference processes."""
from __future__ import annotations

import base64
import ctypes
import errno
import json
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import traceback
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit


MIB = 1024 * 1024
LIVE_CHUNK_BYTES = 4 * 16000 * 2
LIVE_MAX_BYTES = 2 * 60 * 60 * 16000 * 2
FEEDBACK_MAX_LENGTH = 500
GRAPHICS_REPORT_PREFIX = "gpu-diagnostic:"
SHENAVA_MODEL_KEY = "shenava-koochik"
MODELS = {"nava-ct2", "givia-persian-turbo", SHENAVA_MODEL_KEY}
FAULTS = {
    "worker_exit", "engine_exit", "interrupted", "desktop_error", "webview_error",
    "low_memory", "disk_full", "media_error", "model_error", "gpu_error",
    "slow_operation", "unexpected_error", "manual_report",
}
PHASES = {"startup", "load", "decode", "transcribe", "setup", "request", "desktop", "benchmark"}
REPORT_SOURCES = {"app.py", "runtime_support.py", "inference_worker.py", "model_setup.py",
                  "product_start.py", "transcribe.py", "audio.py", "vad.py", "feature_extractor.py"}
GRAPHICS_STAGES = {"probe", "load", "inference", "cleanup", "compare"}
GRAPHICS_REASONS = {
    "no_cuda_device", "unsupported_cuda", "cuda_driver", "cuda_libraries", "gpu_memory",
    "cuda_kernel", "cuda_error", "worker_exit", "slow_operation", "low_memory", "model_error",
    "disk_full", "unexpected_error",
}
GRAPHICS_COMPUTE_TYPES = {"int8_float16", "float16", "int8_float32"}
GRAPHICS_NUMBERS = ("vram_available_mib", "vram_total_mib", "cuda_ms", "cpu_ms")
GRAPHICS_TEXT = {"name": r"(?:NVIDIA|GeForce|Quadro|Tesla) [A-Za-z0-9 ._+()/-]{1,72}",
                 "driver_version": r"[0-9]{1,4}(?:\.[0-9]{1,4}){1,3}"}
CONFIG_LOCK = threading.RLock()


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


def resources(root: Path) -> dict:
    values = {"logical_cpus": os.process_cpu_count() or 1}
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


def fault_code(error: Exception, phase: str, device: str) -> str:
    message = str(error).lower()
    if isinstance(error, OSError) and (error.errno == errno.ENOSPC or getattr(error, "winerror", 0) == 112):
        return "disk_full"
    if isinstance(error, MemoryError) or any(token in message for token in (
        "mkl_malloc", "bad_alloc", "out of memory", "failed to allocate", "paging file is too small",
    )):
        return "gpu_error" if device == "cuda" and "cuda" in message else "low_memory"
    if device == "cuda" and any(token in message for token in ("cuda", "cudnn", "cublas")):
        return "gpu_error"
    if phase == "decode" or type(error).__module__.startswith("av."):
        return "media_error"
    return "model_error" if phase in {"load", "setup"} else "unexpected_error"


def fault_location(error: Exception) -> dict:
    for frame in reversed(traceback.extract_tb(error.__traceback__)):
        name = Path(frame.filename).name
        if name in REPORT_SOURCES:
            return {"source": name, "line": frame.lineno}
    return {}


def graphics_diagnostic(values: dict) -> dict:
    result = {}
    for key, allowed in (
        ("stage", GRAPHICS_STAGES), ("reason", GRAPHICS_REASONS), ("compute_type", GRAPHICS_COMPUTE_TYPES),
        ("status", {"running", "ready", "unavailable", "failed", "completed"}),
    ):
        value = values.get(key)
        if isinstance(value, str) and value in allowed:
            result[key] = value
    for key, pattern in GRAPHICS_TEXT.items():
        value = values.get(key)
        if isinstance(value, str) and re.fullmatch(pattern, value):
            result[key] = value
    for key in GRAPHICS_NUMBERS:
        value = values.get(key)
        if type(value) is int and 0 <= value <= 100_000_000:
            result[key] = value
    return result


class Reports:
    def __init__(self, root: Path, base: Path, version: str) -> None:
        self.root = root
        self.folder = root / "diagnostics"
        self.pending = self.folder / "pending"
        self.version = re.sub(r"[^0-9.]", "", version)[:24] or "0"
        self.endpoint = report_endpoint(base)
        self.lock = threading.RLock()

    def record(self, code: str, phase: str, context: dict | None = None, exit_code: int | None = None) -> dict | None:
        try:
            context = context or {}
            values = resources(self.root)
            with self.lock:
                files = sorted(self.pending.glob("*.json"), key=lambda path: path.stat().st_mtime, reverse=True)
                model = context.get("model")
                device = context.get("device")
                graphics = context.get("graphics")
                graphics = graphics_diagnostic(graphics) if isinstance(graphics, dict) else {}
                if code != "manual_report" and files and time.time() - files[0].stat().st_mtime < 45:
                    last = read_json(files[0])
                    if (last.get("code"), last.get("phase"), last.get("model"), last.get("device"),
                        last.get("graphics")) == (code, phase, model, device, graphics or None):
                        return
                report_id = uuid.uuid4().hex
                report = {
                    "schema": 1, "id": report_id, "version": self.version,
                    "at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                    "code": code if code in FAULTS else "unexpected_error",
                    "phase": phase if phase in PHASES else "request",
                    **values,
                }
                if model in MODELS:
                    report["model"] = model
                if device in {"cpu", "cuda"}:
                    report["device"] = device
                if graphics:
                    report["graphics"] = graphics
                if context.get("source") in REPORT_SOURCES:
                    report["source"] = context["source"]
                for key in ("threads", "duration_seconds", "processed_seconds", "min_available_mib", "line"):
                    value = context.get(key)
                    if type(value) is int and 0 <= value <= 100_000_000:
                        report[key] = value
                if exit_code is not None:
                    report["exit_code"] = f"{exit_code & 0xffffffff:08X}"
                write_json(self.pending / f"{report_id}.json", report)
                for expired in files[14:]:
                    expired.unlink(missing_ok=True)
                return report
        except OSError:
            # Reporting must never turn an I/O failure into an engine failure.
            pass

    def get(self, report_id: str) -> dict:
        if not re.fullmatch(r"[0-9a-f]{32}", report_id):
            return {}
        return read_json(self.pending / f"{report_id}.json")

    def oldest(self) -> dict:
        self.import_native_faults()
        try:
            for path in sorted(self.pending.glob("*.json"), key=lambda item: item.stat().st_mtime):
                if report := self.get(path.stem):
                    return report
        except OSError:
            pass
        return {}

    def discard(self, report_id: str) -> None:
        (self.pending / f"{report_id}.json").unlink(missing_ok=True)

    def import_native_faults(self) -> None:
        try:
            for path in self.folder.glob("native-*.txt"):
                code = path.read_text(encoding="utf-8-sig")[:48].strip()
                if code in {"desktop_error", "webview_error"}:
                    self.record(code, "desktop")
                path.unlink(missing_ok=True)
        except OSError:
            pass

    def deliver(self, report: dict) -> bool:
        if not self.endpoint:
            return False
        import httpx

        try:
            response = httpx.post(self.endpoint, json=report, timeout=8.0, follow_redirects=False)
            if response.status_code == 400 and isinstance(report.get("graphics"), dict):
                # Older intake deployments accept the same approved data in the feedback envelope.
                details = {key: report[key] for key in (
                    "code", "phase", "model", "device", "threads", "source", "line", "exit_code", "graphics",
                ) if key in report}
                message = GRAPHICS_REPORT_PREFIX + json.dumps(details, ensure_ascii=False, separators=(",", ":"))
                if len(message) > FEEDBACK_MAX_LENGTH:
                    details.pop("source", None)
                    details.pop("line", None)
                    message = GRAPHICS_REPORT_PREFIX + json.dumps(details, ensure_ascii=False, separators=(",", ":"))
                if len(message) > FEEDBACK_MAX_LENGTH:
                    return False
                envelope = {key: report[key] for key in ("schema", "id", "version", "at")}
                response = httpx.post(self.endpoint, json={
                    **envelope, "code": "feedback", "phase": "request", "message": message,
                }, timeout=8.0, follow_redirects=False)
            return response.status_code in (200, 201, 202) and response.json().get("id") == report["id"]
        except (httpx.HTTPError, ValueError, AttributeError):
            return False

    def send_feedback(self, report_id: str, message: str) -> bool:
        return self.deliver({
            "schema": 1, "id": report_id, "version": self.version,
            "at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "code": "feedback", "phase": "request", "message": message,
        })

    def send(self, report_id: str) -> bool:
        with self.lock:
            report = self.get(report_id)
            if not report or not self.deliver(report):
                return False
            self.discard(report_id)
            return True


def settings(root: Path) -> dict:
    config = read_json(root / "performance.json")
    threads = config.get("threads", 0)
    return {"threads": threads if type(threads) is int and threads >= 0 else 0,
            "gpu": config.get("gpu") is True}


def effective_threads(root: Path, system: dict | None = None, configured: int | None = None) -> int:
    system = system or resources(root)
    override = os.environ.get("WHISPER_CPU_THREADS", "")
    chosen = settings(root)["threads"] if configured is None else configured
    if re.fullmatch(r"[0-9]{1,2}", override) and int(override):
        return min(int(override), system["logical_cpus"])
    return min(chosen or recommendation(system), thread_limit(system))


def child_command(module: str) -> list[str]:
    runtime = Path(sys.executable)
    console = runtime.with_name("python.exe")
    return [str(console if console.is_file() else runtime), "-B", "-u", "-X", "faulthandler", "-m", module]


class WorkerFailure(Exception):
    def __init__(self, code: str, phase: str, exit_code: int | None = None, location: dict | None = None,
                 *, reason: str | None = None) -> None:
        super().__init__(code)
        self.code = code
        self.phase = phase
        self.exit_code = exit_code
        self.location = location or {}
        self.reason = reason


class LiveAudio:
    def __init__(self) -> None:
        self.packets: queue.Queue[bytes] = queue.Queue(maxsize=8)
        self.next_index = 0
        self.received = 0
        self.last_seen = time.monotonic()
        self.finished = threading.Event()
        self.discard = False


def worker_events(payload: dict, stop: threading.Event, on_wait=None, timeout: int = 600, *, live: LiveAudio | None = None):
    """Read a bounded event stream, killing a worker that fails or stops responding."""
    events: queue.Queue = queue.Queue(maxsize=128)
    abandon = threading.Event()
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
                if event.get("kind") == "phase":
                    phase = event["phase"]
                if event.get("kind") == "error":
                    raise WorkerFailure(event["code"], phase, location=event.get("location"), reason=event.get("reason"))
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
