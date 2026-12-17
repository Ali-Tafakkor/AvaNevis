"""Check and download verified macOS disk images from the public Pilot channel."""

import platform

from windows_update import PackageUpdate


class MacOSUpdate(PackageUpdate):
    installer_name = "update.dmg"
    version_marker_name = "installed-macos-version.json"

    def __init__(self, root, install, version, diagnostic=None):
        self.mac_arch = platform.machine()
        super().__init__(root, install, version, diagnostic=diagnostic)
