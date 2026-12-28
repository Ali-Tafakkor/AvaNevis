"""Desktop security boundaries, with a temporary profile and no network traffic."""
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import types
import unittest
from unittest.mock import MagicMock, patch


ROOT = Path(__file__).resolve().parents[1]


class DesktopPrivacyTests(unittest.TestCase):
    def run_in_profile(self, token, body):
        with tempfile.TemporaryDirectory() as profile:
            env = dict(os.environ, WHISPER_PRODUCT_HOME=profile, WHISPER_LAUNCH_TOKEN=token,
                       AVANEVIS_PILOT="1", PYTHONDONTWRITEBYTECODE="1")
            return subprocess.run([sys.executable, "-B", "-c", body], env=env, cwd=ROOT, timeout=60,
                                  capture_output=True, encoding="utf-8", errors="replace")

    def test_no_desktop_start_without_session(self):
        result = self.run_in_profile("  ", "import app")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("must supply a local session token", result.stderr)

    def test_session_and_renderer_boundaries(self):
        result = self.run_in_profile("c" * 64, """
import os
import app
assert app.LAUNCH_TOKEN == "c" * 64
assert "WHISPER_LAUNCH_TOKEN" not in os.environ
app.local_address = "http://127.0.0.1:49153"
client = app.app.test_client()
def get(path, **kwargs):
    return client.get(path, base_url=app.local_address, **kwargs)

asset = "/static/eslimi-light.webp"
assert get(asset).status_code == 403
assert get("/open?key=wrong").status_code == 403
assert get("/api/health").status_code == 403
assert get("/api/health", headers={"X-Whisper-Launch": app.LAUNCH_TOKEN}).status_code == 200
opened = get("/open?key=" + app.LAUNCH_TOKEN)
assert opened.status_code == 302 and app.LAUNCH_TOKEN not in opened.headers["Location"]
cookie = opened.headers["Set-Cookie"]
assert "HttpOnly" in cookie and "SameSite=" in cookie
assert get(asset, headers={"Sec-Fetch-Site":"cross-site"}).status_code == 403
assert client.get(asset, base_url="http://127.0.0.1:49154").status_code == 403
assert client.post("/api/system", base_url=app.local_address,
                   headers={"Origin":"https://other.invalid"}).status_code == 403
with get(asset) as response:
    assert response.status_code == 200 and response.mimetype == "image/webp"
    assert response.headers["X-Content-Type-Options"] == "nosniff"
    assert response.headers["X-Frame-Options"] == "DENY"
    assert response.headers["Cross-Origin-Resource-Policy"] == "same-origin"
    assert response.headers["Cache-Control"] == "no-store"
    assert response.headers["Referrer-Policy"] == "no-referrer"
    policy = response.headers["Content-Security-Policy"].split("; ")
    for directive in ("default-src 'self'", "script-src 'self'", "frame-ancestors 'none'",
                      "base-uri 'none'", "object-src 'none'", "connect-src 'self'"):
        assert directive in policy
""")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_supervisor_keeps_token_for_retry_and_retires_only_owned_endpoint(self):
        supervisor = runpy.run_path(str(ROOT / "packaging/product_start.py"))["supervise"]
        token = "c" * 64
        own = f"http://127.0.0.1:49153\n{token}\n"
        other = "http://127.0.0.1:49154\n" + "d" * 64 + "\n"
        for content, exits in [(own, [0]), (own, [1, 0]), (own, [1, 1]),
                               (other, [1]), ("malformed", [1]), (None, [1])]:
            with self.subTest(content=content, exits=exits), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                endpoint = root / "endpoint"
                attempts = []

                def start(command, *, env, **kwargs):
                    self.assertEqual(command[-1], "--engine")
                    self.assertNotIn("WHISPER_LAUNCH_TOKEN", os.environ)
                    self.assertEqual(env["WHISPER_LAUNCH_TOKEN"], token)
                    if attempts:
                        self.assertEqual(endpoint.read_text("ascii"), own)
                        self.assertEqual(env["AVANEVIS_RESTART_PORT"], "49153")
                    elif content is not None:
                        endpoint.write_text(content, encoding="ascii")
                    engine = MagicMock(returncode=exits[len(attempts)])
                    engine.__enter__.return_value = engine
                    engine.poll.return_value = engine.returncode
                    attempts.append(engine.returncode)
                    return engine

                reports = MagicMock(folder=root)
                with patch.dict(os.environ, WHISPER_LAUNCH_TOKEN=token), \
                        patch.dict(supervisor.__globals__, Reports=MagicMock(return_value=reports),
                                   DesktopWatch=MagicMock()), patch.object(subprocess, "Popen", start):
                    self.assertEqual(supervisor(root), exits[-1])
                self.assertEqual(attempts, exits)
                if content is None or content == own:
                    self.assertFalse(endpoint.exists())
                else:
                    self.assertEqual(endpoint.read_text("ascii"), content)

    def test_unix_launcher_cleanup_respects_session_ownership(self):
        with patch.dict(sys.modules, {"fcntl": MagicMock()}):
            launch = runpy.run_path(str(ROOT / "packaging/linux/launcher.py"))["launch"]
        for owned in (True, False):
            with self.subTest(owned=owned), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                endpoint = root / "endpoint"
                (root / "release_notes.json").write_text('{"version":"test"}', encoding="ascii")

                def ready(path, *, process, expected):
                    token = expected if owned else "another-session"
                    path.write_text(f"http://127.0.0.1:49153\n{token}\n", encoding="ascii")
                    return "http://127.0.0.1:49153"

                with patch.dict(launch.__globals__, PROGRAM=root, wait_for_endpoint=ready), \
                        patch.object(os, "umask"), patch.object(subprocess, "Popen") as start:
                    start.return_value.__enter__.return_value.wait.return_value = 0
                    self.assertEqual(launch(True, root), 0)
                self.assertEqual(endpoint.exists(), not owned)

    def test_model_client_accepts_socks_proxy_without_connecting(self):
        import model_setup
        with patch.dict(os.environ, {"ALL_PROXY": "socks5h://127.0.0.1:1080"}):
            with model_setup.online_client() as client:
                self.assertFalse(client.is_closed)

    def test_unix_health_check_does_not_follow_redirects(self):
        with patch.dict(sys.modules, {"fcntl": types.ModuleType("fcntl")}):
            launcher = runpy.run_path(str(ROOT / "packaging/linux/launcher.py"))
        handler = launcher["LocalHealthRequest"]()
        self.assertIsNone(handler.redirect_request(None, None, 302, "", {}, "https://other.invalid/"))
