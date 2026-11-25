import hashlib
import tempfile
import threading
import time
import unittest
import zipfile
from io import BytesIO
from pathlib import Path
from unittest.mock import patch

import httpx

from model_setup import BLOCK, ModelSetup, download


class ModelSetupTests(unittest.TestCase):
    def test_online_pause_resume_and_cancel_keep_consistent_partial_files(self):
        key = "nava-ct2"
        payload = b"a" * BLOCK + b"remainder"
        streamed = threading.Event()
        proceed = threading.Event()
        requests = []

        class SlowResponse(httpx.SyncByteStream):
            def __iter__(self):
                yield payload[:BLOCK]
                streamed.set()
                if not proceed.wait(5):
                    raise TimeoutError()
                yield payload[BLOCK:]

        def serve(request):
            byte_range = request.headers.get("Range")
            requests.append(byte_range)
            if byte_range:
                return httpx.Response(206, headers={"Content-Range": f"bytes {BLOCK}-{len(payload)-1}/{len(payload)}"},
                                      stream=httpx.ByteStream(payload[BLOCK:]))
            return httpx.Response(200, stream=SlowResponse())

        def wait_for_state(setup, state):
            for _ in range(200):
                if setup.status()["state"] == state:
                    return
                time.sleep(0.015)
            self.fail(setup.status())

        catalog = {key: {"archive": "Nava.zip", "url": "https://test.invalid/",
                         "files": {"model.bin": (len(payload), hashlib.sha256(payload).hexdigest())}}}
        with tempfile.TemporaryDirectory() as temporary, patch("model_setup.CATALOG", catalog), patch(
            "model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve))
        ):
            root = Path(temporary)
            for action in ("resume", "cancel"):
                with self.subTest(action=action):
                    streamed.clear()
                    proceed.clear()
                    target = root / action / key
                    setup = ModelSetup({key: target}, lambda _: None)
                    setup.start(key, "online")
                    try:
                        self.assertTrue(streamed.wait(5))
                        self.assertEqual(setup.status()["received"], BLOCK)
                        setup.control("pause", key)
                        proceed.set()
                        wait_for_state(setup, "paused")
                        self.assertEqual((setup.staging_directory(key) / "model.bin").stat().st_size, BLOCK)
                        self.assertFalse(target.exists())
                        setup.control(action, key)
                        wait_for_state(setup, "ready" if action == "resume" else "cancelled")
                        self.assertFalse(setup.staging_directory(key).exists())
                        if action == "resume":
                            self.assertEqual((target / "model.bin").read_bytes(), payload)
                    finally:
                        proceed.set()
                        setup.worker.shutdown(wait=True)
            self.assertEqual(requests, [None, f"bytes={BLOCK}-", None])

    def test_partial_download_is_resumed_from_its_exact_offset(self):
        payload = b"first second"

        def serve(request):
            self.assertEqual(request.headers["Range"], "bytes=6-")
            return httpx.Response(206, headers={"Content-Range": "bytes 6-11/12"},
                                  stream=httpx.ByteStream(payload[6:]))

        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "model.bin"
            path.write_bytes(payload[:6])
            with httpx.Client(transport=httpx.MockTransport(serve)) as client:
                download(client, "https://test.invalid/model.bin", path, len(payload), lambda _: None)
            self.assertEqual(path.read_bytes(), payload)

    def test_offline_model_only_becomes_available_after_verified_load(self):
        key = "nava-ct2"
        contents = b"valid fixture"
        catalog = {key: {
            "archive": "Nava-CT2-Windows.zip",
            "files": {"model.bin": (len(contents), hashlib.sha256(contents).hexdigest())},
        }}
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            target = root / "models" / key

            def verify(staging):
                self.assertFalse(target.exists())
                self.assertEqual((staging / "model.bin").read_bytes(), contents)

            with zipfile.ZipFile(root / catalog[key]["archive"], "w") as archive:
                archive.writestr("model.bin", contents)
            setup = ModelSetup({key: target}, verify)
            with patch("model_setup.CATALOG", catalog), patch.dict("os.environ", {"WHISPER_OFFLINE_FOLDER": temporary}):
                setup.start(key, "nearby")
                setup.worker.shutdown(wait=True)
            self.assertEqual(setup.status()["state"], "ready")
            self.assertEqual((target / "model.bin").read_bytes(), contents)

    def test_private_github_asset_download_and_existing_validation(self):
        key = "nava-ct2"
        model = b"verified model"
        archive = BytesIO()
        with zipfile.ZipFile(archive, "w") as package:
            package.writestr("model.bin", model)
        contents = archive.getvalue()
        archive_name = "Nava-CT2-Windows.zip"
        token = "github_pat_fixture"
        catalog = {key: {"archive": archive_name, "url": "https://test.invalid/",
                         "files": {"model.bin": (len(model), hashlib.sha256(model).hexdigest())}}}

        def serve(request):
            if request.url.host == "api.github.com":
                self.assertEqual(request.headers.get("Authorization"), f"Bearer {token}")
                if request.url.path.endswith("/tags/models"):
                    return httpx.Response(200, json={"assets": [
                        {"name": archive_name, "id": 123, "size": len(contents), "state": "uploaded"}
                    ]})
                self.assertTrue(request.url.path.endswith("/assets/123"))
                self.assertEqual(request.headers["Accept"], "application/octet-stream")
                return httpx.Response(302, headers={"Location": "https://release-assets.githubusercontent.com/verified"})
            self.assertEqual(request.url.host, "release-assets.githubusercontent.com")
            self.assertNotIn("Authorization", request.headers)
            return httpx.Response(200, stream=httpx.ByteStream(contents))

        with tempfile.TemporaryDirectory() as temporary, patch("model_setup.CATALOG", catalog), patch(
            "model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve), follow_redirects=True)
        ):
            target = Path(temporary) / key
            setup = ModelSetup({key: target}, lambda _: None)
            setup.start(key, "github", github_token=token)
            setup.worker.shutdown(wait=True)
            self.assertEqual(setup.status()["state"], "ready", setup.status())
            self.assertNotIn(token, str(setup.status()))
            self.assertIsNone(setup.github_token)
            self.assertEqual((target / "model.bin").read_bytes(), model)
            self.assertEqual(list(target.glob("*.part")), [])

    def test_missing_packages_return_source_specific_feedback(self):
        for key, kind, fragment in (
            ("nava-ct2", "github", "فعلاً این امکان موجود نیست."),
            ("givia-persian-turbo", "online", "نسخهٔ سازگار جیوا (CT2) فعلاً در هاگینگ‌فیس موجود نیست."),
        ):
            with self.subTest(source=kind), tempfile.TemporaryDirectory() as temporary, patch(
                "model_setup.online_client", side_effect=lambda: httpx.Client(
                    transport=httpx.MockTransport(lambda request: httpx.Response(404))
                )
            ):
                target = Path(temporary) / key
                setup = ModelSetup({key: target}, lambda _: None)
                setup.start(key, kind)
                setup.worker.shutdown(wait=True)
                status = setup.status()
                self.assertEqual(status["state"], "error")
                self.assertFalse(status["retryable"])
                self.assertEqual(status["message"], fragment)
                self.assertFalse(target.exists())


if __name__ == "__main__":
    unittest.main()
