"""Build bounded technical reports from explicitly allowed fields."""

import ctypes
import json
import os
import re
import time
from datetime import datetime, timezone
from pathlib import Path


SCHEMA = json.loads((Path(__file__).resolve().parent / "support" / "diagnostics-schema.json").read_text(encoding="utf-8"))
PATTERNS = {
    "hardware_name": r"[A-Za-z0-9][A-Za-z0-9 .&+()_\-]{0,95}",
    "timestamp": r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\+00:00",
    "hex_code": r"[A-F0-9]{8}",
}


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
    return None
