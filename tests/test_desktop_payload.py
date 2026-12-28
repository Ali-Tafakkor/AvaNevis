"""Packaging checks use disposable directories. No download or installer is produced."""
import hashlib
import importlib.machinery
import plistlib
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import httpx
import desktop_download

ROOT = Path(__file__).resolve().parents[1]
with patch.object(sys, "path", [str(ROOT / "packaging"), *sys.path]):
    import desktop_payload as payload
    import build_windows


class DesktopPayloadTests(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def write(self, name, data=b""):
        path = self.work / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    def test_build_cache_recovers_503_and_skips_validated_dependencies(self):
        target = self.work / "new-cache" / "input.bin"
        digest = hashlib.sha256(b"input").hexdigest()
        replies = iter([httpx.Response(503), httpx.Response(200, content=b"input")])
        client = httpx.Client(transport=httpx.MockTransport(lambda request: next(replies)))
        with patch.object(desktop_download, "DELAYS", (0, 0)), patch.object(
            build_windows.httpx, "Client", return_value=client
        ) as create:
            for _ in range(2):
                build_windows.cache_build_input("https://example.test/test", target, 5, digest)
        create.assert_called_once()
        self.assertEqual(list(target.parent.iterdir()), [target])
        self.assertEqual(target.read_bytes(), b"input")

    def test_invalid_build_inputs_cannot_replace_the_cache(self):
        target = self.write("cache/input.bin", b"earlier")
        digest = hashlib.sha256(b"input").hexdigest()
        for bad, error in [
            (httpx.Response(200, content=b"wrong"), SystemExit),
            (httpx.Response(200, content=b"oversized"), desktop_download.InvalidDownload),
            (httpx.Response(302, headers={"Location": "https://other.invalid/file"}), desktop_download.InvalidDownload),
            (httpx.Response(404), httpx.HTTPStatusError),
        ]:
            client = httpx.Client(transport=httpx.MockTransport(lambda request: bad))
            with self.subTest(error=error), patch.object(build_windows.httpx, "Client", return_value=client):
                with self.assertRaises(error):
                    build_windows.cache_build_input("https://example.test/test", target, 5, digest)
                self.assertEqual(target.read_bytes(), b"earlier")
                self.assertEqual(list(target.parent.iterdir()), [target])

    def test_mac_image_detach_retries_only_if_busy(self):
        with patch.object(sys, "path", [str(ROOT / "packaging"), *sys.path]):
            from macos import build as mac
        busy = subprocess.CalledProcessError(16, "hdiutil")
        mount = self.work / "mount"
        image = self.write("writable.dmg")
        status = plistlib.dumps({"images": [
            {"image-path": str(self.work / "other.dmg"), "system-entities": [{"dev-entry": "/dev/disk1"}]},
            {"image-path": str(image), "system-entities": [
                {"dev-entry": "/dev/disk2"}, {"dev-entry": "/dev/disk2s1"}, {"dev-entry": "/dev/disk3"}]},
        ]})
        info = self.enterContext(patch.object(mac.subprocess, "check_output", return_value=status))
        with patch.object(mac.time, "sleep") as sleep, patch.object(
            mac.subprocess, "run", side_effect=[busy, busy, None]
        ) as run:
            mac.detach_build_volume(mount, image)
            self.assertEqual(run.call_count, 3)
            self.assertEqual(sleep.call_count, 2)
            self.assertEqual(run.call_args_list[0].args[0], ["hdiutil", "detach", str(mount)])
            run.assert_called_with(["hdiutil", "detach", "/dev/disk2"], check=True, timeout=120)
            info.assert_called_with(["hdiutil", "info", "-plist"], timeout=60)
        with patch.object(mac.time, "sleep") as sleep, patch.object(
            mac.subprocess, "run", side_effect=subprocess.CalledProcessError(1, "hdiutil")
        ), self.assertRaises(subprocess.CalledProcessError):
            mac.detach_build_volume(mount, image)
        sleep.assert_not_called()
        with patch.object(mac.time, "sleep"), patch.object(mac.subprocess, "run", side_effect=busy) as run:
            with self.assertRaises(subprocess.CalledProcessError):
                mac.detach_build_volume(mount, image)
            self.assertEqual(run.call_count, 4)

    def test_detach_recognizes_completed_eject_without_touching_other_images(self):
        with patch.object(sys, "path", [str(ROOT / "packaging"), *sys.path]):
            from macos import build as mac
        image = self.write("writable.dmg")
        mount = self.work / "mount"
        busy = subprocess.CalledProcessError(16, "hdiutil")
        unrelated = {"image-path": str(self.work / "other.dmg"), "system-entities": [{"dev-entry": "/dev/disk2"}]}
        ours = {"image-path": str(image), "system-entities": [{"dev-entry": "/dev/disk4"}]}
        self.enterContext(patch.object(mac.time, "sleep"))
        with patch.object(mac.subprocess, "check_output", return_value=plistlib.dumps({"images": [unrelated]})), \
                patch.object(mac.subprocess, "run", side_effect=busy) as run:
            mac.detach_build_volume(mount, image)
            self.assertEqual(run.call_count, 1)
        with patch.object(mac.subprocess, "check_output", side_effect=[
                plistlib.dumps({"images": [unrelated, ours]}), plistlib.dumps({"images": [unrelated]})]), \
                patch.object(mac.subprocess, "run", side_effect=[busy, subprocess.CalledProcessError(1, "hdiutil")]) as run:
            mac.detach_build_volume(mount, image)
            self.assertEqual(run.call_args.args[0][-1], "/dev/disk4")
        for ambiguous in ([ours, ours], [{"image-path": str(image), "system-entities": [{"dev-entry": "/dev/disk0s2"}]}]):
            with patch.object(mac.subprocess, "check_output", return_value=plistlib.dumps({"images": ambiguous})), \
                    patch.object(mac.subprocess, "run", side_effect=busy) as run, self.assertRaises(RuntimeError):
                mac.detach_build_volume(mount, image)
            self.assertEqual(run.call_count, 1)

    def test_mac_installer_copy_detaches_before_launch_and_rejects_existing_app(self):
        with patch.object(sys, "path", [str(ROOT / "packaging"), *sys.path]):
            from macos import build as mac
        image = self.write("installer.dmg")
        target = self.work / "AvaNevis Pilot.app"
        with patch.object(mac.subprocess, "run") as run:
            mac.copy_test_app(image, target)
            attach, copy, detach, verify = [c.args[0] for c in run.call_args_list]
            self.assertEqual(attach[:3], ["hdiutil", "attach", "-readonly"])
            self.assertEqual(attach[-1], str(image))
            mount = Path(attach[attach.index("-mountpoint") + 1])
            self.assertEqual(copy, ["/usr/bin/ditto", str(mount / "AvaNevis Pilot.app"), str(target)])
            self.assertEqual(detach, ["hdiutil", "detach", str(mount)])
            self.assertEqual(verify, ["codesign", "--verify", "--deep", "--strict", str(target)])
        with patch.object(mac.subprocess, "run", side_effect=[None, OSError("copy failed"), None]) as run, \
                self.assertRaises(OSError):
            mac.copy_test_app(image, target)
        self.assertEqual(run.call_args.args[0][:2], ["hdiutil", "detach"])
        target.mkdir()
        with patch.object(mac.subprocess, "run") as run, self.assertRaises(FileExistsError):
            mac.copy_test_app(image, target)
        run.assert_not_called()

    def test_platform_manifests_and_sourceless_imports(self):
        for platform in ("linux", "macos", "windows"):
            if platform == "windows" and not (ROOT / "cuda_projection.py").is_file():
                continue  # Unix-only source archive.
            with self.subTest(platform=platform):
                folder = self.work / platform
                payload.stage_application(ROOT, folder, platform)
                self.assertFalse(list(folder.rglob("*.py")))
                self.assertEqual((folder / "static/vendor").is_dir(), platform == "windows")
                for name in ("eslimi-dark.webp", "eslimi-light.webp", "fonts/OFL-Vazirmatn.txt"):
                    self.assertTrue((folder / "static" / name).is_file())
                self.assertTrue((folder / "THIRD_PARTY_NOTICES.md").is_file())
                self.assertTrue((folder / ("AvaNevis-LICENSE.txt" if platform == "windows" else "LICENSE")).is_file())
                for source, output in payload.module_paths(platform):
                    spec = importlib.machinery.PathFinder.find_spec(output.stem, [str((folder / output).parent)])
                    self.assertIsInstance(spec.loader, importlib.machinery.SourcelessFileLoader)
                    self.assertEqual(spec.loader.get_code(output.stem).co_filename, output.with_suffix(".py").as_posix())
                self.assertEqual((folder / "launcher.pyc").exists(), platform != "windows")

    def test_private_artifacts_rejected_before_bundling(self):
        payload.stage_application(ROOT, self.work, "linux")
        # No executable is built. Only exercise inventory checks for the native dependencies.
        for name in ("support.json", "tinyasr-runtime/LICENSE", "tinyasr-runtime/SOURCE.txt",
                     "tinyasr-runtime/tinyasr.wasm", "tinyasr-runtime/tinyasr-mt.wasm",
                     "tinyasr-runtime/libtinyasr.so", "libraries/certifi/cacert.pem", "libraries/example.py",
                     "libraries/example/.dylibs/library.dylib"):
            self.write(name)
        payload.verify_payload(self.work, "linux")
        for name in ("app.py", "Launcher.cs", "static/debug.js", "templates/test.html", "static/app.js.map",
                     "libraries/direct_url.json", "libraries/test.pdb", "libraries/app.py", "static/private.env", "support/log.txt",
                     "static/fonts/personal.woff2", "libraries/.env", "libraries/.git/config"):
            with self.subTest(name=name):
                artifact = self.write(name)
                with self.assertRaises(ValueError):
                    payload.verify_payload(self.work, "linux")
                artifact.unlink()
                if artifact.parent.name == ".git":
                    artifact.parent.rmdir()
        (self.work / "static/eslimi-light.webp").unlink()
        with self.assertRaisesRegex(ValueError, "Missing desktop"):
            payload.verify_payload(self.work, "linux")

    def test_allowlisted_files_cannot_reference_secrets_or_source_maps(self):
        # Build invalid fixture strings here so the test source itself passes
        # the same publication checks as the other first-party modules.
        for content in (b"//# " + b"sourceMappingURL=app.js.map", b"/*# " + b"sourceMappingURL=data:application/json */",
                        b"ghp_" + b"x"*36, b"-----BEGIN " + b"OPENSSH PRIVATE KEY-----",
                        b"https://" + b"user:secret@example.com"):
            with self.subTest(marker=content[:4]):
                with self.assertRaises(ValueError) as error:
                    payload.check_content(self.write("approved.js", content))
                self.assertNotIn(content.decode("ascii"), str(error.exception))

    def test_copy_only_named_files_without_traversal(self):
        source = self.write("src/index.html", b"ok").parent
        self.write("src/debug.html")
        outside = self.write("secret.txt")
        payload.copy_files(source, self.work / "out", ("index.html",))
        self.assertEqual([p.name for p in (self.work / "out").iterdir()], ["index.html"])
        for bad in (outside, "../secret.txt"):
            with self.assertRaises(ValueError):
                payload.checked_file(source, bad)

    def test_rejects_embedded_local_build_paths_and_windows_secrets(self):
        examples = {"app.pyc": str(ROOT / "app.py").encode(),
                    "settings.js": (ROOT / "static").as_posix().encode(),
                    "launcher.exe": ("github_pat_" + "b"*36).encode("utf-16le")}
        for name, content in examples.items():
            with self.subTest(name=name), self.assertRaises(ValueError) as error:
                payload.check_content(self.write(name, content))
            self.assertNotIn(str(ROOT), str(error.exception))
            self.assertNotIn("b"*36, str(error.exception))

    def test_unix_wheel_staging_skips_build_host_wrappers_only(self):
        self.write("wheels/bin/hf", b"#!/temporary/build/location/python")
        self.write("wheels/example/bin/helper")
        self.write("wheels/example/__init__.py")
        self.write("wheels/example.dist-info/LICENSE")
        target = self.work / "libraries"
        payload.stage_unix_libraries(self.work / "wheels", target)
        self.assertFalse((target / "bin").exists())
        self.assertTrue((target / "example/bin/helper").is_file())
        self.assertTrue((target / "example/__init__.py").is_file())
        self.assertTrue((target / "example.dist-info/LICENSE").is_file())
        self.assertTrue((self.work / "wheels/bin/hf").is_file())

    def test_windows_dependency_copy_omits_local_origin_and_maps(self):
        filenames = ("package/init.py", "package-1.dist-info/LICENSE", "package-1.dist-info/direct_url.json",
                     "package/dev.js.map", "package/app.pdb")
        for name in filenames:
            self.write(".venv/Lib/site-packages/" + name)
        dist = SimpleNamespace(metadata={"Name": "package"}, version="1", requires=[], files=list(map(Path, filenames)))
        target = self.work / "libraries"
        with patch.object(build_windows, "ROOT", self.work), patch.object(build_windows.metadata, "distribution", return_value=dist):
            build_windows.copy_dependencies(target)
        self.assertEqual({p.relative_to(target).as_posix() for p in target.rglob("*") if p.is_file()}, set(filenames[:2]))

    def test_model_artifacts_include_only_archives_just_created(self):
        self.write("models/nava/model.bin", b"test")
        self.write("Nava-LICENSE.txt", b"license")
        catalog = {
            "nava-ct2": {"files": {"model.bin": (4, hashlib.sha256(b"test").hexdigest())},
                         "archive": "test.zip", "source": "local", "license": "test"},
            "unrelated": {"github": True, "archive": "other.zip"},
        }
        with patch.multiple(build_windows, ROOT=self.work, SOURCES=self.work, CATALOG=catalog, MODELS={"nava-ct2": "nava"}):
            self.assertEqual(build_windows.package_models(self.work), [self.work / "test.zip"])
