from __future__ import annotations

import json
import tempfile
import threading
import unittest
import xml.etree.ElementTree as ET
from io import BytesIO
from pathlib import Path
from urllib.parse import unquote
from unittest.mock import patch
from zipfile import ZipFile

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
        # Unit tests run in a clean source checkout without a multi-GB model
        # download. Use disposable files for the development catalog probe.
        models = Path(self.enterContext(tempfile.TemporaryDirectory()))
        for key in ("nava-ct2", "givia-persian-turbo"):
            directory = models / key
            directory.mkdir()
            files = whisper_app.CATALOG[key]["files"]
            for name in files:
                (directory / name).write_bytes(b"fixture")
            self.enterContext(patch.dict(files, {name: (len(b"fixture"), digest)
                                                 for name, (_, digest) in files.items()}))
            self.enterContext(patch.dict(whisper_app.MODEL_SPECS[key], path=directory))

    def test_installed_ct2_truncated_weight_is_not_offered(self):
        with patch.object(whisper_app, "PRODUCT_HOME", "isolated-test"):
            for key, spec in whisper_app.MODEL_SPECS.items():
                self.assertTrue(whisper_app.model_is_available(key))
                (spec["path"] / "model.bin").write_bytes(b"short")
                self.assertFalse(whisper_app.model_is_available(key))

    def test_home_and_system_endpoints(self) -> None:
        home = self.client.get("/")
        self.assertEqual(home.status_code, 200)
        self.assertNotIn('value="large-v3"', home.get_data(as_text=True))
        self.assertRegex(home.get_data(as_text=True), r">جیوا</option>")
        self.assertRegex(home.get_data(as_text=True), r">نوا</option>")
        self.assertIn('id="model"', home.get_data(as_text=True))
        system = self.client.get("/api/system")
        self.assertEqual(system.status_code, 200)
        self.assertEqual(system.json["model"], "givia-persian-turbo")
        self.assertEqual(system.json["compute_type"], "int8")
        self.assertEqual({model["key"] for model in system.json["models"]}, {"givia-persian-turbo", "nava-ct2"})
        self.assertTrue(all(model["available"] for model in system.json["models"]))

    def test_markdown_uses_edited_text_and_groups_sentences_without_metadata(self) -> None:
        text = 'این جملهٔ اول است. عدد 4.2 را بخوانید. جملهٔ سوم؟ جملهٔ چهارم. «جملهٔ پنجم.» جملهٔ ششم.\nبند دستی.'
        job = dict(SAMPLE_JOB, edited_text=text, status="interrupted")
        self.assertEqual(
            whisper_app.markdown_for(job),
            'این جملهٔ اول است. عدد 4.2 را بخوانید. جملهٔ سوم؟ جملهٔ چهارم. «جملهٔ پنجم.»\n\nجملهٔ ششم.\n\nبند دستی.\n',
        )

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

    def test_completed_conversation_download_has_distinct_content_and_filename(self) -> None:
        conversation = {
            "speakers": [{"id": "s1", "name": "نگین"}],
            "merges": [],
            "rows": [{"start": 2.4, "speaker": "s1", "text": "سلام."}],
        }
        job = dict(SAMPLE_JOB, edited_text="متن اصلاح‌شده.", conversation=conversation)
        with patch.object(whisper_app, "jobs", {job["id"]: job}):
            route = "/api/jobs/qa-sample/download/md"
            plain = self.client.get(route)
            speakers = self.client.get(route, query_string={"view": "conversation"})
        self.assertEqual(plain.get_data(as_text=True), "متن اصلاح‌شده.\n")
        self.assertEqual(speakers.get_data(as_text=True), "[00:00:02.4] نگین — سلام.\n")
        self.assertIn("آزمون فارسی.md", unquote(plain.headers["Content-Disposition"]))
        self.assertIn("آزمون فارسی - تفکیک گویندگان.md", unquote(speakers.headers["Content-Disposition"]))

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
                self.assertEqual(markdown.get_data(as_text=True), SAMPLE_JOB["transcript"] + "\n")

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

    def test_history_saves_all_text_and_keeps_it_after_queue_deletion_and_restart(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with patch.multiple(whisper_app, PRODUCT_HOME=str(root), JOBS_DIR=root,
                                VIEW_FILE=root / "workspace.json", jobs={}), \
                    patch.object(whisper_app.executor, "submit"):
                batch = self.client.post("/api/batches", data={
                    "files": [(BytesIO(b"first"), "first.wav"), (BytesIO(b"second"), "second.wav"),
                              (BytesIO(b"silence"), "silence.wav")],
                }).json
                first, second, silence = [item["id"] for item in batch["jobs"]]
                self.assertTrue(self.client.get("/api/system").json["transcription_active"])
                self.assertEqual(self.client.put(f"/api/history/{first}").status_code, 409)
                whisper_app.update_job(first, status="completed", transcript="First transcript")
                whisper_app.update_job(second, status="completed", transcript="Second transcript")
                whisper_app.update_job(silence, status="completed", transcript="")
                self.assertFalse(self.client.get("/api/system").json["transcription_active"])
                history = {item["id"]: item for item in self.client.get("/api/history").json}
                self.assertEqual(set(history), {first, second})
                first_saved_at = history[first]["history_saved_at"]

                saved_url = f"/api/history/{first}"
                self.assertEqual(self.client.put(saved_url).status_code, 204)
                self.assertEqual(self.client.put(saved_url).status_code, 204)
                stored = self.client.get(f"/api/jobs/{first}").json
                self.assertEqual(stored["history_saved_at"], first_saved_at)

                # Older builds wrote completed transcripts with a null history timestamp.
                whisper_app.jobs[second]["history_saved_at"] = None
                whisper_app.persist_job(whisper_app.jobs[second])
                whisper_app.jobs.clear()
                whisper_app.load_saved_jobs()
                self.assertEqual({item["id"] for item in self.client.get("/api/history").json}, {first, second})
                self.assertEqual(self.client.delete(f"/api/batches/{batch['id']}").status_code, 204)

                whisper_app.jobs.clear()
                whisper_app.load_saved_jobs()
                self.assertEqual(self.client.get(f"/api/batches/{batch['id']}").status_code, 404)
                for job_id, transcript in [(first, "First transcript"), (second, "Second transcript")]:
                    self.assertEqual(self.client.get(f"/api/jobs/{job_id}/media").status_code, 404)
                    self.assertEqual(self.client.get(f"/api/jobs/{job_id}").json["transcript"], transcript)
                self.assertEqual(self.client.get(f"/api/jobs/{first}/download/md").status_code, 200)
                self.assertEqual(self.client.get(f"/api/jobs/{silence}").status_code, 404)
                self.assertEqual(self.client.delete(f"/api/jobs/{first}").status_code, 204)
                self.assertEqual([item["id"] for item in self.client.get("/api/history").json], [second])
                self.assertFalse((root / first).exists())

    def test_names_and_model_metadata_stay_separate_for_the_same_uploaded_file(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with (
                patch.multiple(whisper_app, PRODUCT_HOME=str(root), USER_ROOT=root, JOBS_DIR=root,
                               VIEW_FILE=root / "workspace.json", jobs={}),
                patch.object(whisper_app.executor, "submit"),
                patch.object(whisper_app, "model_is_available", return_value=True),
            ):
                ids = []
                for model, seconds in (("nava-ct2", 6.25), ("givia-persian-turbo", 2.12)):
                    response = self.client.post("/api/batches", data={
                        "model": model, "files": [(BytesIO(b"same audio"), "same.wav")],
                    })
                    self.assertEqual(response.status_code, 202)
                    job_id = response.json["jobs"][0]["id"]
                    ids.append(job_id)
                    whisper_app.update_job(job_id, status="completed", transcript=f"Text from {model}",
                                           transcription_seconds=seconds)
                first, second = ids
                self.assertEqual(self.client.get("/api/system").json["pending_title"]["id"], first)
                url = f"/api/history/{first}/title"
                self.assertEqual(self.client.put(url, json={"title": "a\nb"}).status_code, 400)
                named = self.client.put(url, json={"title": " First result "}).json
                self.assertEqual(named["title"], "First result")
                self.assertEqual(named["pending_title"]["id"], second)
                default = self.client.put(f"/api/history/{second}/title", json={"title": ""}).json
                self.assertEqual(default, {"title": "same.wav", "pending_title": None})
                whisper_app.jobs.clear()
                whisper_app.load_saved_jobs()
                history = {item["id"]: item for item in self.client.get("/api/history").json}
                self.assertEqual([history[id_]["title"] for id_ in ids], ["First result", "same.wav"])
                self.assertEqual([history[id_]["model_label"] for id_ in ids], ["نوا", "جیوا"])
                self.assertEqual([history[id_]["transcription_seconds"] for id_ in ids], [6.25, 2.12])
                self.assertEqual(self.client.get(f"/api/jobs/{first}").json["original_name"], "same.wav")
                self.assertIn('"First result.md"',
                              self.client.get(f"/api/jobs/{first}/download/md").headers["Content-Disposition"])

    def test_edits_persist_and_drive_all_downloads_without_touching_original(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            job = dict(SAMPLE_JOB, history_title="گزارش جلسه")
            job_id = job["id"]
            url = f"/api/jobs/{job_id}"
            with patch.multiple(whisper_app, JOBS_DIR=root, jobs={job_id: job}):
                (root / job_id).mkdir()
                text = "گزارش اصلاح‌شده (Word 42)\n\nEnglish paragraph"
                change = {"text": text, "revision": 0}
                self.assertEqual(self.client.put(f"{url}/transcript", json=change).json["revision"], 1)
                self.assertEqual(self.client.put(f"{url}/transcript", json=change).json["revision"], 1)
                self.assertEqual(self.client.put(f"{url}/transcript", json=dict(change, text="stale")).status_code, 409)
                self.assertEqual(job["transcript"], SAMPLE_JOB["transcript"])
                self.assertEqual(job["segments"], SAMPLE_JOB["segments"])
                whisper_app.jobs.clear()
                whisper_app.load_saved_jobs()
                self.assertEqual(self.client.get(url).json["transcript"], text)
                responses = {extension: self.client.get(f"{url}/download/{extension}")
                             for extension in ("md", "pdf", "docx")}
                for extension, response in responses.items():
                    self.assertEqual(response.status_code, 200)
                    self.assertIn(f"گزارش جلسه.{extension}", unquote(response.headers["Content-Disposition"]))
                self.assertEqual(responses["md"].get_data(as_text=True), text + "\n")
                self.assertTrue(responses["pdf"].data.startswith(b"%PDF"))
                self.assertEqual(responses["docx"].mimetype, whisper_app.DOCX_MIME)
                with ZipFile(BytesIO(responses["docx"].data)) as document:
                    self.assertIsNone(document.testzip())
                    body = ET.fromstring(document.read("word/document.xml"))
                ns = {"w": "http://schemas.openxmlformats.org/wordprocessingml/2006/main"}
                paragraphs = body.findall("w:body/w:p", ns)
                self.assertEqual(["".join(node.itertext()) for node in paragraphs], text.split("\n\n"))
                for paragraph, expected_font in zip(paragraphs, ("B Lotus", "Times New Roman"), strict=True):
                    # Preserve the right margin for both lines. The Latin line
                    # needs LTR reading order to keep its punctuation in place.
                    rtl = expected_font == "B Lotus"
                    self.assertEqual(paragraph.find("w:pPr/w:bidi", ns) is not None, rtl)
                    self.assertEqual(paragraph.find("w:pPr/w:jc", ns).get(f"{{{ns['w']}}}val"),
                                     "start" if rtl else "right")
                    properties = paragraph.find("w:r/w:rPr", ns)
                    self.assertEqual(set(properties.find("w:rFonts", ns).attrib.values()), {expected_font})
                    self.assertEqual(properties.find("w:sz", ns).get(f"{{{ns['w']}}}val"), "28")
                    self.assertEqual(properties.find("w:szCs", ns).get(f"{{{ns['w']}}}val"), "28")
                self.assertEqual(self.client.put(f"{url}/transcript", json={"text": "", "revision": 1}).status_code, 200)
                self.assertEqual(self.client.get(url).json["transcript"], "")
                self.assertEqual(self.client.get(f"{url}/download/md").data, b"")

    def test_cancel_keeps_all_finished_segments_and_distinguishes_no_text(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with patch.multiple(whisper_app, PRODUCT_HOME=str(root), JOBS_DIR=root,
                                VIEW_FILE=root / "workspace.json", jobs={}), \
                    patch.object(whisper_app.executor, "submit"), \
                    patch.object(whisper_app, "get_model"), patch.object(whisper_app, "release_model"):
                batch = self.client.post("/api/batches", data={
                    "model": "nava-ct2",
                    "files": [(BytesIO(b"first"), "first.wav"), (BytesIO(b"second"), "second.wav")],
                }).json
                first, second = [item["id"] for item in batch["jobs"]]

                def segments():
                    yield whisper_app.TranscriptSegment(0, 2, "First segment")
                    yield whisper_app.TranscriptSegment(2, 4, "Second segment")
                    self.assertEqual(self.client.post(f"/api/jobs/{first}/cancel").status_code, 200)
                    yield whisper_app.TranscriptSegment(4, 6, "Arrives after cancel")

                with patch.object(whisper_app, "transcribe_nava", return_value=(segments(), 8)):
                    whisper_app.run_transcription(first)
                self.assertEqual(self.client.post(f"/api/jobs/{second}/cancel").status_code, 200)
                whisper_app.run_transcription(second)

                whisper_app.jobs.clear()
                whisper_app.load_saved_jobs()
                jobs = self.client.get(f"/api/batches/{batch['id']}").json["jobs"]
                self.assertEqual([item["has_partial_text"] for item in jobs], [True, False])
                result = self.client.get(f"/api/jobs/{first}").json
                self.assertEqual(result["status"], "cancelled")
                self.assertEqual(result["transcript"], "First segment Second segment")
                self.assertEqual(result["processed_seconds"], 4)
                self.assertEqual([item["id"] for item in self.client.get("/api/history").json], [first])
                self.assertEqual(self.client.get(f"/api/jobs/{first}/download/pdf").status_code, 200)
                with self.client.get(f"/api/jobs/{first}/media") as media:
                    self.assertEqual(media.data, b"first")
                self.assertEqual(self.client.get(f"/api/jobs/{second}/download/md").status_code, 409)

    def test_confirmed_exit_stops_queue_and_saves_current_partial_result(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with patch.multiple(whisper_app, PRODUCT_HOME=str(root), JOBS_DIR=root,
                                VIEW_FILE=root / "workspace.json", jobs={}, stopping=False), \
                    patch.object(whisper_app.executor, "submit"), \
                    patch.object(whisper_app, "get_model") as get_model, \
                    patch.object(whisper_app, "release_model"), \
                    patch.object(whisper_app.threading, "Timer") as timer:
                batch = self.client.post("/api/batches", data={
                    "model": "nava-ct2",
                    "files": [(BytesIO(b"first"), "first.wav"), (BytesIO(b"second"), "second.wav")],
                }).json
                first, second = [item["id"] for item in batch["jobs"]]

                def segments():
                    yield whisper_app.TranscriptSegment(0, 3, "Save before exiting")
                    response = self.client.post("/api/exit")
                    self.assertEqual(response.status_code, 409)
                    self.assertTrue(response.json["confirm_exit"])
                    timer.assert_not_called()
                    self.assertEqual(self.client.post("/api/exit", json={"confirmed": True}).status_code, 200)
                    timer.return_value.start.assert_called_once()
                    yield whisper_app.TranscriptSegment(3, 6, "Arrives after exit")

                with patch.object(whisper_app, "transcribe_nava", return_value=(segments(), 8)):
                    whisper_app.run_jobs([first, second])
                get_model.assert_called_once()
                self.assertEqual(self.client.get(f"/api/jobs/{first}").json["transcript"], "Save before exiting")
                self.assertEqual(self.client.get(f"/api/jobs/{second}").json["status"], "cancelled")
                self.assertEqual([item["id"] for item in self.client.get("/api/history").json], [first])


if __name__ == "__main__":
    unittest.main()

