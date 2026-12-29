"""Build bounded technical reports from explicitly allowed fields."""

import ctypes
import json
import os
import re
import sqlite3
import subprocess
import sys
import time
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path


SCHEMA = json.loads((Path(__file__).resolve().parent / "support" / "diagnostics-schema.json").read_text(encoding="utf-8"))
PATTERNS = {
    "hardware_name": r"[A-Za-z0-9][A-Za-z0-9 .&+()_\-]{0,95}",
    "timestamp": r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\+00:00",
    "hex_code": r"[A-F0-9]{8}",
    "report_id": r"[a-f0-9]{32}",
    "version": r"[0-9.]{1,24}",
}

REPORT_LIMIT = 512 * 1024


def microphone_condition(fault):
    """Return a known device or permission state already explained by the recorder."""
    if (isinstance(fault, dict) and fault.get("area") == "microphone"
            and fault.get("phase") in ("permission", "capture")
            and fault.get("code") in ("permission_denied", "device_busy", "device_missing", "unsupported")):
        return fault["code"]
    return None


class ReportJournal:
    """Keep immutable error facts and review state in the same local transaction."""

    def __init__(self, path):
        self.path = path

    @contextmanager
    def connect(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        database = sqlite3.connect(self.path, timeout=4)
        try:
            with database:
                database.execute(
                    """CREATE TABLE IF NOT EXISTS reports (
                       seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE,
                       body TEXT NOT NULL, fault TEXT, prompt INTEGER NOT NULL,
                       offered INTEGER NOT NULL DEFAULT 0, pending INTEGER NOT NULL DEFAULT 1
                    )"""
                )
                database.execute("CREATE INDEX IF NOT EXISTS reports_pending ON reports(pending, seq)")
                yield database
        finally:
            database.close()

    def add(self, report, fault, *, prompt=True):
        # Keep the detail available for manual review and export. Declining
        # microphone access is an ordinary choice, including during setup.
        prompt = bool(fault and prompt and not microphone_condition(fault))
        with self.connect() as database:
            database.execute(
                "INSERT INTO reports(id, body, fault, prompt) VALUES (?, ?, ?, ?) ON CONFLICT(id) DO NOTHING",
                (report["id"], json.dumps(report), json.dumps(fault) if fault is not None else None, prompt),
            )

    def summary(self, limit=30, before=None):
        with self.connect() as database:
            rows = database.execute(
                "SELECT seq, body, fault FROM reports WHERE pending=1 AND (? IS NULL OR seq < ?) ORDER BY seq DESC LIMIT ?",
                (before, before, limit + 1),
            ).fetchall()
            # Pending rows from older versions may still have prompt=1.
            alerts = database.execute(
                "SELECT id, fault FROM reports WHERE pending=1 AND prompt=1 AND offered=0 ORDER BY seq DESC"
            )
            candidate = next((key for key, fault in alerts
                              if not microphone_condition(json.loads(fault) if fault else None)), None)
            count = database.execute("SELECT COUNT(*) FROM reports WHERE pending=1").fetchone()[0]
        fields = ("id", "at", "code", "phase", "version")
        items = []
        for _, body, fault in rows[:limit]:
            report = json.loads(body)
            item = {field: report[field] for field in fields}
            if condition := microphone_condition(json.loads(fault) if fault else None):
                item["microphone"] = condition
            items.append(item)
        return items, rows[limit - 1][0] if len(rows) > limit else None, candidate, count

    def prepare(self, report_id, revision=None):
        with self.connect() as database:
            database.execute("BEGIN")
            row = database.execute("SELECT seq, body FROM reports WHERE id=? AND pending=1", (report_id,)).fetchone()
            if not row:
                return {}, None
            maximum = database.execute("SELECT MAX(seq) FROM reports").fetchone()[0]
            cursor = maximum if revision is None else revision
            if not row[0] <= cursor <= maximum:
                return {}, None
            faults = [json.loads(fault) for (fault,) in database.execute(
                "SELECT fault FROM reports WHERE fault IS NOT NULL AND seq<=? ORDER BY seq DESC", (cursor,)
            )]
        report = json.loads(row[1])
        submission_id = uuid.uuid5(uuid.UUID(hex=report_id), str(cursor)).hex
        report.update(schema=3, id=submission_id, errors=faults, details=report.get("details", {}))
        return report, cursor

    def mark_offered(self, report_id, revision):
        with self.connect() as database:
            database.execute(
                "UPDATE reports SET offered=1 WHERE seq<=? AND fault IS NOT NULL "
                "AND EXISTS (SELECT 1 FROM reports WHERE id=? AND seq<=?)",
                (revision, report_id, revision),
            )

    def resolve(self, report_id, revision):
        with self.connect() as database:
            database.execute(
                "UPDATE reports SET pending=0 WHERE id=? OR (fault IS NOT NULL AND seq<=?)", (report_id, revision)
            )


def timestamp():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class ConversionTrace:
    """Track processing phases independently of the transcript and its files."""

    def __init__(self, **settings):
        self.settings = {"at": timestamp(), **settings}
        self.start = time.monotonic_ns()
        self.attempts = []
        self.attempt = None

    def start_attempt(self, backend):
        now = time.monotonic_ns()
        self.attempt = dict(backend=backend, status="running", last_phase="load")
        self.attempt_start = self.phase_start = now
        self.attempts.append(self.attempt)

    def change_phase(self, phase):
        if self.attempt and self.attempt["last_phase"] != phase:
            now = time.monotonic_ns()
            self.attempt.update(self.phase_timing(now), last_phase=phase)
            self.phase_start = now

    def phase_timing(self, now):
        field = f'{self.attempt["last_phase"]}_ms'
        if field in {"load_ms", "decode_ms", "transcribe_ms"}:
            return {field: self.attempt.get(field, 0) + (now - self.phase_start) // 1_000_000}
        return {}

    def finish_attempt(self, status, *, failure=None, location=None, exit_code=None):
        if self.attempt:
            now = time.monotonic_ns()
            self.attempt.update(self.phase_timing(now), status=status, elapsed_ms=(now - self.attempt_start) // 1_000_000)
            if failure:
                self.attempt.update(error=failure)
            if location:
                self.attempt.update({key: location[key] for key in ("driver_code", "gpu_reason") if key in location})
            if exit_code is not None:
                self.attempt["exit_code"] = f"{exit_code & 0xFFFFFFFF:08X}"
            self.attempt = None

    def metrics(self, **fields):
        if self.attempt:
            self.attempt.update(fields)

    def snapshot(self, status, **measurements):
        now = time.monotonic_ns()
        attempts = self.attempts.copy()
        if self.attempt:
            attempts[-1] = {
                **self.attempt, **self.phase_timing(now), "elapsed_ms": (now - self.attempt_start) // 1_000_000,
            }
        return sanitize({**self.settings, **measurements, "status": status, "attempts": attempts,
                         "elapsed_ms": (now - self.start) // 1_000_000}, "conversion")


def sanitize(value, rule):
    if isinstance(rule, dict):
        if not isinstance(value, list):
            return None
        return [item for entry in value[:rule["max"]] if (item := sanitize(entry, rule["items"])) is not None]
    if rule in SCHEMA["objects"]:
        if not isinstance(value, dict):
            return None
        result = {
            key: checked for key, field in SCHEMA["objects"][rule].items()
            if (checked := sanitize(value.get(key), field)) is not None
        }
        return result if all(key in result for key in SCHEMA["required"].get(rule, ())) else None
    if rule == "number":
        return value if type(value) is int and 0 <= value <= 2_147_483_647 else None
    if rule in PATTERNS:
        return value if isinstance(value, str) and re.fullmatch(PATTERNS[rule], value) else None
    return value if value in SCHEMA["enums"][rule] else None


def machine_details():
    info = {}
    if os.name == "nt":
        import winreg
        try:
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as key:
                info["cpu_name"] = winreg.QueryValueEx(key, "ProcessorNameString")[0].strip()
        except OSError:
            pass
        from d3d_projection import hardware_adapters, release
        try:
            adapters = hardware_adapters()
        except (OSError, RuntimeError):
            adapters = []
        try:
            info["adapters"] = [
                {"name": data.name, "vendor": data.vendor, "vram_mib": data.vram // (1024 * 1024),
                 "shared_mib": data.shared_ram // (1024 * 1024)}
                for _, data in adapters[:4]
            ]
        finally:
            for pointer, _ in adapters:
                release(pointer)
    elif sys.platform == "darwin":
        try:
            brand = subprocess.check_output(
                ["/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string"], text=True, timeout=2)
            # Intel's brand string includes an @ before the clock speed. Keep the report's shared allowlist.
            info["cpu_name"] = " ".join(re.sub(r"[^A-Za-z0-9 .&+()_\-]", " ", brand).split())[:96]
        except (OSError, subprocess.SubprocessError):
            pass
    return sanitize(info, "machine")


def peak_working_set_mib():
    if os.name == "nt":
        class Counters(ctypes.Structure):
            _fields_ = [("size", ctypes.c_uint), ("page_faults", ctypes.c_uint), ("peak", ctypes.c_size_t),
                        ("other", ctypes.c_size_t * 7)]

        get_memory = ctypes.WinDLL("psapi.dll", winmode=0x800).GetProcessMemoryInfo
        get_memory.argtypes = [ctypes.c_void_p, ctypes.POINTER(Counters), ctypes.c_uint]
        get_memory.restype = ctypes.c_int
        counters = Counters(ctypes.sizeof(Counters))
        if get_memory(ctypes.c_void_p(-1), ctypes.byref(counters), counters.size):
            return counters.peak // (1024 * 1024)
    elif sys.platform == "darwin":
        import resource

        return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // (1024 * 1024)
    return None
