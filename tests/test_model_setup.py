import gzip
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
from runtime_support import SHENAVA_RIZEH_PACKAGE, TINYASR_MODEL_KEY, TINYASR_PERSIAN_PACKAGE


class ModelSetupTests(unittest.TestCase):
    def test_only_verified_single_archives_expose_direct_downloads(self):
        with tempfile.TemporaryDirectory() as temporary:
            setup = ModelSetup({key: Path(temporary) / key for key in CATALOG}, lambda *_: None)
            self.addCleanup(setup.worker.shutdown)
            with patch.object(setup, "nearby", return_value=None):
                catalog = setup.catalog()
        direct = {key for key, entry in catalog.items() if entry["github_archive_url"]}
        self.assertEqual(direct, {"nava-ct2", "givia-persian-turbo", "shenava-koochik",
                                  "nemotron-diarization", SHENAVA_RIZEH_PACKAGE})
        for key in direct:
            self.assertEqual(catalog[key]["github_archive_url"],
                             "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/"
                             + CATALOG[key]["archive"])
        self.assertEqual({key for key, entry in catalog.items() if entry["online_backup"]},
                         direct - {"nemotron-diarization"})
        self.assertTrue(catalog["givia-v5"]["github"])
        self.assertTrue(catalog["tinyasr-fa"]["online"])

    def test_persian_base_accepts_only_verified_model_content(self):
        key = TINYASR_PERSIAN_PACKAGE
        weights = b"verified Persian weight fixture" * 10
        official = gzip.compress(weights, mtime=0)
        # A gzip container with an extra filename represents the GitHub copy.
        buffer = BytesIO()
        with gzip.GzipFile(filename="persian.tzf", fileobj=buffer, mode="wb", mtime=0) as writer:
            writer.write(weights)
        github = buffer.getvalue()
        info = {**CATALOG[key], "files": {"fa.tzf.gz": (len(official), hashlib.sha256(official).hexdigest())}}
        for valid in (True, False):
            with self.subTest(valid=valid), tempfile.TemporaryDirectory() as temporary, patch.dict(
                CATALOG, {key: info}
            ), patch("model_setup.PERSIAN_GITHUB_SIZE", len(github)), patch(
                "model_setup.PERSIAN_WEIGHT_SIZE", len(weights)
            ), patch("model_setup.PERSIAN_WEIGHT_SHA256", hashlib.sha256(weights).hexdigest()):
                requested = []
                corrupted = bytearray(github)
                corrupted[-5] ^= 1
                def serve(request):
                    requested.append(str(request.url))
                    content = (github if valid else bytes(corrupted)) if "raw.githubusercontent.com" in str(request.url) else official
                    return httpx.Response(200, stream=httpx.ByteStream(content))
                target = Path(temporary) / key
                setup = ModelSetup({key: target}, lambda *_: None)
                with patch("model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve))):
                    setup.start(key, "online")
                    setup.worker.shutdown(wait=True)
                self.assertEqual(setup.status()["state"], "ready", setup.status())
                self.assertEqual(gzip.decompress((target / "fa.tzf.gz").read_bytes()), weights)
                self.assertIn("raw.githubusercontent.com", requested[0])
                self.assertEqual(len(requested), 1 if valid else 2)

    def test_persian_offline_and_legacy_accept_both_verified_containers(self):
        key = TINYASR_PERSIAN_PACKAGE
        weight = b"persian" * 100
        original = gzip.compress(weight, mtime=0)
        packaged = BytesIO()
        with gzip.GzipFile(filename="fa.tzf", fileobj=packaged, mode="wb", mtime=0) as writer:
            writer.write(weight)
        github = packaged.getvalue()
        self.assertNotEqual(len(github), len(original))
        invalid = github[:-1] + bytes([github[-1] ^ 1])
        catalog = {**CATALOG[key], "files": {"fa.tzf.gz": (len(original), hashlib.sha256(original).hexdigest())}}
        self.enterContext(patch.dict(CATALOG, {key: catalog}))
        self.enterContext(patch("model_setup.PERSIAN_GITHUB_SIZE", len(github)))
        self.enterContext(patch("model_setup.PERSIAN_WEIGHT_SIZE", len(weight)))
        self.enterContext(patch("model_setup.PERSIAN_WEIGHT_SHA256", hashlib.sha256(weight).hexdigest()))
        for source in ("nearby", "legacy"):
            for content in (original, github, invalid):
                with self.subTest(source=source, valid=content != invalid), tempfile.TemporaryDirectory() as work:
                    root = Path(work)
                    target = root / "models" / key
                    legacy = root / "legacy" / key
                    legacy.mkdir(parents=True)
                    (legacy / "fa.tzf.gz").write_bytes(content)
                    with zipfile.ZipFile(root / catalog["archive"], "w") as archive:
                        archive.writestr("fa.tzf.gz", content)
                    verified = []
                    setup = ModelSetup({key: target}, lambda _, model: verified.append(model), legacy.parent)
                    staging = setup.staging_directory(key)
                    staging.mkdir(parents=True)
                    (staging / "fa.tzf.gz").write_bytes(original)
                    with patch.dict("os.environ", {"WHISPER_OFFLINE_FOLDER": work}):
                        setup.start(key, source)
                        setup.worker.shutdown(wait=True)
                    if content == invalid:
                        self.assertEqual(setup.status()["state"], "error")
                        self.assertFalse(target.exists())
                        self.assertFalse(verified)
                    else:
                        self.assertEqual(setup.status()["state"], "ready", setup.status())
                        self.assertEqual(verified, [key])
                        self.assertEqual((target / "fa.tzf.gz").read_bytes(), content)
                        self.assertEqual(setup.status()["progress"], 100)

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
                    {"name": archive_name, "id": 123, "size": len(contents), "state": "uploaded",
                     "digest": "sha256:" + hashlib.sha256(contents).hexdigest()}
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

    def test_pinned_github_archive_resumes_without_api_or_credentials(self):
        body = b"pinned release archive"
        requested = []
        info = {
            "archive": "Model.zip",
            "files": {"model.bin": (1, "")},
            "pinned_github": (42, len(body), hashlib.sha256(body).hexdigest()),
        }

        def serve(request):
            requested.append(request.url.host)
            self.assertNotIn("Authorization", request.headers)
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
                self.assertEqual(requested, ["github.com"])
                part.write_bytes(b"x" * len(body))
                with self.assertRaises(SetupError):
                    setup.download_github(client, info, stage)
                self.assertFalse(part.exists())
            finally:
                setup.worker.shutdown(wait=True)

    def test_shenava_rizeh_uses_our_verified_github_zip_and_validates_each_member(self):
        key = SHENAVA_RIZEH_PACKAGE
        url = "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Rizeh-v1.6-TinyASR.zip"
        self.assertEqual(CATALOG[key]["pinned_github"],
                         (952282909, 31996663, "ceb783e0ceeb38a750a9d9630e159988886a63c7ca3a24ed18f725da8f2d8ac0"))
        members = {"en-fa.tzf": b"rizeh", "silero_vad.onnx": b"vad"}
        for damaged in (False, True):
            buf = BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                for name, body in members.items():
                    archive.writestr(name, body if not damaged else b"x" * len(body))
            content = buf.getvalue()
            info = {**CATALOG[key], "files": {n: (len(b), hashlib.sha256(b).hexdigest()) for n, b in members.items()},
                    "pinned_github": (42, len(content), hashlib.sha256(content).hexdigest())}
            requested = []
            def serve(request):
                requested.append(str(request.url))
                self.assertNotIn("Authorization", request.headers)
                return httpx.Response(200, stream=httpx.ByteStream(content))
            with self.subTest(damaged=damaged), tempfile.TemporaryDirectory() as tmp, patch.dict(
                CATALOG, {key: info}
            ), patch("model_setup.online_client", side_effect=lambda: httpx.Client(transport=httpx.MockTransport(serve))):
                target = Path(tmp) / key
                validated = []
                setup = ModelSetup({key: target}, lambda folder, model: validated.append(model))
                package = setup.catalog()[key]
                self.assertEqual(package["github_archive_url"], url)
                self.assertTrue(package["github"] and package["online"] and package["online_backup"])
                setup.start(key, "github")
                setup.worker.shutdown(wait=True)
                self.assertEqual(requested, [url])
                self.assertEqual(setup.status()["state"], "error" if damaged else "ready")
                self.assertEqual(validated, [] if damaged else [key])
                if damaged:
                    self.assertFalse(target.exists())
                else:
                    self.assertEqual({name: (target / name).read_bytes() for name in members}, members)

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
        split["pinned_parts"] = tuple(hashlib.sha256(data).hexdigest() for data in parts.values())
        requested = []

        def serve(request):
            part = request.url.path.rsplit("/", 1)[-1]
            self.assertEqual(request.url.host, "github.com")
            self.assertEqual(request.url.path, "/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/" + part)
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
            joined = setup.download_github(client, split, stage)
            self.assertEqual(joined.read_bytes(), source)
            self.assertEqual(requested, [f"{name}.002"])
            self.assertEqual(list(stage.iterdir()), [joined])
            setup.worker.shutdown(wait=True)

    def test_direct_split_without_github_api_replaces_only_a_corrupt_cached_part(self):
        body = b"ABCDEFGHI"
        parts = (body[:4], body[4:8], body[8:])
        split = {
            "archive": "Model.zip", "files": {"model.bin": (1, "")},
            "github_split": (len(body), 4, hashlib.sha256(body).hexdigest()),
            "pinned_parts": tuple(hashlib.sha256(part).hexdigest() for part in parts),
        }
        setup = ModelSetup({}, lambda *_: None)
        self.addCleanup(setup.worker.shutdown)
        requested = []

        def serve(request):
            self.assertNotIn("Authorization", request.headers)
            self.assertNotIn("Range", request.headers)
            self.assertEqual(request.url.host, "github.com")
            self.assertTrue(request.url.path.endswith("/Model.zip.002"))
            requested.append(request.url)
            return httpx.Response(200, stream=httpx.ByteStream(parts[1]))

        with tempfile.TemporaryDirectory() as temporary, httpx.Client(transport=httpx.MockTransport(serve)) as client:
            stage = Path(temporary)
            for index, content in enumerate(parts, 1):
                (stage / f".Model.zip.{index:03}.part").write_bytes(content if index != 2 else b"XXXX")
            joined = setup.download_github(client, split, stage)
            self.assertEqual(joined.read_bytes(), body)
            self.assertEqual(setup.download_github(client, split, stage), joined)
            self.assertEqual(len(requested), 1)

    def test_direct_split_checks_part_list_and_rejects_bad_part_or_joined_digest(self):
        published = CATALOG["givia-v5"]
        size, width, _ = published["github_split"]
        self.assertEqual(len(published["pinned_parts"]), len(range(0, size, width)))
        self.assertEqual(len(set(published["pinned_parts"])), 25)
        for value in published["pinned_parts"]:
            self.assertRegex(value, r"^[0-9a-f]{64}$")
        source = b"data"
        correct = hashlib.sha256(source).hexdigest()
        wrong = "0" * 64
        setup = ModelSetup({}, lambda *_: None)
        self.addCleanup(setup.worker.shutdown)
        for pins, combined, count in [((), correct, 0), (("x",), correct, 0), ((wrong,), correct, 1),
                                      ((correct,), wrong, 1)]:
            calls = []

            def serve(request):
                self.assertEqual(request.url.host, "github.com")
                calls.append(request.url)
                return httpx.Response(200, stream=httpx.ByteStream(source))

            with self.subTest(pins=pins), tempfile.TemporaryDirectory() as directory, \
                    httpx.Client(transport=httpx.MockTransport(serve)) as client:
                stage = Path(directory)
                info = {"archive": "Model.zip", "files": {}, "github_split": (4, 4, combined), "pinned_parts": pins}
                with self.assertRaises(SetupError):
                    setup.download_github(client, info, stage)
                self.assertEqual(len(calls), count)
                self.assertFalse(any(stage.glob(".github-*.zip.part")))
                if pins == (wrong,):
                    self.assertFalse((stage / ".Model.zip.001.part").exists())


if __name__ == "__main__":
    unittest.main()
