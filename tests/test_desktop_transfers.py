"""Network fault injection on isolated staging folders. No external traffic."""
import hashlib
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

import httpx

import desktop_download as downloads
import model_setup
import windows_update as updater


class Interrupted(httpx.SyncByteStream):
    def __iter__(self):
        yield b"abc"
        raise httpx.ReadError("reset")


class Transfers(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "file.part"
        self.dest = self.root / "file.exe"
        self.requests = []
        self.item = dict(url="https://github.com/download", size=6, name="file.exe", version="2.0.4",
                         sha256=hashlib.sha256(b"abcdef").hexdigest())
        delays = patch.object(downloads, "DELAYS", (0, 0))
        delays.start()
        self.addCleanup(delays.stop)

    def serve(self, *answers):
        responses = iter(answers)

        def reply(request):
            self.requests.append(request.headers.get("Range"))
            if request.url.host != "api.github.com":
                self.assertEqual(request.headers["Accept-Encoding"], "identity")
            return next(responses)

        return httpx.Client(transport=httpx.MockTransport(reply))

    def transfer(self, *answers):
        with self.serve(*answers) as client:
            downloads.transfer(client, self.item["url"], self.path, 6, lambda n: None)

    def tail(self):
        return httpx.Response(206, headers={"Content-Range": "bytes 3-5/6"}, content=b"def")

    def test_disconnect_then_range(self):
        self.transfer(httpx.Response(200, stream=Interrupted()), self.tail())
        self.assertEqual(self.requests, [None, "bytes=3-"])
        self.assertEqual(self.path.read_bytes(), b"abcdef")

    def test_retry_503_and_short_body(self):
        self.transfer(httpx.Response(503), httpx.Response(200, stream=httpx.ByteStream(b"abc")), self.tail())
        self.assertEqual(self.path.read_bytes(), b"abcdef")
        self.assertEqual(self.requests, [None, None, "bytes=3-"])

    def test_bad_range_or_rejected_range_starts_over(self):
        for bad in [httpx.Response(416), httpx.Response(206, headers={"Content-Range": "bytes 2-4/6"}, content=b"cde")]:
            self.path.write_bytes(b"abc")
            self.transfer(bad, httpx.Response(200, content=b"abcdef"))
            self.assertEqual(self.requests[-2:], ["bytes=3-", None])
            self.assertEqual(self.path.read_bytes(), b"abcdef")

    def test_range_ignored_never_concatenates(self):
        for old in [b"abc", b"zzz", b"ab", b"abcdefg"]:
            self.path.write_bytes(old)
            self.transfer(httpx.Response(200, content=b"abcdef"))
            self.assertEqual(self.path.read_bytes(), b"abcdef")

    def test_blocked_or_unsafe_response_is_not_retried_or_written(self):
        for bad in [httpx.Response(403), httpx.Response(429, headers={"Retry-After": "120"}),
                    httpx.Response(302, headers={"Location": "https://example.invalid/x"}),
                    httpx.Response(302, headers={"Location": "http://github.com/x"}),
                    httpx.Response(200, content=b"unexpected")]:
            self.path.write_bytes(b"abc")
            with self.assertRaises((httpx.HTTPStatusError, downloads.InvalidDownload)):
                self.transfer(bad)
            self.assertEqual(self.path.read_bytes(), b"abc")
        self.assertEqual(len(self.requests), 5)

    def test_no_infinite_retry_or_lost_prefix(self):
        self.path.write_bytes(b"abc")
        with self.assertRaises(httpx.HTTPStatusError):
            self.transfer(*[httpx.Response(503) for _ in range(3)])
        self.assertEqual(self.requests, ["bytes=3-"] * 3)
        self.assertEqual(self.path.read_bytes(), b"abc")

    def test_pause_between_attempts_does_not_repeat(self):
        stop = threading.Event()
        def check():
            if stop.is_set():
                raise InterruptedError()
        with self.serve(httpx.Response(500)) as client, self.assertRaises(InterruptedError):
            downloads.transfer(client, self.item["url"], self.path, 6, lambda n: None, check,
                               on_retry=lambda *args: stop.set())
        self.assertEqual(self.requests, [None])

    def pause_installer(self):
        paused = threading.Event()
        with self.serve(httpx.Response(200, stream=Interrupted())) as client, self.assertRaises(updater.UpdateError):
            updater.download_update(client, self.item, self.dest, threading.Event(),
                                    lambda n: paused.set() if n else None, paused=paused)
        self.assertFalse(self.dest.exists())
        self.assertEqual(updater.saved_bytes(self.dest, self.item), 3)

    def test_installer_pause_restart_and_verify(self):
        self.pause_installer()
        with self.serve(self.tail()) as client:
            updater.download_update(client, self.item, self.dest, threading.Event(), lambda n: None)
        self.assertEqual(self.requests, [None, "bytes=3-"])
        self.assertEqual(self.dest.read_bytes(), b"abcdef")
        self.assertFalse(self.dest.with_suffix(".part.json").exists())

    def test_changed_release_requires_fresh_download(self):
        self.pause_installer()
        self.item["version"] = "2.0.5"
        with self.serve(httpx.Response(200, content=b"abcdef")) as client:
            updater.download_update(client, self.item, self.dest, threading.Event(), lambda n: None)
        self.assertEqual(self.requests, [None, None])

    def test_corrupt_suffix_cannot_replace_verified_installer(self):
        self.pause_installer()
        self.dest.write_bytes(b"old")
        with self.serve(httpx.Response(206, headers={"Content-Range": "bytes 3-5/6"}, content=b"xyz")) as client:
            with self.assertRaises(updater.UpdateError):
                updater.download_update(client, self.item, self.dest, threading.Event(), lambda n: None)
        self.assertEqual(self.dest.read_bytes(), b"old")
        self.assertFalse(self.path.exists())

    def test_all_updaters_recover_matching_partial_after_fresh_metadata(self):
        from macos_update import MacOSUpdate
        from linux_update import LinuxUpdate
        for platform, cls, tag, name in [
            ("arm64", MacOSUpdate, "macos-v2.0.4", "AvaNevis-2.0.4-macOS-arm64-Pilot.dmg"),
            ("x86_64", MacOSUpdate, "macos-v2.0.4", "AvaNevis-2.0.4-macOS-x86_64-Pilot.dmg"),
            ("x86_64", LinuxUpdate, "linux-v2.0.4", "avanevis-pilot_2.0.4_amd64.deb"),
            ("AMD64", updater.WindowsUpdate, "v2.0.4", "AvaNevis-2.0.4-Windows-x64-Pilot-Setup.exe"),
        ]:
            with self.subTest(name=name), patch("platform.machine", return_value=platform):
                folder = self.root / name
                options = {"pilot":True} if cls == updater.WindowsUpdate else {}
                first = cls(folder, folder, "2.0.3", **options)
                first.folder.mkdir(parents=True, exist_ok=True)
                first.setup.with_suffix(".part").write_bytes(b"abc")
                item = dict(self.item, name=name)
                updater.write_json(first.setup.with_suffix(".part.json"), updater.partial_identity(item))
                restarted = cls(folder, folder, "2.0.3", **options)
                metadata = [{"tag_name": tag, "assets": [{"name": name, "size": 6,
                    "digest": "sha256:" + item["sha256"], "browser_download_url": updater.DOWNLOAD+tag+"/"+name}]}]
                replies = iter([httpx.Response(503), httpx.Response(200, json=metadata)])
                client = httpx.Client(transport=httpx.MockTransport(lambda req: next(replies)))
                with patch.object(httpx, "Client", return_value=client):
                    restarted._check()
                self.assertEqual(restarted.public()["state"], "paused")
                self.assertEqual(restarted.public()["received"], 3)
                with patch.object(httpx, "Client", return_value=self.serve(self.tail())):
                    restarted._download(restarted.item)
                self.assertEqual(restarted.public()["state"], "ready")
                self.assertEqual(restarted.setup.read_bytes(), b"abcdef")
                self.assertEqual(self.requests[-1], "bytes=3-")
                # A restart must not consume bandwidth or request installation
                # until the user actually chooses to use the verified package.
                reopened = cls(folder, folder, "2.0.3", **options)
                with patch.object(httpx, "Client", return_value=self.serve(httpx.Response(200, json=metadata))):
                    reopened._check()
                self.assertEqual(reopened.public()["state"], "ready")
                self.assertEqual(reopened.public()["received"], 6)
                reopened.setup.write_bytes(b"change")
                with patch.object(httpx, "Client", return_value=self.serve(httpx.Response(200, json=metadata))):
                    reopened._check()
                self.assertEqual(reopened.public()["state"], "available")
                self.assertEqual(reopened.public()["received"], 0)

    def test_update_quota_wait_is_distinct_from_access_denied_and_bad_packages(self):
        for status, headers, limited in [
            (403, {"X-RateLimit-Remaining": "0", "X-RateLimit-Reset": "1300"}, True),
            (429, {"Retry-After": "300"}, True),
            (403, {"X-RateLimit-Remaining": "0", "X-RateLimit-Reset": "invalid"}, True),
            (403, {}, False), (401, {}, False)
        ]:
            with self.subTest(status=status, headers=headers):
                old = updater.WindowsUpdate(self.root, self.root, "2.0.3", False)
                response = httpx.Response(status, headers=headers)
                with patch.object(httpx, "Client", return_value=self.serve(response)), patch("time.time", return_value=1000):
                    old._check()
                public = old.public()
                self.assertEqual(public["state"], "error")
                self.assertEqual("محدود" in public["message"], limited)
                if "1300" in headers.values() or "300" in headers.values():
                    self.assertIn("۵ دقیقه", public["message"])
                self.assertNotIn("version", public)
                self.assertFalse(old.setup.exists())

    def test_model_metadata_limits_leave_a_retryable_transfer_and_no_partial_install(self):
        key = "nava-ct2"
        info = {"archive": "Model.zip", "url": "https://example.test/",
                "files": {"model.bin": (6, self.item["sha256"])}}
        for status, headers in [(403, {"X-RateLimit-Remaining": "0", "X-RateLimit-Reset": "1300"}),
                                (429, {"Retry-After": "300"})]:
            target = self.root / str(status) / key
            target.parent.mkdir()
            client = self.serve(httpx.Response(status, headers=headers))
            with self.subTest(status=status), patch.dict(model_setup.CATALOG, {key: info}), patch.object(
                model_setup, "online_client", return_value=client
            ), patch("time.time", return_value=1000):
                setup = model_setup.ModelSetup({key: target}, lambda *_: self.fail("no download to validate"))
                setup.start(key, "github")
                setup.worker.shutdown(wait=True)
                self.assertEqual(setup.status()["state"], "error")
                self.assertTrue(setup.status()["retryable"])
                self.assertIn("۵ دقیقه", setup.status()["message"])
                self.assertFalse(target.exists())

    def test_restored_model_is_verified_before_activation(self):
        key = "nava-ct2"
        target = self.root / key
        partial = self.root / f".{key}.partial"
        partial.mkdir()
        (partial / ".download.json").write_text('{"source":"online"}', encoding="utf-8")
        (partial / "model.bin").write_bytes(b"abc")
        info = {"url":"https://huggingface.co/test/", "files":{"model.bin": (6, self.item["sha256"])}}
        verified = []
        def validate(folder, _):
            self.assertFalse(target.exists())
            verified.append((folder / "model.bin").read_bytes())
        with patch.dict(model_setup.CATALOG, {key: info}), patch.object(model_setup, "online_client", return_value=self.serve(self.tail())):
            setup = model_setup.ModelSetup({key: target}, validate)
            self.assertEqual(setup.status()["state"], "paused")
            self.assertEqual(setup.status()["received"], 3)
            setup.control("resume", key)
            setup.worker.shutdown(wait=True)
        self.assertEqual(setup.status()["state"], "ready")
        self.assertEqual(verified, [b"abcdef"])
        self.assertFalse((target / ".download.json").exists())
        self.assertEqual(self.requests, ["bytes=3-"])
