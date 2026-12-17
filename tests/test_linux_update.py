import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import httpx

import app
from linux_update import LinuxUpdate
from windows_update import DOWNLOAD, candidate


class LinuxUpdateTests(unittest.TestCase):
    def test_selects_and_serves_only_the_verified_amd64_deb(self):
        version = "2.0.1"
        tag = f"linux-v{version}"
        name = f"avanevis-pilot_{version}_amd64.deb"
        content = b"!<arch>\nexample data"
        entry = {"tag_name": tag, "prerelease": True, "assets": [{
            "name": name, "browser_download_url": f"{DOWNLOAD}{tag}/{name}",
            "size": len(content), "digest": "sha256:" + hashlib.sha256(content).hexdigest(),
        }]}
        self.assertIsNone(candidate(entry, "1.9.4", True, linux_arch="aarch64"))
        self.assertIsNone(candidate(entry, "1.9.4", True, mac_arch="x86_64"))
        self.assertIsNone(candidate(entry, "1.9.4", False, linux_arch="x86_64"))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with patch("linux_update.platform.machine", return_value="x86_64"):
                updater = LinuxUpdate(root / "profile", root, "1.9.4")
            mock = httpx.MockTransport(lambda request: httpx.Response(200, json=[entry])
                                       if request.url.host == "api.github.com" else httpx.Response(200, content=content))
            real = httpx.Client
            with patch("windows_update.httpx.Client", side_effect=lambda **args: real(transport=mock, **args)):
                updater._check()
                self.assertEqual(updater.public()["version"], version)
                updater._download(updater.item)
            with patch.multiple(app, LINUX_PRODUCT=True, WINDOWS_PRODUCT=False, updater=updater):
                client = app.app.test_client()
                self.assertEqual(client.post("/api/update", json={"action": "install", "confirmed": True}).status_code, 400)
                download = client.get("/api/update/download")
                self.assertEqual(download.data, content)
                self.assertIn(name, download.headers["Content-Disposition"])
                download.close()
                updater.setup.write_bytes(b"corrupt")
                self.assertEqual(client.get("/api/update/download").status_code, 409)
