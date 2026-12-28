"""Recording titles and post-recording diarization, with a disposable profile."""

import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import patch
from urllib.parse import unquote

import app
import runtime_support as runtime


class LiveNamingTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.client = app.app.test_client()
        self.enterContext(patch.multiple(
            app, PRODUCT_HOME=str(root), WINDOWS_PRODUCT=True, DIARIZATION_PRODUCT=True,
            USER_ROOT=root, JOBS_DIR=root, VIEW_FILE=root / "workspace.json",
            jobs={}, stopping=False, uploads_active=0, reports=None,
        ))
        self.enterContext(patch.dict(app.MODEL_SPECS, {
            key: {"path": root / key, "label": key} for key in runtime.LIVE_MODELS
        }))
        self.enterContext(patch.object(app, "model_is_available", return_value=True))
        self.enterContext(patch.object(app.model_setup, "status", return_value={"state": "idle"}))
        self.enterContext(patch.object(app.executor, "submit"))

    def record(self, *, model=runtime.TINYASR_MODEL_KEY, language="fa", direct=False, text="سلام"):
        options = {"model": model, "language": language}
        if direct:
            options["direct_application"] = "Example editor"
        result = self.client.post("/api/live", json=options)
        self.assertEqual(result.status_code, 201)
        key = result.json["id"]
        endpoint = "/api/live/" + key
        self.assertIsNone(self.client.get(endpoint).json["pending_title"])
        self.assertEqual(self.client.post(endpoint + "/finish").status_code, 204)
        with wave.open(str(app.job_media(app.jobs[key])), "wb") as stream:
            stream.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            stream.writeframes(bytes(32000))
        now = app.utc_now()
        app.update_job(key, status="completed", transcript=text, finished_at=now,
                       history_saved_at=now, duration_seconds=1.0, transcription_seconds=0.1)
        return key

    def name(self, key, title):
        return self.client.put(f"/api/history/{key}/title", json={"title": title})

    def check_download(self, key, route, expected):
        with self.client.get(f"/api/jobs/{key}/{route}") as result:
            self.assertEqual(result.status_code, 200)
            self.assertIn(expected, unquote(result.headers["Content-Disposition"]))
            if "media" in route:
                self.assertEqual(result.data[:4], b"RIFF")

    def test_title_applies_to_audio_and_all_text_exports_after_restart(self):
        key = self.record()
        pending = self.client.get("/api/live/" + key).json["pending_title"]
        self.assertTrue(pending["live_recording"])
        self.assertEqual(pending["id"], key)
        self.assertTrue(pending["original_name"].endswith(".wav"))
        app.jobs.clear()
        app.load_saved_jobs()
        self.assertEqual(app.pending_result_title()["id"], key)
        self.assertEqual(self.name(key, "  گفتگوی اول ").json["title"], "گفتگوی اول")
        # A late retry from an earlier request cannot replace the accepted title.
        self.assertEqual(self.name(key, "").json["title"], "گفتگوی اول")
        app.jobs.clear()
        app.load_saved_jobs()
        self.assertIsNone(app.pending_result_title())
        self.assertEqual(self.client.get("/api/history").json[0]["title"], "گفتگوی اول")
        self.check_download(key, "media?download=1", "گفتگوی اول.wav")
        for ext in ("pdf", "docx", "md"):
            self.check_download(key, "download/" + ext, "گفتگوی اول." + ext)

    def test_failed_title_is_retryable_and_later_dialog_is_for_its_own_recording(self):
        first = self.record()
        second = self.record(text="")
        self.assertEqual(self.client.get("/api/live/" + second).json["pending_title"]["id"], second)
        self.assertEqual(self.name(first, "bad\nname").status_code, 400)
        with patch.object(app, "persist_job", side_effect=OSError):
            self.assertEqual(self.name(first, "تلاش اول").status_code, 503)
        self.assertTrue(app.jobs[first]["history_title_pending"])
        self.assertTrue(app.job_media(app.jobs[first]).exists())
        self.assertEqual(self.name(first, "آزمون/جلسه").json["pending_title"]["id"], second)
        self.check_download(first, "media?download=1", "آزمون-جلسه.wav")
        self.assertEqual(self.name(second, "").json["title"], app.jobs[second]["original_name"])
        self.assertIsNone(self.client.get("/api/live/" + second).json["pending_title"])

    def test_direct_and_cancelled_recordings_never_prompt(self):
        key = self.record(direct=True)
        self.assertIsNone(self.client.get("/api/live/" + key).json["pending_title"])
        self.assertEqual(self.client.get("/api/history?mode=direct").json[0]["title"], "Example editor")
        self.assertNotIn("diarization_mode", self.client.get("/api/jobs/" + key).json)
        result = self.client.post("/api/live", json={"model": runtime.TINYASR_MODEL_KEY})
        key = result.json["id"]
        self.client.post("/api/live/" + key + "/cancel")
        app.finish_cancelled_job(key)
        self.assertIsNone(app.pending_result_title())

    def test_persian_recording_requires_consent_for_separate_word_timed_copy(self):
        english = self.record(language="en")
        self.assertNotIn("diarization_mode", self.client.get("/api/jobs/" + english).json)
        for model in runtime.LIVE_MODELS:
            with self.subTest(model=model):
                key = self.record(model=model)
                self.name(key, "گفتار")
                path = "/api/jobs/" + key
                self.assertEqual(self.client.get(path).json["diarization_mode"], "retranscribe")
                options = {"speaker_limit": 1}
                route = path + "/diarization"
                self.assertEqual(self.client.post(route, json=options).status_code, 409)
                options["retranscribe"] = True
                with patch.object(app, "model_is_available", return_value=False):
                    self.assertEqual(self.client.post(route, json=options).status_code, 409)
                result = self.client.post(route, json=options)
                self.assertEqual(result.status_code, 202)
                copy = result.json["id"]
                self.assertNotEqual(copy, key)
                self.assertEqual(self.client.post(route, json=options).json["id"], copy)
                self.assertEqual(app.jobs[copy]["requested_model"], runtime.TINYASR_MODEL_KEY)
                self.assertFalse(app.jobs[copy].get("live_recording"))
                self.assertEqual(app.jobs[key]["history_title"], "گفتار")
                self.assertEqual(app.jobs[key]["transcript"], "سلام")
                self.assertTrue(app.job_media(app.jobs[key]).exists())
                app.update_job(copy, status="completed", transcript="سلام", words=[])
                self.assertEqual(self.client.get("/api/jobs/" + copy).json["diarization_mode"], "words")


if __name__ == "__main__":
    unittest.main()
