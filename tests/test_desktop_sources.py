"""Read-only inventory checks and deliberately synthetic source candidates."""
import hashlib
from io import BytesIO
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile


ROOT = Path(__file__).resolve().parents[1]
with patch.object(sys, "path", [str(ROOT / "packaging"), *sys.path]):
    import desktop_sources as sources


class DesktopSourcesTests(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.sample = {"app.py": b"demo = True\n", "static/a.css": b"* {}"}
        self.expected = {k: (len(v), hashlib.sha256(v).digest()) for k, v in self.sample.items()}

    def test_inventory_leaves_out_private_project_state(self):
        unix = set(sources.source_paths("unix"))
        windows = set(sources.source_paths("windows"))
        both = set(sources.inventory(ROOT, "all"))
        self.assertEqual(unix | windows, both)
        self.assertTrue({"static/eslimi-light.webp", "static/eslimi-dark.webp", "packaging/desktop_payload.py",
                         "packaging/product_start.py", "LICENSE", "THIRD_PARTY_NOTICES.md"} <= windows & unix)
        self.assertIn("packaging/linux/launcher.py", unix - windows)
        self.assertIn("packaging/tinyasr_cuda/projection.cu", windows - unix)
        self.assertTrue(all(not name.startswith((".", "tmp/", "models/", "dist/", "mobile/", "data/", "logs/"))
                            for name in both))
        self.assertFalse({"PROJECT_STATUS.md", "AGENTS.md", "support/wrangler.toml", "endpoint"} & both)
        with self.assertRaises(ValueError):
            sources.source_paths("unknown")

    def test_tree_detects_missing_changed_unlisted_and_repo_metadata(self):
        for name, body in self.sample.items():
            path = self.home / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(body)
        sources.verify_tree(self.home, self.expected)
        for extra in (".env", "static/debug.js", "recording.wav", "endpoint"):
            with self.subTest(extra=extra):
                path = self.home / extra
                path.write_bytes(b"synthetic data")
                with self.assertRaises(ValueError):
                    sources.verify_tree(self.home, self.expected)
                path.unlink()
        (self.home / ".git").mkdir()
        with self.assertRaises(ValueError):
            sources.verify_tree(self.home, self.expected)
        (self.home / ".git").rmdir()
        changed = self.home / "static/a.css"
        changed.write_bytes(b"a {}")
        with self.assertRaises(ValueError):
            sources.verify_tree(self.home, self.expected)
        changed.unlink()
        with self.assertRaises(ValueError):
            sources.verify_tree(self.home, self.expected)

    def test_zip_verification_uses_content_and_paths_without_extraction(self):
        def sample_zip(items, comment=b""):
            data = BytesIO()
            with zipfile.ZipFile(data, "w") as archive, warnings.catch_warnings():
                warnings.filterwarnings("ignore", message="Duplicate name:")
                for name, body in items:
                    archive.writestr(name, body)
                archive.comment = comment
            data.seek(0)
            return data

        root = "AvaNevis-0.0.1/"
        entries = [(root + name, body) for name, body in self.sample.items()]
        sources.verify_zip(sample_zip(entries), self.expected, "0.0.1")
        link = zipfile.ZipInfo(root + "app.py")
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        for items in (entries[:-1], entries + entries[:1], entries + [(root + "logs/trace.log", b"private")],
                      entries + [("../outside", b"test")], entries[:1] + [(entries[1][0], b"a {}")],
                      [(link, entries[0][1]), entries[1]]):
            with self.subTest(names=len(items)), self.assertRaises(ValueError):
                sources.verify_zip(sample_zip(items), self.expected, "0.0.1")
        with self.assertRaises(ValueError):
            sources.verify_zip(sample_zip(entries), self.expected, "0.0.2")
        with self.assertRaises(ValueError):
            sources.verify_zip(sample_zip(entries, b"private note"), self.expected, "0.0.1")

    def test_credential_in_an_approved_source_stops_review(self):
        secret = "github_pat_" + "Z" * 36
        (self.home / "app.py").write_text(secret, encoding="utf-8")
        with patch.object(sources, "source_paths", return_value=["app.py"]), self.assertRaises(ValueError) as error:
            sources.inventory(self.home, "all")
        self.assertNotIn(secret, str(error.exception))
