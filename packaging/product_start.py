import contextlib
import os
import runpy
from pathlib import Path


logs = Path(os.environ["WHISPER_PRODUCT_HOME"]) / "logs"
logs.mkdir(parents=True, exist_ok=True)
with (logs / "startup.log").open("w", encoding="utf-8", buffering=1) as log:
    with contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
        try:
            runpy.run_module("app", run_name="__main__")
        except Exception:
            import traceback
            traceback.print_exc()
            raise SystemExit(1)
