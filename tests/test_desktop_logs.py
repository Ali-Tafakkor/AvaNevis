"""Log safety checks with synthetic values and disposable files only."""
from pathlib import Path
import logging
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import runtime_support as runtime


ROOT = Path(__file__).resolve().parents[1]


class DesktopLogTests(unittest.TestCase):
    def test_file_name_argument_exception_and_trace_are_omitted(self):
        private = "PRIVATE_CONTENT_PLACEHOLDER"
        try:
            raise OSError("Error opening " + private)
        except OSError:
            record = logging.LogRecord("local-whisper", logging.ERROR, "/" + private + "/app.py", 45,
                                       "Could not restore job from %s", (private,), sys.exc_info(),
                                       sinfo="trace " + private)
        record.exc_text = "cached trace " + private
        result = runtime.DesktopLogFormatter().format(record)
        self.assertIn("app.py:45", result)
        self.assertIn("job restore failed", result)
        self.assertIn("OSError", result)
        self.assertNotIn(private, result)

    def test_nonproject_log_does_not_render_messages_or_request_urls(self):
        record = logging.LogRecord("client", logging.WARNING, "unexpected-file-name.py", 14,
                                   "https://example.invalid/open?key=private-value", (), None)
        result = runtime.DesktopLogFormatter().format(record)
        self.assertIn("dependency", result)
        self.assertNotIn("private-value", result)
        self.assertNotIn("unexpected-file-name", result)

    def test_desktop_log_rotation_and_no_console_echo(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            body = """
from pathlib import Path
import logging, sys
import runtime_support as rt
rt.configure_desktop_logging(Path(sys.argv[1]))
h = logging.getLogger().handlers[0]
assert (h.maxBytes, h.backupCount) == (1048576, 2)
h.maxBytes = 250
for _ in range(24):
    logging.error('https://example.invalid/?access=private-value')
logging.info('%s loaded using %s with %s CPU threads', 'tinyasr-en-fa', 'native', 4)
logging.shutdown()
"""
            result = subprocess.run([sys.executable, "-B", "-c", body, work], cwd=ROOT, timeout=30,
                                    capture_output=True, check=True)
            self.assertEqual(len(list(folder.glob("server.log*"))), 3)
            logs = b"".join(p.read_bytes() for p in folder.iterdir())
            self.assertNotIn(b"private-value", result.stderr + result.stdout + logs)
            self.assertIn(b"tinyasr-en-fa native", logs)

    def test_startup_error_omits_raw_stdio_and_traceback(self):
        def fail(*args, **kwargs):
            print("private-value", file=sys.stderr)
            print("private-value")
            raise RuntimeError("private-value")

        start = runpy.run_path(str(ROOT / "packaging/product_start.py"))["start_engine"]
        with tempfile.TemporaryDirectory() as work, patch("inference_worker.watch_parent"), \
                patch("runpy.run_module", side_effect=fail):
            with self.assertRaises(SystemExit) as failure:
                start(Path(work))
            self.assertEqual(failure.exception.code, 1)
            log = (Path(work) / "logs/startup.log").read_text(encoding="utf-8")
            self.assertIn("RuntimeError", log)
            self.assertNotIn("private-value", log)
            self.assertNotIn("Traceback", log)
