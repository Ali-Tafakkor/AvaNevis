import contextlib
import ctypes
import os
import runpy
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit

from runtime_support import MODELS, Reports, read_json, write_json


class DesktopWatch:
    def __init__(self, root: Path, reports: Reports) -> None:
        self.marker = root / "desktop-pid"
        self.reports = reports
        self.pid = None
        self.handle = None
        self.kernel = ctypes.windll.kernel32
        self.kernel.OpenProcess.restype = ctypes.c_void_p

    def poll(self) -> None:
        if self.handle and self.kernel.WaitForSingleObject(self.handle, 0) == 0:
            code = ctypes.c_ulong()
            if self.kernel.GetExitCodeProcess(self.handle, ctypes.byref(code)) and code.value:
                self.reports.record("desktop_error", "desktop", exit_code=code.value)
            self.close()
        try:
            value = self.marker.read_text(encoding="ascii")[:24]
            pid = int(value)
            if pid <= 0:
                return
        except (OSError, ValueError):
            self.close()
            self.pid = None
            return
        if pid != self.pid:
            self.close()
            self.pid = pid
            handle = self.kernel.OpenProcess(0x00101000, False, pid)
            self.handle = ctypes.c_void_p(handle) if handle else None

    def close(self) -> None:
        if self.handle:
            self.kernel.CloseHandle(self.handle)
            self.handle = None


def start_engine(root: Path) -> None:
    from inference_worker import watch_parent

    watch_parent()
    logs = root / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    with (logs / "startup.log").open("w", encoding="utf-8", buffering=1) as log:
        with contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
            import faulthandler
            faulthandler.enable(file=log)
            try:
                runpy.run_module("app", run_name="__main__")
            except Exception:
                import traceback
                traceback.print_exc()
                raise SystemExit(1)


def supervise(root: Path) -> int:
    reports = Reports(root, Path(__file__).resolve().parent, os.environ.get("WHISPER_PRODUCT_VERSION", "1.7.3"))
    marker = reports.folder / "session.json"
    active = reports.folder / "active.json"
    if marker.is_file():
        context = read_json(active)
        model = context.get("model")
        if context.get("phase") in ("load", "decode", "transcribe") and isinstance(model, str) and model in MODELS:
            reports.record("interrupted", context["phase"], context)
        else:
            reports.record("interrupted", "startup", prompt=False)
    try:
        marker.unlink(missing_ok=True)
        active.unlink(missing_ok=True)
        write_json(marker, {"pid": os.getpid()})
    except OSError:
        pass
    environment = dict(os.environ)
    environment["AVANEVIS_PARENT_PID"] = str(os.getpid())
    code = 1
    desktop = DesktopWatch(root, reports) if os.name == "nt" else None
    try:
        for attempt in range(2):
            try:
                with subprocess.Popen(
                    [sys.executable, "-B", "-m", "product_start", "--engine"], env=environment,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                ) as engine:
                    while engine.poll() is None:
                        if desktop:
                            desktop.poll()
                        try:
                            engine.wait(timeout=1)
                        except subprocess.TimeoutExpired:
                            pass
                    code = engine.returncode
            except OSError:
                reports.record("engine_exit", "startup")
                break
            if not code:
                break
            context = read_json(active)
            reports.record("engine_exit", context.get("phase", "startup"), context, code)
            try:
                active.unlink(missing_ok=True)
            except OSError:
                pass
            # Only retry a server that previously reached its authenticated endpoint.
            try:
                address, session = (root / "endpoint").read_text(encoding="ascii").splitlines()
                port = urlsplit(address).port
                if not port or session != environment.get("WHISPER_LAUNCH_TOKEN"):
                    break
                environment["AVANEVIS_RESTART_PORT"] = str(port)
                active.unlink(missing_ok=True)
            except (OSError, ValueError):
                break
        return code
    finally:
        if desktop:
            desktop.close()
        try:
            active.unlink(missing_ok=True)
            marker.unlink(missing_ok=True)
        except OSError:
            pass


if __name__ == "__main__":
    profile = Path(os.environ["WHISPER_PRODUCT_HOME"])
    if "--engine" in sys.argv:
        start_engine(profile)
    else:
        raise SystemExit(supervise(profile))
