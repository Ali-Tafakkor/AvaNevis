"""Desktop queue browser and view persistence in an isolated product profile."""

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import app


class WorkspaceArchiveTests(unittest.TestCase):
    older = "a" * 32
    newer = "b" * 32

    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.multiple(
            app, PRODUCT_HOME=str(root), USER_ROOT=root, JOBS_DIR=root / "jobs",
            VIEW_FILE=root / "workspace.json", jobs={}, stopping=False, LAUNCH_TOKEN="",
        ))
        self.client = app.app.test_client()

    def add(self, name, batch=None, index=0, status="completed", **extra):
        key = f"{len(app.jobs) + 1:032x}"
        date = "2026-12-28T12:00:00+00:00" if batch == self.newer else "2026-12-27T12:00:00+00:00"
        job = dict(
            id=key, original_name=name, created_at=date, status=status, stage="", progress=0,
            history_saved_at=date if status == "completed" else None, duration_seconds=3,
            processed_seconds=0, eta_seconds=None, preview="private preview", error=None,
            requested_model=app.TINYASR_MODEL_KEY, transcript="private transcript",
            upload_path=str(app.JOBS_DIR / key / name), **extra,
        )
        if batch is not None:
            job.update(batch_id=batch, batch_index=index)
        app.jobs[key] = job
        return key

    def select(self, body):
        return self.client.put("/api/workspace", json=body).status_code

    def test_archive_summarizes_by_queue_order_without_content_or_paths(self):
        self.assertEqual(self.client.get("/api/batches").json, [])
        self.add("single.wav", self.older)
        self.add("second.wav", self.newer, 1, "queued")
        self.add("first.wav", self.newer, history_title="جلسه", diarization={"status": "running"})
        self.add("third.wav", self.newer, 2, "failed")
        self.add("live.wav", live_recording=True)
        self.add("typing.wav", direct_application="Example")
        result = self.client.get("/api/batches")
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        self.assertEqual(result.json, [
            dict(id=self.newer, title="جلسه", created_at="2026-12-28T12:00:00+00:00",
                 active=2, done=1, count=3),
            dict(id=self.older, title="single.wav", created_at="2026-12-27T12:00:00+00:00",
                 active=0, done=1, count=1),
        ])
        self.assertFalse(app.VIEW_FILE.exists())

    def test_name_and_batch_match_across_history_queue_and_archive(self):
        key = self.add("first.wav", self.newer, history_title_pending=True)
        self.add("second.wav", self.newer, 1, "queued")
        live = self.add("live.wav", live_recording=True)
        self.add("typing.wav", direct_application="Example")
        app.job_file(key).parent.mkdir(parents=True)
        url = "/api/batches/" + self.newer
        self.assertEqual(self.client.get(url).json["pending_title"]["batch_id"], self.newer)
        result = self.client.put(f"/api/history/{key}/title", json={"title": "  یادداشت  "})
        self.assertEqual(result.status_code, 200)
        data = self.client.get(url).json
        self.assertIsNone(data["pending_title"])
        self.assertEqual(data["jobs"][0]["history_title"], "یادداشت")
        self.assertEqual(self.client.get("/api/batches").json[0]["title"], "یادداشت")
        history = {row["id"]: row for row in self.client.get("/api/history").json}
        self.assertEqual(set(history), {key, live})
        self.assertEqual(history[key]["batch_id"], self.newer)
        self.assertEqual(history[key]["title"], "یادداشت")
        self.assertIsNone(history[live]["batch_id"])
        self.assertEqual(history[live]["title"], "live.wav")
        for row in history.values():
            self.assertFalse({"upload_path", "transcript", "preview", "edited_text"} & row.keys())

    def test_open_single_or_queue_and_close_without_modifying_jobs(self):
        key = self.add("one.wav", self.older)
        active = self.add("working.wav", self.newer, status="transcribing")
        live = self.add("live.wav", live_recording=True)
        media = Path(app.jobs[key]["upload_path"])
        media.parent.mkdir(parents=True)
        media.write_bytes(b"test audio")
        for body, saved in [
            ({"job": live, "batch": None}, {"job": live}),
            ({"job": key, "batch": self.older}, {"job": key, "batch": self.older}),
            ({"job": None, "batch": self.newer}, {"batch": self.newer}),
            ({"job": None, "batch": None}, {}),
        ]:
            with self.subTest(body=body):
                self.assertEqual(self.select(body), 204)
                self.assertEqual(json.loads(app.VIEW_FILE.read_text("utf-8")), saved)
                self.assertEqual(app.read_view(), saved)
        self.assertEqual(set(app.jobs), {key, active, live})
        self.assertEqual(app.jobs[active]["status"], "transcribing")
        self.assertEqual(media.read_bytes(), b"test audio")
        self.assertEqual(len(self.client.get("/api/batches").json), 2)

    def test_invalid_and_shutdown_requests_leave_selection_intact(self):
        key = self.add("one.wav", self.older)
        self.add("two.wav", self.newer)
        self.assertEqual(self.select({"job": key}), 204)
        self.assertEqual(self.select([]), 400)
        for body in [
            {}, {"job": None}, {"batch": None}, {"batch": self.older},
            {"job": key, "batch": self.newer}, {"job": "missing", "batch": None},
            {"job": None, "batch": "missing"}, {"job": None, "batch": []},
            {"job": {}, "batch": self.older},
        ]:
            with self.subTest(body=body):
                self.assertEqual(self.select(body), 409)
                self.assertEqual(app.read_view(), {"job": key})
        with patch.object(app, "stopping", True):
            self.assertEqual(self.select({"batch": None, "job": None}), 409)
            self.assertEqual(self.select({"batch": self.newer, "job": None}), 409)
        self.assertEqual(app.read_view(), {"job": key})

    def test_archive_and_selection_require_desktop_and_local_session(self):
        self.add("one.wav", self.older)
        body = {"batch": self.older, "job": None}
        with patch.object(app, "PRODUCT_HOME", None):
            self.assertEqual(self.client.get("/api/batches").status_code, 404)
            self.assertEqual(self.select(body), 404)
        with patch.multiple(app, LAUNCH_TOKEN="isolated-test", local_address="http://localhost"):
            self.assertEqual(self.client.get("/api/batches").status_code, 403)
            self.assertEqual(self.select(body), 403)
            self.assertEqual(self.client.get("/open", query_string={"key": app.LAUNCH_TOKEN}).status_code, 302)
            self.assertEqual(self.client.get("/api/batches").status_code, 200)
            self.assertEqual(self.client.get("/api/batches", headers={"Sec-Fetch-Site": "cross-site"}).status_code, 403)
            self.assertEqual(self.select(body), 204)

    def test_two_desktop_engines_can_share_a_browser_profile(self):
        primary = "http://127.0.0.1:7861"
        alternate = "http://127.0.0.1:49824"

        def visit(address, token, *, launch=False):
            with patch.multiple(app, LAUNCH_TOKEN=token, local_address=address):
                if launch:
                    reply = self.client.get("/open", base_url=address, query_string={"key": token})
                    self.assertEqual(reply.status_code, 302)
                    self.assertIn("HttpOnly", reply.headers["Set-Cookie"])
                    self.assertIn("SameSite=Lax", reply.headers["Set-Cookie"])
                return self.client.get("/api/batches", base_url=address).status_code

        self.assertEqual(visit(primary, "profile-one", launch=True), 200)
        self.assertEqual(visit(alternate, "profile-two"), 403)
        self.assertEqual(visit(alternate, "profile-two", launch=True), 200)
        self.assertEqual(visit(primary, "profile-one"), 200)
        # A fresh engine on a reused port requires a fresh launch.
        self.assertEqual(visit(primary, "restarted"), 403)
        self.assertEqual(visit(primary, "restarted", launch=True), 200)
        self.assertEqual(visit(alternate, "profile-two"), 200)


if __name__ == "__main__":
    unittest.main()
