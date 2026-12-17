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

from model_setup import BLOCK, CATALOG, ModelSetup, SetupError, download
from runtime_support import TINYASR_MODEL_KEY


class ModelSetupTests(unittest.TestCase):
    def test_tinyasr_downloads_pinned_upstream_files_without_a_release_archive(self):
        key = TINYASR_MODEL_KEY
        data = b"verified upstream fixture"
        info = {**CATALOG[key], "files": {"tinyasr.wasm": (len(data), hashlib.sha256(data).hexdigest())}}
        requested = []
        verified = threading.Event()

        def serve(request):
            requested.append(str(request.url))
            return httpx.Response(200, stream=httpx.ByteStream(data))

        def validate(directory, model):
            self.assertEqual(model, key)
            self.assertEqual((directory / "tinyasr.wasm").read_bytes(), data)
            verified.set()

        with tempfile.TemporaryDirectory() as temporary, patch("model_setup.CATALOG", {key: info}), patch(
            "model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve))
        ):
            target = Path(temporary) / key
            setup = ModelSetup({key: target}, validate)
            try:
                self.assertFalse(setup.catalog()[key]["github"])
                with self.assertRaises(SetupError):
                    setup.start(key, "github")
                setup.start(key, "online")
                self.assertTrue(verified.wait(5))
            finally:
                setup.worker.shutdown(wait=True)
            self.assertEqual(setup.status()["state"], "ready")
            self.assertEqual(requested, [info["url"] + "web/tinyasr.wasm"])
            self.assertEqual((target / "tinyasr.wasm").read_bytes(), data)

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
                    setup = ModelSetup({key: target}, lambda _path, _key: None)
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

            def verify(staging, model_key):
                self.assertEqual(model_key, key)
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

    def test_public_github_asset_download_anonymously_and_existing_validation(self):
        key = "nava-ct2"
        model = b"verified model"
        archive = BytesIO()
        with zipfile.ZipFile(archive, "w") as package:
            package.writestr("model.bin", model)
        contents = archive.getvalue()
        archive_name = "Nava-CT2-Windows.zip"
        catalog = {key: {"archive": archive_name, "url": "https://test.invalid/",
                         "files": {"model.bin": (len(model), hashlib.sha256(model).hexdigest())}}}

        def serve(request):
            self.assertNotIn("Authorization", request.headers)
            if request.url.host == "api.github.com":
                self.assertEqual(request.url.path, "/repos/Ali-Tafakkor/AvaNevis-Downloads/releases/tags/models")
                return httpx.Response(200, json={"assets": [
                    {"name": archive_name, "id": 123, "size": len(contents), "state": "uploaded"}
                ]})
            if request.url.host == "github.com":
                self.assertEqual(request.url.path, f"/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/{archive_name}")
                return httpx.Response(302, headers={"Location": "https://release-assets.githubusercontent.com/verified"})
            self.assertEqual(request.url.host, "release-assets.githubusercontent.com")
            return httpx.Response(200, stream=httpx.ByteStream(contents))

        with tempfile.TemporaryDirectory() as temporary, patch("model_setup.CATALOG", catalog), patch(
            "model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve), follow_redirects=True)
        ):
            target = Path(temporary) / key
            setup = ModelSetup({key: target}, lambda _path, _key: None)
            setup.start(key, "github")
            setup.worker.shutdown(wait=True)
            self.assertEqual(setup.status()["state"], "ready", setup.status())
            self.assertEqual((target / "model.bin").read_bytes(), model)
            self.assertEqual(list(target.glob("*.part")), [])

    def test_pinned_github_archive_works_after_api_rate_limit(self):
        body = b"pinned release archive"
        requested = []
        info = {
            "archive": "Model.zip",
            "files": {"model.bin": (1, "")},
            "pinned_github": (42, len(body), hashlib.sha256(body).hexdigest()),
        }

        def serve(request):
            requested.append(request.url.host)
            if request.url.host == "api.github.com":
                return httpx.Response(403, headers={"X-RateLimit-Remaining": "0"})
            self.assertEqual(request.headers["Range"], "bytes=4-")
            return httpx.Response(206, headers={"Content-Range": f"bytes 4-{len(body)-1}/{len(body)}"},
                                  stream=httpx.ByteStream(body[4:]))

        with tempfile.TemporaryDirectory() as temporary, httpx.Client(transport=httpx.MockTransport(serve)) as client:
            stage = Path(temporary)
            part = stage / ".github-42.zip.part"
            part.write_bytes(body[:4])
            setup = ModelSetup({}, lambda *_: None)
            try:
                self.assertEqual(setup.download_github(client, info, stage).read_bytes(), body)
                self.assertEqual(requested, ["api.github.com", "github.com"])
                part.write_bytes(b"x" * len(body))
                with self.assertRaises(SetupError):
                    setup.download_github(client, info, stage)
                self.assertFalse(part.exists())
            finally:
                setup.worker.shutdown(wait=True)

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
                setup = ModelSetup({key: target}, lambda _path, _key: None)
                setup.start(key, kind)
                setup.worker.shutdown(wait=True)
                status = setup.status()
                self.assertEqual(status["state"], "error")
                self.assertFalse(status["retryable"])
                self.assertEqual(status["message"], fragment)
                self.assertFalse(target.exists())

    def test_split_github_bundle_resumes_a_piece_and_checks_the_combined_zip(self):
        source = b"firstpartfinal"
        size = len(source)
        name = "Model.zip"
        split = {
            "archive": name,
            "files": {"model.bin": (1, "")},
            "github_split": (size, 9, hashlib.sha256(source).hexdigest()),
        }
        parts = {f"{name}.001": source[:9], f"{name}.002": source[9:]}
        assets = {key: {"size": len(data), "digest": "sha256:" + hashlib.sha256(data).hexdigest()}
                  for key, data in parts.items()}
        requested = []

        def serve(request):
            part = request.url.path.rsplit("/", 1)[-1]
            self.assertNotIn("Authorization", request.headers)
            requested.append(part)
            self.assertEqual(request.headers["Range"], "bytes=2-")
            return httpx.Response(206, headers={"Content-Range": "bytes 2-4/5"},
                                  stream=httpx.ByteStream(parts[part][2:]))

        with tempfile.TemporaryDirectory() as temporary, httpx.Client(transport=httpx.MockTransport(serve)) as client:
            stage = Path(temporary)
            (stage / f".{name}.001.part").write_bytes(parts[f"{name}.001"])
            (stage / f".{name}.002.part").write_bytes(parts[f"{name}.002"][:2])
            setup = ModelSetup({}, lambda *_: None)
            joined = setup.download_github_split(client, split, stage, assets)
            self.assertEqual(joined.read_bytes(), source)
            self.assertEqual(requested, [f"{name}.002"])
            self.assertEqual(list(stage.iterdir()), [joined])
            setup.worker.shutdown(wait=True)


if __name__ == "__main__":
    unittest.main()
