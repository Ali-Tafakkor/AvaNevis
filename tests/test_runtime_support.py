import json
import os
import tempfile
import threading
import unittest
from io import BytesIO
from pathlib import Path
from unittest.mock import Mock, patch

import app
import inference_worker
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
                               reports=self.reports, jobs={}, benchmark_state={"state": "idle"}, stopping=False)
        scope.start()
        self.addCleanup(scope.stop)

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
        self.reports.record("model_error", "load")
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

    def test_automatic_threads_and_consent_to_gpu(self):
        self.assertEqual(runtime.recommendation({"logical_cpus": 12, "available_mib": 7000, "ram_mib": 16000}), 6)
        self.assertEqual(runtime.recommendation({"logical_cpus": 8, "available_mib": 1000, "ram_mib": 8000}), 2)
        with patch.object(app, "gpu_valid", return_value=False):
            self.assertEqual(self.client.put("/api/performance", json={"threads": 4, "gpu": True}).status_code, 409)
        with patch.object(app, "gpu_probe", {"state": "unavailable"}):
            self.assertEqual(self.client.put("/api/performance", json={"threads": 4, "gpu": False}).status_code, 200)
        self.assertEqual(runtime.settings(self.root), {"threads": 4, "gpu": False})

    def test_thread_choices_scale_with_cpu_and_memory_without_changing_auto(self):
        strong = {"logical_cpus": 16, "ram_mib": 15569, "available_mib": 4819}
        weak = {"logical_cpus": 8, "ram_mib": 4096, "available_mib": 900}
        self.assertEqual(runtime.thread_limit(strong), 14)
        self.assertEqual(runtime.thread_limit(weak), 4)
        self.assertEqual(runtime.thread_limit({"logical_cpus": 1}), 1)
        with patch.object(runtime, "resources", return_value=strong), patch.object(app, "gpu_probe", {"state": "unavailable"}):
            info = self.client.get("/api/performance").json
            self.assertEqual(info["maximum_threads"], 14)
            self.assertEqual(info["threads"], info["recommended"])
            self.assertEqual(self.client.put("/api/performance", json={"threads": 15, "gpu": False}).status_code, 400)
            saved = self.client.put("/api/performance", json={"threads": 12, "gpu": False}).json
            self.assertEqual(saved["threads"], 12)
        self.assertEqual(runtime.settings(self.root)["threads"], 12)
        self.assertEqual(runtime.effective_threads(self.root, weak), 4)

    def test_windows_gpu_loads_cublas_from_an_installed_toolkit(self):
        toolkit = self.root / "CUDA" / "v12.8"
        dll = toolkit / "bin" / "cublas64_12.dll"
        dll.parent.mkdir(parents=True)
        dll.touch()
        with patch.dict(os.environ, {"CUDA_PATH": str(toolkit), "PATH": ""}, clear=True), patch(
            "inference_worker.ctypes.WinDLL",
        ) as load:
            self.assertTrue(inference_worker.load_windows_cublas())
            load.assert_called_once_with(str(dll))
            load.side_effect = OSError("missing dependency")
            self.assertFalse(inference_worker.load_windows_cublas())

    def test_gpu_benchmark_reports_cuda_failure_without_running_cpu(self):
        error = runtime.WorkerFailure("gpu_error", "load", location={"source": "inference_worker.py", "line": 86},
                                      reason="cuda_libraries")
        def fail_worker(*_args, **_kwargs):
            yield {"kind": "graphics", "name": "NVIDIA GeForce RTX 3060 Laptop GPU", "driver_version": "572.61",
                   "vram_available_mib": 5940, "vram_total_mib": 6144, "note": r"C:\Users\private\recording.wav"}
            raise error
        with patch.object(app, "model_signature", return_value="signature"), patch.object(
            app, "benchmark_stop", threading.Event(),
        ), patch.object(runtime, "worker_events", side_effect=fail_worker) as worker:
            app.run_gpu_benchmark("nava-ct2", 4, 4)
        self.assertEqual(worker.call_count, 1)
        self.assertEqual(worker.call_args.args[0]["device"], "cuda")
        self.assertEqual(app.benchmark_state["reason"], "cuda_libraries")
        report = self.reports.oldest()
        self.assertEqual((report["code"], report["phase"], report["device"], report["source"]),
                         ("gpu_error", "benchmark", "cuda", "inference_worker.py"))
        self.assertEqual(report["graphics"], {
            "status": "failed", "stage": "probe", "reason": "cuda_libraries",
            "name": "NVIDIA GeForce RTX 3060 Laptop GPU", "driver_version": "572.61",
            "vram_available_mib": 5940, "vram_total_mib": 6144,
        })
        self.assertFalse((self.reports.folder / "active.json").exists())
        with patch("httpx.post") as send:
            manual = self.client.post("/api/reports/manual").json["report"]
            send.assert_not_called()
        self.assertEqual(manual["graphics"], report["graphics"])
        self.assertEqual(manual["model"], "nava-ct2")

    def test_manual_graphics_report_includes_probe_before_benchmark(self):
        probe = {"state": "unavailable", "reason": "cuda_libraries", "driver_version": "572.61",
                 "name": r"NVIDIA C:\Users\private\name", "vram_available_mib": -1}
        with patch.object(app, "gpu_probe", probe):
            response = self.client.post("/api/reports/manual").json
        self.assertEqual(response["report"]["graphics"], {"status": "unavailable", "stage": "probe",
                                                            "reason": "cuda_libraries", "driver_version": "572.61"})
        self.assertEqual(response["report"]["device"], "cuda")

    def test_graphics_report_retries_with_legacy_intake_envelope_after_consent(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        report = self.reports.record("gpu_error", "benchmark", {
            "model": "nava-ct2", "device": "cuda", "source": "inference_worker.py", "line": 121,
            "graphics": {"status": "failed", "stage": "probe", "reason": "cuda_libraries"},
        })
        url = f"/api/reports/{report['id']}"
        with patch("httpx.post", side_effect=[
            Mock(status_code=400), Mock(status_code=201, **{"json.return_value": {"id": report["id"]}}),
        ]) as send:
            self.assertEqual(self.client.post(url, json={"action": "send"}).status_code, 400)
            send.assert_not_called()
            self.assertEqual(self.client.post(url, json={"action": "send", "confirmed": True}).status_code, 204)
        envelope = send.call_args.kwargs["json"]
        self.assertEqual(envelope["id"], report["id"])
        self.assertEqual(envelope["code"], "feedback")
        details = json.loads(envelope["message"].removeprefix(runtime.GRAPHICS_REPORT_PREFIX))
        self.assertEqual(details["graphics"], report["graphics"])
        self.assertEqual(details["source"], report["source"])

    def test_gpu_benchmark_compares_requested_threads_and_requires_consent(self):
        def run_worker(payload, *_args, **_options):
            self.assertEqual(payload["threads"], 4)
            yield {"kind": "done", "seconds": {"cuda": 1.0, "cpu": 2.0}[payload["device"]]}

        system = {"logical_cpus": 16, "ram_mib": 16000, "available_mib": 7000}
        with patch.object(app, "model_signature", return_value="signature"), patch.object(
            app, "model_is_available", return_value=True,
        ), patch.object(runtime, "resources", return_value=system), patch.object(
            app, "benchmark_stop", threading.Event(),
        ), patch.object(app.executor, "submit", side_effect=lambda callback, *args: callback(*args)), patch.object(
            runtime, "worker_events", side_effect=run_worker,
        ) as worker, patch.object(app, "gpu_probe", {"state": "available"}):
            model = "givia-persian-turbo"
            self.assertEqual(self.client.post("/api/performance/benchmark", json={"model": model, "threads": 4}).status_code, 202)
            self.assertEqual([call.args[0]["device"] for call in worker.call_args_list], ["cuda", "cpu"])
            self.assertEqual(app.benchmark_state["configured_threads"], 4)
            self.assertTrue(app.benchmark_state["faster"])
            report = self.client.post("/api/reports/manual").json["report"]
            self.assertEqual(report["graphics"], {"status": "completed", "stage": "compare", "cuda_ms": 1000,
                                                  "cpu_ms": 2000})
            self.assertFalse(runtime.settings(self.root)["gpu"])
            self.assertEqual(self.client.put("/api/performance", json={"threads": 6, "gpu": True}).status_code, 409)
            self.assertEqual(self.client.put("/api/performance", json={"threads": 4, "gpu": True}).status_code, 200)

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


if __name__ == "__main__":
    unittest.main()
