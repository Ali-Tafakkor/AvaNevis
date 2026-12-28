import hashlib
import json
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import httpx

import app
from windows_update import DOWNLOAD, UpdateError, WindowsUpdate, candidate, download_update


def release(version="1.6.2", pilot=False, body=b"installer"):
    tag = f"v{version}"
    name = f"AvaNevis-{version}-Windows-x64-{'Pilot-' if pilot else ''}Setup.exe"
    return {"tag_name": tag, "draft": False, "prerelease": pilot, "body": "Release notes",
            "assets": [{"name": name, "browser_download_url": f"{DOWNLOAD}{tag}/{name}", "size": len(body),
                        "digest": "sha256:" + hashlib.sha256(body).hexdigest()}]}


class UpdateTests(unittest.TestCase):
    def test_release_notes_are_visible_on_each_desktop_platform(self):
        import windows_update
        root = Path(__file__).resolve().parents[1]
        metadata = json.loads((root / "release_notes.json").read_text("utf-8-sig"))
        for system in ("win32", "darwin", "linux"):
            with self.subTest(system=system), patch.object(windows_update.sys, "platform", system):
                changes = windows_update.installed_changes(root, metadata["version"])
                self.assertTrue(changes)
                self.assertEqual(changes, metadata["changes" if system == "win32" else "unix_changes"])

    def test_installed_changes_are_shown_only_for_the_acknowledged_version_after_upgrade(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            install = root / "install"
            install.mkdir()
            (install / "release_notes.json").write_text(
                '{"version":"1.8.0","changes":["New output"]}', encoding="utf-8"
            )
            marker = install / "upgraded-version.txt"
            updater = WindowsUpdate(root / "profile", install, "1.8.0", False)
            self.assertEqual(updater.whats_new(), [])
            marker.write_text("1.8.0", encoding="ascii")
            self.assertEqual(updater.whats_new(), ["New output"])
            with patch.object(app, "updater", updater):
                client = app.app.test_client()
                self.assertEqual(client.post("/api/update", json={
                    "action": "acknowledge-changes", "version": "1.7.6",
                }).status_code, 409)
                self.assertEqual(client.post("/api/update", json={
                    "action": "acknowledge-changes", "version": "1.8.0",
                }).status_code, 204)
            self.assertEqual(WindowsUpdate(root / "profile", install, "1.8.0", False).whats_new(), [])
            self.assertEqual(WindowsUpdate(root / "other", install, "1.8.0", False).whats_new(), ["New output"])

    def test_install_requires_consent_and_blocks_during_work(self):
        updater = Mock()
        client = app.app.test_client()
        with patch.multiple(app, WINDOWS_PRODUCT=True, updater=updater, stopping=False, jobs={}, uploads_active=1):
            self.assertEqual(client.post("/api/update", json={"action": "install"}).status_code, 400)
            response = client.post("/api/update", json={"action": "install", "confirmed": True})
            self.assertEqual(response.status_code, 409)
        with patch.multiple(app, WINDOWS_PRODUCT=True, updater=updater, stopping=False,
                            jobs={"test": {"status": "transcribing"}}, uploads_active=0):
            response = client.post("/api/update", json={"action": "install", "confirmed": True})
            self.assertEqual(response.status_code, 409)
        updater.begin_install.assert_not_called()

    def test_release_selection_matches_channel_version_origin_and_hash(self):
        item = release()
        self.assertEqual(candidate(item, "1.6.1", False)["version"], "1.6.2")
        self.assertIsNone(candidate(item, "1.6.10", False))
        self.assertIsNone(candidate(item, "1.6.1", True))
        self.assertIsNone(candidate(release(pilot=True), "1.6.1", False))
        self.assertIsNotNone(candidate(release(pilot=True), "1.6.1", True))
        item["assets"][0]["browser_download_url"] = "https://other.example/update.exe"
        self.assertIsNone(candidate(item, "1.6.1", False))
        item = release()
        item["assets"][0]["digest"] = None
        self.assertIsNone(candidate(item, "1.6.1", False))

    def test_download_verifies_hash_before_replacing_file(self):
        item = candidate(release(), "1.6.1", False)
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "setup.exe"
            seen = []

            def handler(request):
                seen.append(request.url.host)
                if request.url.host == "github.com":
                    return httpx.Response(302, headers={"Location": "https://release-assets.githubusercontent.com/a"})
                return httpx.Response(200, content=b"installer")

            with httpx.Client(transport=httpx.MockTransport(handler)) as client:
                download_update(client, item, destination, threading.Event(), lambda _: None)
            self.assertEqual(destination.read_bytes(), b"installer")
            self.assertEqual(seen, ["github.com", "release-assets.githubusercontent.com"])
            with httpx.Client(transport=httpx.MockTransport(lambda _: httpx.Response(200, content=b"something"))) as client:
                with self.assertRaises(UpdateError):
                    download_update(client, item, destination, threading.Event(), lambda _: None)
            self.assertEqual(destination.read_bytes(), b"installer")
            self.assertFalse(destination.with_suffix(".part").exists())

    def test_notes_hide_checksum_while_asset_verification_keeps_it(self):
        metadata = release()
        digest = metadata["assets"][0]["digest"].split(":")[1]
        for checksum in (f"SHA-256\n\n`{digest}`", f"## SHA-256\n\n```text\n{digest}\n```",
                         f"**SHA-256**: {digest}"):
            with self.subTest(checksum=checksum):
                metadata["body"] = f"- جزئیات به‌روزرسانی\n\n{checksum}\n\n## بخش بعدی"
                item = candidate(metadata, "1.6.1", False)
                self.assertNotIn("SHA-256", item["notes"])
                self.assertNotIn(digest, item["notes"])
                self.assertIn("## بخش بعدی", item["notes"])
                self.assertEqual(item["sha256"], digest)

    def test_download_checks_cancel_and_rejects_foreign_redirect(self):
        item = candidate(release(), "1.6.1", False)
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "setup.exe"
            with httpx.Client(transport=httpx.MockTransport(
                lambda _: httpx.Response(302, headers={"Location": "http://127.0.0.1/"}))
            ) as client:
                with self.assertRaises(UpdateError):
                    download_update(client, item, destination, threading.Event(), lambda _: None)
            cancellation = threading.Event()
            cancellation.set()
            with httpx.Client(transport=httpx.MockTransport(lambda _: httpx.Response(200, content=b"installer"))) as client:
                with self.assertRaises(UpdateError):
                    download_update(client, item, destination, cancellation, lambda _: None)
            self.assertFalse(destination.exists())
            self.assertFalse(destination.with_suffix(".part").exists())
