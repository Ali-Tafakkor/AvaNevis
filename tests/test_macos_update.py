import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import httpx

import app
from macos_update import MacOSUpdate
from windows_update import DOWNLOAD, candidate


def release(architecture, version="1.9.8", content=b"test disk image"):
    tag = f"macos-v{version}"
    name = f"AvaNevis-{version}-macOS-{architecture}-Pilot.dmg"
    return {
        "tag_name": tag, "prerelease": True, "assets": [{
            "name": name, "browser_download_url": f"{DOWNLOAD}{tag}/{name}",
            "size": len(content), "digest": "sha256:" + hashlib.sha256(content).hexdigest(),
        }],
    }


class MacOSUpdateTests(unittest.TestCase):
    def test_release_is_specific_to_platform_architecture_channel_and_digest(self):
        arm = release("arm64")
        self.assertIsNone(candidate(arm, "1.9.7", True, mac_arch="x86_64"))
        self.assertIsNone(candidate(arm, "1.9.7", True))
        self.assertIsNone(candidate(arm, "1.9.8", True, mac_arch="arm64"))
        self.assertIsNone(candidate(arm, "1.9.7", False, mac_arch="arm64"))
        self.assertIsNotNone(candidate(arm, "1.9.7", True, mac_arch="arm64"))
        arm["assets"][0]["digest"] = None
        self.assertIsNone(candidate(arm, "1.9.7", True, mac_arch="arm64"))

    def test_downloads_and_serves_a_verified_disk_image_with_its_release_filename(self):
        content = b"test disk image"
        real_client = httpx.Client
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with patch("macos_update.platform.machine", return_value="arm64"):
                updater = MacOSUpdate(root / "profile", root, "1.9.7")

            def serve(request):
                if request.url.host == "api.github.com":
                    return httpx.Response(200, json=[release("x86_64", "9.0.0"), release("arm64", content=content)])
                return httpx.Response(200, content=content)

            with patch("windows_update.httpx.Client", side_effect=lambda **kwargs: real_client(
                transport=httpx.MockTransport(serve), **kwargs,
            )):
                updater._check()
                self.assertEqual(updater.public()["version"], "1.9.8")
                updater._download(updater.item)
            with patch.multiple(app, MACOS_PRODUCT=True, updater=updater):
                client = app.app.test_client()
                download = client.get("/api/update/download")
                self.assertEqual(download.status_code, 200)
                self.assertEqual(download.data, content)
                self.assertIn("AvaNevis-1.9.8-macOS-arm64-Pilot.dmg", download.headers["Content-Disposition"])
                download.close()
                updater.setup.write_bytes(b"damaged")
                self.assertEqual(client.get("/api/update/download").status_code, 409)

    def test_whats_new_is_shown_after_replacing_app_and_can_be_acknowledged(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            profile = root / "profile"
            self.assertEqual(MacOSUpdate(profile, root, "1.9.7").whats_new(), [])
            (root / "release_notes.json").write_text(
                '{"version":"1.9.8","changes":["New output"]}', encoding="utf-8"
            )
            updated = MacOSUpdate(profile, root, "1.9.8")
            self.assertEqual(updated.whats_new(), ["New output"])
            updated.acknowledge_changes("1.9.8")
            self.assertEqual(MacOSUpdate(profile, root, "1.9.8").whats_new(), [])
