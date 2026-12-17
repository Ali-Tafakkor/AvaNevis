"""Check and download verified Ubuntu packages from the public Pilot channel."""

import platform

from windows_update import PackageUpdate


class LinuxUpdate(PackageUpdate):
    installer_name = "update.deb"
    version_marker_name = "installed-linux-version.json"

    def __init__(self, root, install, version, diagnostic=None):
        self.linux_arch = platform.machine()
        super().__init__(root, install, version, diagnostic=diagnostic)
