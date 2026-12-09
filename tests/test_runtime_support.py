import json
import os
import runpy
import tempfile
import unittest
from io import BytesIO
from pathlib import Path
from unittest.mock import Mock, patch

import app
import runtime_support as runtime


class RuntimeSupportTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.reports = runtime.Reports(self.root, self.root, "1.6.0")
        self.client = app.app.test_client()
        scope = patch.multiple(app, ISOLATE_INFERENCE=True, PRODUCT_HOME=str(self.root), USER_ROOT=self.root,
                               JOBS_DIR=self.root, VIEW_FILE=self.root / "workspace.json",
                               reports=self.reports, jobs={}, stopping=False)
        scope.start()
        self.addCleanup(scope.stop)

    def test_goya_profile_limits_recover_after_temporary_memory_pressure(self):
        ample = {"logical_cpus": 16, "ram_mib": 16000, "available_mib": 5500, "commit_available_mib": 8000}
        low = {**ample, "available_mib": 600}
        url = "/api/hardware/goya"
        with patch.object(runtime, "resources", return_value=ample):
            automatic = self.client.get(url).json
            self.assertEqual((automatic["threads"]["effective"], automatic["beam"]["effective"]), (4, 4))
            self.assertEqual(self.client.put(url, json={"threads": 15}).status_code, 400)
            self.assertEqual(self.client.put(url, json={"beam": True}).status_code, 400)
            manual = self.client.put(url, json={"threads": 10, "beam": 8}).json
            self.assertEqual((manual["threads"]["effective"], manual["beam"]["effective"]), (10, 8))
        with patch.object(runtime, "resources", return_value=low):
            limited = self.client.get(url).json
            self.assertEqual((limited["threads"]["effective"], limited["beam"]["effective"]), (1, 1))
        with patch.object(runtime, "resources", return_value=ample):
            self.assertEqual(self.client.get(url).json, manual)
            reset = self.client.put(url, json={"beam": 0}).json
            self.assertEqual((reset["threads"]["effective"], reset["beam"]["effective"]), (10, 4))

    def test_fails_without_consent_and_preserves_report_when_send_fails(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        self.reports.record("worker_exit", "transcribe", {
            "model": "nava-ct2", "threads": 4, "transcript": "private text",
            "path": "C:/Users/private/secret.wav", "source": "inference_worker.py", "line": 90,
        }, 0xC0000005)
        report = self.client.get("/api/reports/pending").json["report"]
        self.assertNotIn("private", json.dumps(report))
        self.assertEqual(report["source"], "inference_worker.py")
        self.assertEqual(report["exit_code"], "C0000005")
        url = f"/api/reports/{report['id']}"
        with patch("httpx.post") as send:
            self.assertEqual(self.client.post(url, json={"action": "send"}).status_code, 400)
            send.assert_not_called()
            send.return_value = Mock(status_code=500)
            self.assertEqual(self.client.post(url, json={"action": "send", "confirmed": True}).status_code, 502)
            self.assertEqual(self.client.get("/api/reports/pending").json["report"], report)
            send.return_value = Mock(status_code=201, **{"json.return_value": {"id": report["id"]}})
            self.assertEqual(self.client.post(url, json={"action": "send", "confirmed": True}).status_code, 204)
            self.assertEqual(send.call_args.kwargs["json"], report)
            self.assertIsNone(self.client.get("/api/reports/pending").json["report"])

    def test_manual_report_is_local_until_consent_and_uses_whitelisted_data(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        previous = self.reports.record("model_error", "load")
        previous_file = self.reports.pending / f"{previous['id']}.json"
        timestamp = previous_file.stat().st_mtime - 5
        os.utime(previous_file, (timestamp, timestamp))
        with patch("httpx.post") as send:
            created = self.client.post("/api/reports/manual", json={"path": "private.wav"})
            self.assertEqual(created.status_code, 201)
            report = created.json["report"]
            self.assertEqual(report["code"], "manual_report")
            self.assertEqual(report["phase"], "request")
            self.assertGreaterEqual(report["threads"], 1)
            self.assertNotIn("path", report)
            self.assertEqual(self.client.get("/api/reports/pending").json["report"]["code"], "model_error")
            url = f"/api/reports/{report['id']}"
            self.assertEqual(self.client.get(url + "/download").json, report)
            self.assertEqual(self.client.post(url, json={"action": "send"}).status_code, 400)
            send.assert_not_called()
            send.return_value = Mock(status_code=201, **{"json.return_value": {"id": report["id"]}})
            self.assertEqual(self.client.post(url, json={"action": "send", "confirmed": True}).status_code, 204)
            self.assertEqual(send.call_args.kwargs["json"], report)

    def test_feedback_validates_consent_and_sends_only_the_written_message(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        report_id = "a" * 32
        url = "/api/reports/feedback"
        payload = {"id": report_id, "message": "  پیشنهاد آزمایشی 🌱\nخط دوم  ", "confirmed": True, "path": "private.wav"}
        with patch("httpx.post") as send:
            for changes in ({"confirmed": False}, {"id": "wrong"}, {"message": "  "},
                            {"message": "م" * 501}, {"message": "a\ud800"}):
                self.assertEqual(self.client.post(url, json={**payload, **changes}).status_code, 400)
            send.assert_not_called()
            send.return_value = Mock(status_code=201, **{"json.return_value": {"id": "b" * 32}})
            self.assertEqual(self.client.post(url, json=payload).status_code, 502)
            send.return_value.json.return_value = {"id": report_id}
            self.assertEqual(self.client.post(url, json=payload).status_code, 204)
            report = send.call_args.kwargs["json"]
            self.assertEqual(set(report), {"schema", "id", "version", "at", "code", "phase", "message"})
            self.assertEqual(report["code"], "feedback")
            self.assertEqual(report["message"], "پیشنهاد آزمایشی 🌱\nخط دوم")
            self.assertIsNone(self.client.get("/api/reports/pending").json["report"])

    def test_worker_exit_keeps_checkpointed_text_and_original_for_retry(self):
        def fail_after_segment(*_args, **_kwargs):
            yield {"kind": "loaded"}
            yield {"kind": "audio", "duration": 20.0}
            yield {"kind": "segment", "text": "Private transcript", "start": 0.0, "end": 4.0}
            raise runtime.WorkerFailure("worker_exit", "transcribe", 0xC0000005)

        with patch.object(app.executor, "submit"), patch.object(app, "model_is_available", return_value=True):
            batch = self.client.post("/api/batches", data={
                "model": "nava-ct2", "files": [(BytesIO(b"first"), "name.wav"), (BytesIO(b"second"), "other.wav")],
            }).json
            first, second = (job["id"] for job in batch["jobs"])
            with patch.object(runtime, "worker_events", side_effect=fail_after_segment):
                app.run_transcription(first)
            result = self.client.get(f"/api/jobs/{first}").json
            self.assertEqual(result["status"], "interrupted")
            self.assertEqual(result["transcript"], "Private transcript")
            self.assertTrue(result["can_retry"])
            self.assertEqual(self.client.get(f"/api/jobs/{first}/download/md").status_code, 200)
            self.assertTrue(app.job_media(app.jobs[first]).is_file())
            self.assertNotIn("Private", str(self.reports.oldest()))
            self.assertEqual(self.reports.oldest()["exit_code"], "C0000005")

            app.jobs.clear()
            app.load_saved_jobs()
            self.assertEqual(app.jobs[second]["status"], "interrupted")
            self.assertTrue(app.job_media(app.jobs[second]).is_file())
            self.assertEqual(self.client.post(f"/api/jobs/{first}/retry").status_code, 202)
            self.assertEqual(app.jobs[first]["status"], "queued")
            saved_id = self.client.get("/api/history").json[0]["id"]
            self.assertEqual(self.client.get(f"/api/jobs/{saved_id}").json["transcript"], "Private transcript")

    def test_restart_restores_partial_checkpoint_and_queued_input(self):
        with patch.object(app.executor, "submit"), patch.object(app, "model_is_available", return_value=True):
            batch = self.client.post("/api/batches", data={
                "model": "givia-persian-turbo", "files": [(BytesIO(b"first"), "name.wav"), (BytesIO(b"second"), "next.wav")],
            }).json
        first, second = (job["id"] for job in batch["jobs"])
        app.update_job(first, status="transcribing", duration_seconds=9.0)
        app.checkpoint_file(first).write_text('{"start":0,"end":3,"text":"saved"}\n{"incomplete":', encoding="utf-8")
        app.jobs.clear()
        app.load_saved_jobs()
        self.assertEqual(app.jobs[first]["transcript"], "saved")
        self.assertTrue(all(app.job_media(app.jobs[id_]).is_file() for id_ in (first, second)))
        response = self.client.get(f"/api/batches/{batch['id']}").json["jobs"]
        self.assertEqual([job["status"] for job in response], ["interrupted", "interrupted"])
        self.assertEqual([job["can_retry"] for job in response], [True, True])

    def test_manual_threads_persist_and_respect_hardware_limit(self):
        strong = {"logical_cpus": 16, "ram_mib": 16000, "available_mib": 7000}
        weak = {"logical_cpus": 8, "ram_mib": 4096, "available_mib": 900}
        route = "/api/hardware/threads"
        with patch.dict("os.environ", {"WHISPER_CPU_THREADS": ""}), patch.object(runtime, "resources", return_value=strong):
            self.assertEqual(runtime.effective_threads(self.root, strong), 6)
            self.assertEqual(runtime.effective_threads(self.root, weak), 2)
            runtime.write_json(self.root / "performance.json", {"threads": 1, "gpu": True})
            self.assertEqual(runtime.effective_threads(self.root, strong), 1)
            for value in (True, "4", -1, 15, None):
                self.assertEqual(self.client.put(route, json={"threads": value}).status_code, 400)
            self.assertEqual(self.client.put(route, json={"threads": 12}).json, {"threads": 12, "effective": 12})
            self.assertEqual(self.client.get("/api/system").json["cpu_threads"], 12)
            self.assertEqual(runtime.effective_threads(self.root, weak), 4)
            self.assertEqual(self.client.put(route, json={"threads": 0}).json, {"threads": 0, "effective": 6})
        self.assertEqual(self.client.get("/api/performance").status_code, 404)
        self.assertEqual(self.client.post("/api/performance/benchmark").status_code, 404)

    def test_supervisor_reports_interruption_only_with_active_conversion(self):
        marker = self.reports.folder / "session.json"
        active = self.reports.folder / "active.json"
        supervise = runpy.run_path(str(Path(__file__).resolve().parents[1] / "packaging" / "product_start.py"))["supervise"]
        with patch.dict(supervise.__globals__, {"DesktopWatch": Mock()}), patch("subprocess.Popen") as launch:
            engine = launch.return_value.__enter__.return_value
            engine.poll.return_value = engine.returncode = 0
            runtime.write_json(marker, {"pid": 1})
            self.assertEqual(supervise(self.root), 0)
            self.assertFalse(self.reports.oldest())
            runtime.write_json(marker, {"pid": 1})
            runtime.write_json(active, {"phase": "transcribe", "model": "nava-ct2", "threads": 4})
            self.assertEqual(supervise(self.root), 0)
            self.assertEqual(self.reports.oldest()["code"], "interrupted")
            self.assertEqual(self.reports.oldest()["model"], "nava-ct2")

    def test_live_audio_requires_shenava_and_handles_retried_packets_in_order(self):
        with patch.object(app, "model_is_available", return_value=False):
            self.assertEqual(self.client.post("/api/live").status_code, 409)
        shenava = {runtime.SHENAVA_MODEL_KEY: {"label": "شیوا", "path": self.root}}
        with patch.object(app, "model_is_available", return_value=True), patch.dict(app.MODEL_SPECS, shenava), patch.object(app.executor, "submit"):
            created = self.client.post("/api/live")
            self.assertEqual(created.status_code, 201)
            job_id = created.json["id"]
            self.assertEqual(self.client.post("/api/live").status_code, 409)
            url = f"/api/live/{job_id}"
            send = lambda index, pcm: self.client.put(f"{url}/chunks/{index}", data=pcm, content_type="application/octet-stream")
            self.assertEqual(send(0, b"a").status_code, 400)
            self.assertEqual(send(1, b"ab").status_code, 409)
            self.assertEqual(send(0, b"ab").status_code, 204)
            self.assertEqual(send(0, b"ab").status_code, 204)
            live = app.jobs[job_id]["live_input"]
            self.assertEqual(live.packets.qsize(), 1)
            self.assertEqual(live.received, 2)
            self.assertEqual(self.client.post(f"{url}/cancel").status_code, 204)
            self.assertTrue(live.discard and app.jobs[job_id]["cancel_event"].is_set())
            self.assertEqual(send(1, b"cd").status_code, 409)

    def test_nemotron_live_replaces_preview_and_saves_it_if_worker_is_interrupted(self):
        desired = runtime.NEMOTRON_MODEL_KEY
        self.assertEqual(self.client.post("/api/live", json={"model": desired}).status_code, 400)

        def stop_after_preview(payload, *_args, **_kwargs):
            self.assertEqual(payload["model"], desired)
            yield {"kind": "loaded"}
            yield {"kind": "preview", "text": "first draft", "start": 0.0, "end": 1.0}
            yield {"kind": "segment", "text": "first sentence", "start": 0.0, "end": 2.0}
            yield {"kind": "preview", "text": "last phrase", "start": 2.0, "end": 3.0}
            self.assertEqual(self.client.get(url).json["preview"], "last phrase")
            raise runtime.WorkerFailure("worker_exit", "transcribe")

        nemotron = {desired: {"label": "Nemotron", "path": self.root}}
        with (
            patch.object(app, "model_is_available", side_effect=lambda key: key == desired),
            patch.object(app.executor, "submit"),
            patch.dict(app.model_paths, {desired: self.root}),
            patch.dict(app.MODEL_SPECS, nemotron),
        ):
            self.assertEqual(self.client.post("/api/live", json={"model": "nava-ct2"}).status_code, 400)
            created = self.client.post("/api/live", json={"model": desired})
            self.assertEqual(created.status_code, 201)
            self.assertEqual(created.json["model"], desired)
            job_id = created.json["id"]
            url = f"/api/live/{job_id}"
            with patch.object(runtime, "worker_events", side_effect=stop_after_preview):
                app.run_isolated_transcription(job_id)
            self.assertEqual(self.client.get(url).json["preview"], "")
            job = self.client.get(f"/api/jobs/{job_id}").json
            self.assertEqual(job["status"], "interrupted")
            self.assertEqual(job["transcript"], "first sentence last phrase")
            self.assertEqual(self.client.get("/api/history").json[0]["id"], job_id)


if __name__ == "__main__":
    unittest.main()
