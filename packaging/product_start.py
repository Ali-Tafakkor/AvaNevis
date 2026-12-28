import contextlib
import ctypes
import os
import runpy
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit

from runtime_support import MODELS, Reports, desktop_error_summary, read_json, write_json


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
    # Raw tracebacks and third-party console output may contain file names,
    # session URLs or signed download URLs. The supervisor records native exits.
    with (logs / "startup.log").open("w", encoding="utf-8") as log, open(os.devnull, "w") as sink:
        with contextlib.redirect_stdout(sink), contextlib.redirect_stderr(sink):
            try:
                runpy.run_module("app", run_name="__main__")
            except Exception as error:
                log.write("Engine start failed: " + desktop_error_summary(error) + "\n")
                raise SystemExit(1)


def owned_endpoint_port(endpoint: Path, token: str) -> int | None:
    """Return a restart port only if this supervisor still owns the endpoint."""
    try:
        address, session = endpoint.read_text(encoding="ascii").splitlines()
        if token and session == token:
            port = urlsplit(address).port
            if port and address == f"http://127.0.0.1:{port}":
                return port
    except (OSError, ValueError):
        pass
    return None


def supervise(root: Path) -> int:
    # Pass the secret explicitly to the engine, including a supervised retry.
    # Diagnostics and unrelated child processes should not inherit it.
    token = os.environ.pop("WHISPER_LAUNCH_TOKEN", "")
    endpoint = root / "endpoint"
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
    environment = dict(os.environ, WHISPER_LAUNCH_TOKEN=token, AVANEVIS_PARENT_PID=str(os.getpid()))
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
            port = owned_endpoint_port(endpoint, token)
            if not port:
                break
            environment["AVANEVIS_RESTART_PORT"] = str(port)
        return code
    finally:
        if desktop:
            desktop.close()
        # The Windows launcher may close or be reopened while the engine is
        # still serving. Retire this session only after its last engine exits.
        if owned_endpoint_port(endpoint, token):
            with contextlib.suppress(OSError):
                endpoint.unlink(missing_ok=True)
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
