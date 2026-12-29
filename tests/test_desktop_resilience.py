"""Regression checks for interrupted recordings, queue persistence, and history recovery."""
import json
import tempfile
import unittest
from io import BytesIO
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile
from xml.etree import ElementTree

import app
import runtime_support as runtime


class DesktopResilienceTests(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.client = app.app.test_client()
        self.enterContext(patch.multiple(
            app, PRODUCT_HOME=str(self.home), ISOLATE_INFERENCE=True,
            USER_ROOT=self.home, JOBS_DIR=self.home, VIEW_FILE=self.home / "workspace.json",
            jobs={}, stopping=False, uploads_active=0, reports=runtime.Reports(self.home, self.home, "3.0.0"),
        ))
        self.enterContext(patch.object(app, "model_is_available", return_value=True))
        self.enterContext(patch.object(app.model_setup, "status", return_value={"state": "idle"}))
        self.submit = self.enterContext(patch.object(app.executor, "submit"))
        self.content = b"audio that must survive"

    def upload(self):
        response = self.client.post("/api/batches", data={
            "files": (BytesIO(self.content), "جلسه.wav"), "model": "nava-ct2", "language": "fa",
        })
        self.assertEqual(response.status_code, 202)
        return response.json["jobs"][0]["id"]

    def reload(self):
        app.jobs.clear()
        app.load_saved_jobs()

    def test_clean_profile_ignores_models_missing_from_the_platform_catalog(self):
        available = {"nava-ct2": {"path": self.home}, "givia-persian-turbo": {"path": self.home}}
        with patch.object(app, "MODEL_SPECS", available), patch.object(app, "DEFAULT_MODEL_KEY", "givia-persian-turbo"):
            app.model_is_available.side_effect = lambda key: bool(available[key].get("ready"))
            self.assertEqual(app.selected_default_model(), "givia-persian-turbo")
            available["nava-ct2"]["ready"] = True
            self.assertEqual(app.selected_default_model(), "nava-ct2")

    def test_only_installed_persian_base_works_without_overwriting_user_choice(self):
        old, new = app.GOYA_BASES
        ready = {new}
        path = self.home / "goya-base.json"
        with patch.object(app, "goya_base_ready", side_effect=lambda key: key in ready):
            self.assertEqual(app.goya_base(), new)
            self.assertFalse(path.exists())
            self.assertEqual(app.goya_package_for("fa"), new)
            self.assertEqual(app.goya_package_for("en"), old)
            ready.add(old)
            self.assertEqual(app.goya_base(), old)
            runtime.write_json(path, {"base": new})
            ready.remove(new)
            self.assertEqual(app.goya_base(), old)
            self.assertEqual(runtime.read_json(path), {"base": new})
            ready.add(new)
            self.assertEqual(app.goya_base(), new)

    def test_manual_text_for_silent_file_can_be_named_once_and_reopened(self):
        key = self.upload()
        app.update_job(key, status="completed", transcript="", finished_at=app.utc_now())
        self.assertFalse(app.pending_result_title())
        self.assertFalse(self.client.get("/api/history").json)
        api = f"/api/jobs/{key}/transcript"
        self.assertFalse(self.client.put(api, json={"text": " ", "revision": 0}).json["history_saved_at"])
        self.assertTrue(self.client.put(api, json={"text": "متن", "revision": 1}).json["history_saved_at"])
        self.assertEqual(app.pending_result_title()["id"], key)
        title = f"/api/history/{key}/title"
        self.assertEqual(self.client.put(title, json={"title": "عنوان"}).json["title"], "عنوان")
        self.assertEqual(self.client.put(api, json={"text": "ادامه", "revision": 2}).status_code, 200)
        self.reload()
        self.assertFalse(app.pending_result_title())
        self.assertEqual(self.client.get("/api/history").json[0]["title"], "عنوان")
        self.assertEqual(self.client.get(f"/api/jobs/{key}").json["transcript"], "ادامه")

    def test_incomplete_package_backup_needs_confirmation_and_idle_queue(self):
        key = app.TINYASR_MODEL_KEY
        folder = self.home / "models" / key
        folder.mkdir(parents=True)
        (folder / "en-fa.tzf.gz").write_bytes(b"partial")
        (folder / "user-note").write_bytes(b"keep")
        setup = app.ModelSetup({key: folder}, lambda *_: None)
        self.addCleanup(setup.worker.shutdown)
        url = "/api/setup/backup"
        request = {"key": key, "confirmed": True}
        with patch.object(app, "model_setup", setup):
            self.assertTrue(setup.catalog()[key]["incomplete"])
            for value in (False, None, "true", 1):
                self.assertEqual(self.client.post(url, json=dict(request, confirmed=value)).status_code, 400)
            self.assertEqual(self.client.post(url, json=dict(request, key="invalid")).status_code, 409)
            setup.update(state="working")
            self.assertEqual(self.client.post(url, json=request).status_code, 409)
            setup.update(state="idle")
            with patch.object(app, "stopping", True):
                self.assertEqual(self.client.post(url, json=request).status_code, 409)
            with patch.object(Path, "rename", side_effect=PermissionError()):
                self.assertEqual(self.client.post(url, json=request).status_code, 409)
            self.assertTrue(folder.is_dir())
            reply = self.client.post(url, json=request)
            self.assertEqual(reply.status_code, 200)
            backup = folder.parent / reply.json["backup"]
            self.assertFalse(folder.exists())
            self.assertFalse(setup.catalog()[key]["incomplete"])
            self.assertEqual(backup.parent, folder.parent)
            self.assertEqual((backup / "en-fa.tzf.gz").read_bytes(), b"partial")
            self.assertEqual((backup / "user-note").read_bytes(), b"keep")
            self.assertEqual(self.client.post(url, json=request).status_code, 409)

    def test_complete_or_linked_model_cannot_be_moved_as_incomplete(self):
        key = app.NAVA_MODEL_KEY
        folder = self.home / key
        folder.mkdir()
        setup = app.ModelSetup({key: folder}, lambda *_: None)
        self.addCleanup(setup.worker.shutdown)
        with patch.dict(app.CATALOG, {key: {"files": {"model.bin": (8, "")}}}):
            blob = folder / "model.bin"
            blob.write_bytes(b"partial")
            self.assertFalse(app.catalog_files_ready(folder, key))
            self.assertEqual(setup.incomplete_directory(key), folder)
            for method in ("is_symlink", "is_junction"):
                with patch.object(Path, method, return_value=True), self.assertRaises(app.SetupError):
                    setup.backup_incomplete(key)
            blob.write_bytes(b"complete")
            self.assertTrue(app.catalog_files_ready(folder, key))
            with self.assertRaises(app.SetupError):
                setup.backup_incomplete(key)
            self.assertEqual(blob.read_bytes(), b"complete")

    def test_temporary_sharing_violation_does_not_lose_edits(self):
        key = self.upload()
        app.update_job(key, status="completed", transcript="first")
        previous = Path.replace
        failures = []

        def guarded(path, destination):
            if destination == app.job_file(key) and not failures:
                failures.append(True)
                raise PermissionError("temporarily locked")
            return previous(path, destination)

        with patch.object(Path, "replace", guarded):
            response = self.client.put(f"/api/jobs/{key}/transcript", json={"text": "ویرایش دوم", "revision": 0})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(failures, [True])
        self.reload()
        self.assertEqual(app.result_text(app.jobs[key]), "ویرایش دوم")
        self.assertFalse(list(app.job_file(key).parent.glob("*.tmp")))

    def test_history_identifies_the_actual_engine_even_after_installing_a_successor(self):
        with patch.object(app, "RIZEH_PRODUCT", True):
            for model, package, expected in (
                (app.GIVIA_MODEL_KEY, app.GIVIA_MODEL_KEY, "جیوا v3"),
                (app.GIVIA_MODEL_KEY, app.GIVIA_V5_PACKAGE, "جیوا v5"),
                (app.SHENAVA_MODEL_KEY, app.SHENAVA_MODEL_KEY, "شنوا کوچیک ۱٫۰"),
                (app.SHENAVA_MODEL_KEY, app.SHENAVA_RIZEH_PACKAGE, "شنوا ریزه ۱٫۶"),
            ):
                key = self.upload()
                app.update_job(key, status="completed", transcript="نمونه", requested_model=model,
                               inference_package=package)
                self.reload()
                self.assertEqual(self.client.get("/api/jobs/" + key).json["model_label"], expected)

    def test_interrupted_live_retry_reads_recorded_file_instead_of_reopening_microphone(self):
        key = self.upload()
        stream = runtime.LiveAudio()
        stream.finished.set()
        app.update_job(key, status="interrupted", live_recording=True, live_input=stream,
                       transcript="پیش از وقفه", finished_at=app.utc_now(), file_size=0)
        seen = []

        def consume(payload, *args, **kwargs):
            seen.append(payload["action"])
            yield {"kind": "loaded"}
            yield {"kind": "audio", "duration": 3.0}
            yield {"kind": "segment", "text": "نتیجه", "start": 0.0, "end": 3.0}
            yield {"kind": "done", "duration": 3.0}

        result = self.client.post(f"/api/jobs/{key}/retry")
        self.assertEqual(result.status_code, 202)
        self.assertEqual(self.client.get("/api/system").json["transcription_active"], True)
        with patch.object(runtime, "worker_events", side_effect=consume):
            app.run_transcription(key)
        self.assertEqual(seen, ["convert"])
        self.assertEqual(app.job_media(app.jobs[key]).read_bytes(), self.content)
        self.assertEqual(app.jobs[key]["file_size"], len(self.content))
        self.assertTrue(app.jobs[key]["live_recording"])
        self.assertEqual(self.client.post(f"/api/live/{key}/cancel").status_code, 404)
        self.assertEqual(len(self.client.get("/api/history").json), 2)

    def test_crash_in_middle_of_utf8_character_recovers_all_complete_lines(self):
        key = self.upload()
        line = json.dumps(dict(text="سطر سالم", start=0, end=2), ensure_ascii=False).encode()
        app.checkpoint_file(key).write_bytes(line + b'\n{"text":"\xd8')
        self.reload()
        self.assertEqual(app.jobs[key]["transcript"], "سطر سالم")
        self.assertTrue(app.jobs[key]["history_saved_at"])
        self.assertTrue(app.can_retry_job(app.jobs[key]))
        self.reload()
        self.assertEqual(app.jobs[key]["transcript"], "سطر سالم")

    def test_bad_checkpoint_record_does_not_hide_the_entire_job(self):
        key = self.upload()
        app.checkpoint_file(key).write_bytes(
            b'{"start":0,"end":2,"text":"kept"}\n{"start":1,"end":null,"text":[]}\n')
        self.reload()
        self.assertEqual(app.jobs[key]["transcript"], "kept")
        self.assertEqual(app.jobs[key]["status"], "interrupted")

    def test_failed_history_save_during_queue_deletion_keeps_media_for_retry(self):
        key = self.upload()
        app.update_job(key, status="completed", transcript="متن مهم", finished_at=app.utc_now())
        batch = app.jobs[key]["batch_id"]
        media = app.job_media(app.jobs[key])
        with patch.object(app, "persist_job", side_effect=OSError("disk full")):
            self.assertEqual(self.client.delete(f"/api/batches/{batch}").status_code, 500)
        self.assertEqual(media.read_bytes(), self.content)
        self.reload()
        self.assertEqual(app.jobs[key]["batch_id"], batch)
        self.assertEqual(self.client.delete(f"/api/batches/{batch}").status_code, 204)
        self.assertFalse(media.exists())
        self.reload()
        self.assertNotIn("batch_id", app.jobs[key])
        self.assertEqual(app.jobs[key]["transcript"], "متن مهم")

    def test_locked_recording_does_not_detach_queue_item_after_restart(self):
        key = self.upload()
        app.update_job(key, status="completed", transcript="نگهداری", finished_at=app.utc_now())
        batch = app.jobs[key]["batch_id"]
        media = app.job_media(app.jobs[key])
        original = Path.unlink

        def locked(path, *args, **kwargs):
            if path == media:
                raise PermissionError("locked for playback")
            return original(path, *args, **kwargs)
        with patch.object(Path, "unlink", locked):
            self.assertEqual(self.client.delete(f"/api/batches/{batch}").status_code, 500)
        self.reload()
        self.assertEqual(app.jobs[key]["batch_id"], batch)
        self.assertEqual(media.read_bytes(), self.content)

    def test_workspace_io_error_does_not_strand_accepted_batch_or_retry(self):
        with patch.object(app, "remember_view", side_effect=OSError("read only view")):
            key = self.upload()
            app.update_job(key, status="interrupted", finished_at=app.utc_now())
            self.assertEqual(self.client.post(f"/api/jobs/{key}/retry").status_code, 202)
        self.assertEqual(self.submit.call_count, 2)
        self.assertEqual(app.jobs[key]["status"], "queued")

    def test_retry_cannot_overwrite_a_previous_partial_archive(self):
        key = self.upload()
        when = app.utc_now()
        for content in ("قسمت اول", "قسمت بعد"):
            app.update_job(key, status="interrupted", transcript=content, finished_at=when)
            self.assertEqual(self.client.post(f"/api/jobs/{key}/retry").status_code, 202)
        self.reload()
        self.assertEqual({job["transcript"] for job in app.jobs.values() if job.get("history_saved_at")},
                         {"قسمت اول", "قسمت بعد"})

    def test_confirmed_exit_preserves_queued_media_without_inventing_a_result(self):
        queued = self.upload()
        current = self.upload()
        app.jobs[current]["pending_segments"] = [{"text": "آغاز", "start": 0.0, "end": 1.0}]
        with patch.object(app.threading, "Timer"), patch.object(app, "setup_worker_stop"):
            self.assertEqual(self.client.post("/api/exit").status_code, 409)
            self.assertEqual(self.client.post("/api/exit", json={"confirmed": True}).status_code, 200)
        self.reload()
        app.stopping = False
        self.assertEqual([row["id"] for row in self.client.get("/api/history").json], [current])
        for key in (queued, current):
            job = app.jobs[key]
            self.assertTrue(app.can_retry_job(job))
            self.assertEqual(app.job_media(job).read_bytes(), self.content)
            self.assertEqual(self.client.post(f"/api/jobs/{key}/retry").status_code, 202)

    def test_cancelled_retry_keeps_original_recording_until_explicit_queue_deletion(self):
        key = self.upload()
        app.update_job(key, status="interrupted", live_recording=True, transcript="پیش از وقفه")
        route = f"/api/jobs/{key}"
        self.assertEqual(self.client.post(route + "/retry").status_code, 202)
        self.assertEqual(self.client.post(route + "/cancel").status_code, 200)
        app.run_transcription(key)
        self.reload()
        job = app.jobs[key]
        media = app.job_media(job)
        self.assertTrue(self.client.get(route).json["can_retry"])
        self.assertEqual(media.read_bytes(), self.content)
        self.assertEqual(self.client.delete("/api/batches/" + job["batch_id"]).status_code, 204)
        self.assertFalse(media.exists())
        self.assertEqual(len(self.client.get("/api/history").json), 1)

    def test_bad_optional_fields_in_one_saved_job_do_not_break_other_queues(self):
        valid = self.upload()
        app.update_job(valid, status="completed", transcript="normal")
        key = self.upload()
        app.update_job(key, status="completed", transcript="بازیابی", history_saved_at=42,
                       created_at={}, batch_index="2", history_title=["damaged"])
        self.reload()
        for route in ["/api/history", "/api/batches", "/api/batches/" + app.jobs[valid]["batch_id"]]:
            self.assertEqual(self.client.get(route).status_code, 200)
        self.assertEqual(self.client.get(f"/api/jobs/{key}/download/md").data.decode().strip(), "بازیابی")

    def test_missing_legacy_dates_and_empty_conversation_preserve_the_recorded_text(self):
        healthy, old = self.upload(), self.upload()
        app.update_job(healthy, status="completed", transcript="تازه")
        app.update_job(old, status="completed", created_at=None, history_saved_at="bad date",
                       transcript="صدای پیشین", live_recording=True, conversation_plain=None, words=None)
        self.reload()
        self.assertEqual([item["id"] for item in self.client.get("/api/jobs").json], [healthy, old])
        self.assertEqual(self.client.get("/api/system").json["last_batch"], app.jobs[healthy]["batch_id"])
        rows = {item["id"]: item for item in self.client.get("/api/history").json}
        self.assertTrue(rows[old]["has_text"])
        self.assertNotIn("words", app.jobs[old])
        self.assertEqual(self.client.get(f"/api/jobs/{old}/download/md").data.decode().strip(), "صدای پیشین")

    def test_recent_jobs_check_media_only_for_the_twenty_visible_entries(self):
        for i in range(35):
            key = f"{i:032x}"
            app.jobs[key] = dict(id=key, original_name="صدا.wav", transcript="متن",
                                 status="completed", created_at=f"2026-12-01T10:{i:02}:00Z")
        with patch.object(app, "job_media", wraps=app.job_media) as media:
            response = self.client.get("/api/jobs")
        self.assertEqual([row["id"] for row in response.json], list(app.jobs)[-20:][::-1])
        self.assertEqual(media.call_count, 20)

    def test_orphaned_unicode_in_old_recording_preserves_the_rest_and_direct_history(self):
        key = self.upload()
        path = app.job_file(key)
        saved = json.loads(path.read_text(encoding="utf-8-sig"))
        saved.update(status="completed", transcript="صبح \ud800 بخیر 👋", live_recording=True,
                     inference_package="\udfff", direct_application="ویرایشگر \ud800",
                     segments=[{"start": 0, "end": 1, "text": "آزمایش \ud800"}])
        path.write_text(json.dumps(saved, ensure_ascii=True), encoding="ascii")
        self.reload()
        self.assertEqual(self.client.get("/api/history").json, [])
        row, = self.client.get("/api/history?mode=direct").json
        self.assertEqual(row["direct_application"], "ویرایشگر �")
        self.assertTrue(row["has_text"])
        self.assertEqual(self.client.get(f"/api/jobs/{key}/download/md").data.decode().strip(), "صبح � بخیر 👋")
        self.assertEqual(app.jobs[key]["segments"][0]["text"], "آزمایش �")
        self.reload()
        self.assertEqual(app.result_text(app.jobs[key]), "صبح � بخیر 👋")

    def test_silent_live_recording_distinguishes_saved_audio_from_recognized_text(self):
        key = self.upload()
        app.update_job(key, live_recording=True, status="completed", history_saved_at=app.utc_now(), transcript="")
        self.assertIs(app.pending_result_title()["has_text"], False)
        self.assertEqual(len(self.client.get("/api/history").json), 1)
        self.assertTrue(app.job_media(app.jobs[key]).exists())

    def test_worker_persistence_failure_does_not_block_queue_or_drop_checkpoint(self):
        key = self.upload()
        app.checkpoint_file(key).write_text('{"start":0,"end":1,"text":"safe"}\n', encoding="utf-8")
        with patch.object(app, "persist_job", side_effect=OSError("disk full")):
            app.run_jobs([key])
        self.assertFalse(app.job_is_active(app.jobs[key]))
        self.assertTrue(app.can_retry_job(app.jobs[key]))
        self.assertTrue(app.checkpoint_file(key).exists())
        self.reload()
        self.assertEqual(app.jobs[key]["transcript"], "safe")

    def test_english_recording_has_a_left_aligned_word_document(self):
        job = dict(original_name="test.wav", requested_language="en", transcript="Version 3.0 is ready.")
        with ZipFile(BytesIO(app.docx_for(job))) as archive:
            root = ElementTree.fromstring(archive.read("word/document.xml"))
        ns = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
        ppr = root.find(f".//{ns}pPr")
        self.assertIsNone(ppr.find(ns+"bidi"))
        self.assertEqual(ppr.find(ns+"jc").get(ns+"val"), "left")

    def test_latin_sentences_in_persian_or_arabic_documents_keep_final_punctuation_with_text(self):
        ns = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
        for language in ("fa", "ar"):
            with self.subTest(language=language):
                lines = ["نتیجهٔ جلسه", "The recorder ran for 45 minutes. Then we saved the text and audio.",
                         "Did they save the final file?", "بخش بعدی (Part 2)"]
                job = dict(original_name="test.wav", requested_language=language, transcript="\n".join(lines))
                with ZipFile(BytesIO(app.docx_for(job))) as archive:
                    doc = ElementTree.fromstring(archive.read("word/document.xml"))
                paragraphs = doc.findall(f".//{ns}p")
                self.assertEqual(["".join(p.itertext()) for p in paragraphs], lines)
                for index, p in enumerate(paragraphs):
                    rtl = index in (0, 3)
                    props = p.find(ns+"pPr")
                    self.assertEqual(props.find(ns+"bidi") is not None, rtl)
                    self.assertEqual(props.find(ns+"jc").get(ns+"val"), "start" if rtl else "right")

    def test_word_keeps_persian_layout_and_unbroken_latin_phrases(self):
        phrase = "در اتاق Main Hall 5 ساعت 09:45 نتیجهٔ جلسه را در Meeting-2026.pdf دیدیم."
        job = dict(original_name="test.wav", requested_language="fa", transcript=phrase)
        with ZipFile(BytesIO(app.docx_for(job))) as archive:
            root = ElementTree.fromstring(archive.read("word/document.xml"))
        ns = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
        p = root.find(".//"+ns+"p")
        self.assertIsNotNone(p.find(f"{ns}pPr/{ns}bidi"))
        self.assertEqual(p.find(f"{ns}pPr/{ns}jc").get(ns+"val"), "start")
        runs = []
        for r in p.findall(ns+"r"):
            style = r.find(ns+"rPr")
            runs.append(("".join(r.itertext()), style.find(ns+"rFonts").get(ns+"cs"),
                         style.find(ns+"rtl") is not None))
        self.assertEqual("".join(item[0] for item in runs), phrase)
        self.assertEqual([s for s, _, rtl in runs if not rtl], ["Main Hall 5", "09:45", "Meeting-2026.pdf"])
        self.assertIn(("نتیجهٔ", "Times New Roman", True), runs)
        self.assertEqual(runs[0][1:], ("B Lotus", True))

    def test_word_runs_preserve_urls_arabic_punctuation_tabs_and_combining_letters(self):
        for text in ("عنوان\t[00:17] واژهٔ فارسی", "أهلاً وسهلاً! سجّلنا ۳ لقاءات.",
                     "گزارش (Word 42) و Café 5 در فایل", "سطر 👋 نسخهٔ ۳٫۰٫۰",
                     "آزمایش https://example.org/a?id=2&v=1 و نام team@example.org"):
            with self.subTest(text=text):
                job = dict(original_name="test.wav", requested_language="ar", transcript=text)
                with ZipFile(BytesIO(app.docx_for(job))) as archive:
                    root = ElementTree.fromstring(archive.read("word/document.xml"))
                expected = []
                for elem in root.iter():
                    if elem.tag.endswith("}tab"):
                        expected.append("\t")
                    if elem.tag.endswith("}t"):
                        expected.append(elem.text or "")
                self.assertEqual("".join(expected), text)
                for s in ("Word 42", "Café 5", "00:17", "https://example.org/a?id=2&v=1", "team@example.org"):
                    if s in text:
                        self.assertIn((s, "Times New Roman", False), list(app.word_runs(text)))
