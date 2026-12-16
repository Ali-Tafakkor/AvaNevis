"""Check and download verified macOS disk images from the public Pilot channel."""

import hashlib
import os
import platform

from runtime_support import read_json, write_json
from windows_update import ReleaseUpdate, UpdateError


class MacOSUpdate(ReleaseUpdate):
    installer_name = "update.dmg"

    def __init__(self, root, install, version, diagnostic=None):
        self.mac_arch = platform.machine()
        super().__init__(root, install, version, pilot=True, diagnostic=diagnostic)
        self.version_marker = self.folder / "installed-macos-version.json"
        previous = read_json(self.version_marker).get("version")
        if previous != version:
            try:
                write_json(self.version_marker, {"version": version, "upgraded": bool(previous)})
            except OSError:
                self.report("failed", "install", "io_error")

    def whats_new(self):
        with self.lock:
            marker = read_json(self.version_marker)
            seen = read_json(self.folder / "release-notes-seen.json").get("version")
            return self.changes if marker.get("upgraded") and marker.get("version") == self.version and seen != self.version else []

    def open_verified_image(self):
        """Return a verified open file and its published filename for browser download."""
        with self.lock:
            if self.state != "ready" or not self.item:
                raise UpdateError("ابتدا تصویر دیسک نسخهٔ تازه را دریافت کنید.")
            image = None
            try:
                image = self.setup.open("rb")
                if (os.fstat(image.fileno()).st_size != self.item["size"]
                        or hashlib.file_digest(image, "sha256").hexdigest() != self.item["sha256"]):
                    raise UpdateError("تصویر دیسک سالم نیست. دوباره دریافتش کنید.")
                image.seek(0)
                return image, self.item["name"]
            except (OSError, UpdateError) as error:
                if image is not None:
                    image.close()
                self.state = "error"
                self.message = "تصویر دیسک در دسترس نیست یا سالم نیست. دوباره دریافتش کنید."
                self.report("failed", "verify", "invalid_package")
                raise UpdateError(self.message) from error
