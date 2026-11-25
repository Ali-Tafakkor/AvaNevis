from __future__ import annotations

import json
import tempfile
import threading
import unittest
from io import BytesIO
from pathlib import Path
from unittest.mock import patch

import app as whisper_app


SAMPLE_JOB = {
    "id": "qa-sample",
    "original_name": "آزمون فارسی.wav",
    "file_size": 12345,
    "requested_language": "fa",
    "requested_model": "givia-persian-turbo",
    "model_label": "Givia Persian Turbo (large-v3-turbo)",
    "status": "completed",
    "stage": "تکمیل شد",
    "progress": 100,
    "eta_seconds": 0,
    "processed_seconds": 9.4,
    "duration_seconds": 9.4,
    "detected_language": "fa",
    "language_probability": 0.995,
    "transcription_seconds": 6.2,
    "preview": "این یک آزمون خروجی فارسی است.",
    "transcript": "این یک آزمون خروجی فارسی است. The number is 42.",
    "segments": [
        {"start": 0.0, "end": 4.2, "text": "این یک آزمون خروجی فارسی است."},
        {"start": 4.2, "end": 9.4, "text": "The number is 42."},
    ],
    "error": None,
    "created_at": "2026-09-14T08:00:00+00:00",
    "updated_at": "2026-09-14T08:00:10+00:00",
    "started_at": "2026-09-14T08:00:01+00:00",
    "finished_at": "2026-09-14T08:00:10+00:00",
    "upload_path": "",
    "cancel_event": threading.Event(),
}


class AppTests(unittest.TestCase):
    def setUp(self) -> None:
        whisper_app.app.config.update(TESTING=True)
        self.client = whisper_app.app.test_client()

    def test_home_and_system_endpoints(self) -> None:
        home = self.client.get("/")
        self.assertEqual(home.status_code, 200)
        self.assertNotIn('value="large-v3"', home.get_data(as_text=True))
        self.assertIn("Givia Persian Turbo", home.get_data(as_text=True))
        self.assertIn("Nava CT2", home.get_data(as_text=True))
        self.assertIn('id="model"', home.get_data(as_text=True))
        system = self.client.get("/api/system")
        self.assertEqual(system.status_code, 200)
        self.assertEqual(system.json["model"], "givia-persian-turbo")
        self.assertEqual(system.json["compute_type"], "int8")
        self.assertEqual({model["key"] for model in system.json["models"]}, {"givia-persian-turbo", "nava-ct2"})
        self.assertTrue(all(model["available"] for model in system.json["models"]))

    def test_markdown_contains_timestamps_and_persian(self) -> None:
        markdown = whisper_app.markdown_for(SAMPLE_JOB)
        self.assertIn("این یک آزمون خروجی فارسی است", markdown)
        self.assertIn("[00:00:00 - 00:00:04]", markdown)
        self.assertIn("Givia Persian Turbo", markdown)

    def test_unknown_model_is_rejected(self) -> None:
        response = self.client.post(
            "/api/jobs",
            data={
                "file": (BytesIO(b"not-empty"), "sample.wav"),
                "model": "unknown-model",
                "language": "fa",
            },
            content_type="multipart/form-data",
        )
        self.assertEqual(response.status_code, 400)
        self.assertIn("مدل", response.json["error"])

    def test_pdf_is_generated(self) -> None:
        result = whisper_app.pdf_for(SAMPLE_JOB)
        self.assertTrue(result.startswith(b"%PDF"))
        self.assertGreater(len(result), 10_000)

    def test_completed_job_downloads(self) -> None:
        with whisper_app.jobs_lock:
            whisper_app.jobs[SAMPLE_JOB["id"]] = dict(SAMPLE_JOB)
        markdown = self.client.get("/api/jobs/qa-sample/download/md")
        pdf = self.client.get("/api/jobs/qa-sample/download/pdf")
        self.assertEqual(markdown.status_code, 200)
        self.assertEqual(pdf.status_code, 200)
        self.assertIn("text/markdown", markdown.content_type)
        self.assertEqual(pdf.content_type, "application/pdf")
        with whisper_app.jobs_lock:
            whisper_app.jobs.pop(SAMPLE_JOB["id"], None)

    def test_retired_model_result_keeps_original_label(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            saved = dict(SAMPLE_JOB, requested_model="large-v3", model_label=None)
            saved.pop("cancel_event")
            path = root / saved["id"] / "job.json"
            path.parent.mkdir()
            path.write_text(json.dumps(saved), encoding="utf-8")
            with patch.object(whisper_app, "JOBS_DIR", root), patch.object(whisper_app, "jobs", {}):
                whisper_app.load_saved_jobs()
                job = self.client.get("/api/jobs/qa-sample").json
                self.assertEqual(job["requested_model"], "large-v3")
                self.assertEqual(job["model_label"], "Faster-Whisper large-v3")
                markdown = self.client.get("/api/jobs/qa-sample/download/md")
                self.assertEqual(markdown.status_code, 200)
                self.assertIn("Faster-Whisper large-v3", markdown.get_data(as_text=True))

    def test_batch_keeps_job_order_and_results_after_reloading(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.object(whisper_app, "jobs", {}), \
                patch.object(whisper_app, "JOBS_DIR", Path(directory)), \
                patch.object(whisper_app.executor, "submit") as submit:
            names = ["third.wav", "first.wav", "second.wav"]
            response = self.client.post(
                "/api/batches", data={"files": [(BytesIO(b"audio"), name) for name in names]}
            )
            self.assertEqual(response.status_code, 202)
            batch = response.json
            ids = [job["id"] for job in batch["jobs"]]
            submit.assert_called_once_with(whisper_app.run_jobs, ids)
            self.assertEqual([job["original_name"] for job in batch["jobs"]], names)
            self.assertNotIn("transcript", batch["jobs"][0])

            for name, job_id in zip(names, ids, strict=True):
                whisper_app.update_job(job_id, status="completed", transcript=f"Text from {name}")
            whisper_app.jobs.clear()
            whisper_app.load_saved_jobs()

            saved = self.client.get(f"/api/batches/{batch['id']}").json
            self.assertEqual([job["id"] for job in saved["jobs"]], ids)
            for name, job_id in zip(names, ids, strict=True):
                job = self.client.get(f"/api/jobs/{job_id}").json
                self.assertEqual(job["transcript"], f"Text from {name}")

    def test_empty_file_rolls_back_entire_batch(self) -> None:
        with tempfile.TemporaryDirectory() as directory, patch.object(whisper_app, "jobs", {}), \
                patch.object(whisper_app, "JOBS_DIR", Path(directory)), \
                patch.object(whisper_app.executor, "submit") as submit:
            response = self.client.post(
                "/api/batches", data={"files": [(BytesIO(b"audio"), "good.wav"), (BytesIO(), "empty.wav")]}
            )
            self.assertEqual(response.status_code, 400)
            submit.assert_not_called()
            self.assertFalse(whisper_app.jobs)
            self.assertEqual(list(Path(directory).iterdir()), [])


if __name__ == "__main__":
    unittest.main()

