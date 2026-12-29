import json
import os
import runpy
import sqlite3
import sys
import tempfile
import threading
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

    def pending(self):
        return self.client.get("/api/reports/pending").json["items"]

    def review(self, report_id):
        return self.client.get(f"/api/reports/{report_id}").json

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
            self.assertEqual([limited[field]["choice"] for field in ("threads", "beam")], [10, 8])
            self.assertEqual([limited[field]["limit"] for field in ("threads", "beam")], [14, 8])
        with patch.object(runtime, "resources", return_value={**ample, "available_mib": 2350}):
            moderate = self.client.put(url, json={"threads": 14, "beam": 8}).json
            self.assertEqual([moderate[field]["effective"] for field in ("threads", "beam")], [14, 8])
            self.client.put(url, json={"threads": 10})
        with patch.object(runtime, "resources", return_value=ample):
            self.assertEqual(self.client.get(url).json, manual)
            reset = self.client.put(url, json={"beam": 0}).json
            self.assertEqual((reset["threads"]["effective"], reset["beam"]["effective"]), (10, 4))

    def test_goya_hardware_rejects_changes_from_an_old_tab(self):
        old, new = runtime.TINYASR_MODEL_KEY, runtime.TINYASR_PERSIAN_PACKAGE
        route = "/api/hardware/goya"
        hardware = {"logical_cpus": 8, "ram_mib": 8192, "available_mib": 4096}
        with patch.object(runtime, "resources", return_value=hardware), patch.object(app, "goya_base_ready", return_value=True):
            first = self.client.put(route, json={"threads": 2, "beam": 3, "expected_base": old})
            self.assertEqual(first.json["base"], old)
            runtime.write_json(self.root / "goya-base.json", {"base": new})
            self.assertEqual(self.client.get(route).json["base"], new)
            other = self.client.put(route, json={"threads": 1, "beam": 1, "expected_base": new})
            self.assertEqual(other.status_code, 200)
            stale = self.client.put(route, json={"beam": 2, "expected_base": first.json["base"]})
            self.assertEqual(stale.status_code, 409)
            self.assertIn("ذخیره نشد", stale.json["error"])
            self.assertEqual(self.client.get(route).json, other.json)
            self.assertEqual(runtime.read_json(self.root / "goya-performance.json"), {"threads": 2, "beam": 3})
            self.assertEqual(runtime.read_json(self.root / "goya-persian-performance.json"), {"threads": 1, "beam": 1})
            for value in (None, {}, [], "tinyasr-ar", 1, True):
                self.assertEqual(self.client.put(route, json={"beam": 2, "expected_base": value}).status_code, 400)
            self.assertEqual(self.client.put(route, json={"expected_base": new}).status_code, 400)
            self.assertEqual(self.client.get(route).json, other.json)

    def test_goya_profile_tracks_download_completion_and_unavailable_packages(self):
        old, new = runtime.TINYASR_MODEL_KEY, runtime.TINYASR_PERSIAN_PACKAGE
        route = "/api/hardware/goya"
        installed = {old}
        runtime.write_json(self.root / "goya-base.json", {"base": old, "pending": new})
        with patch.object(app, "goya_base_ready", side_effect=lambda key: key in installed):
            self.assertEqual(self.client.get(route).json["base"], old)
            installed.add(new)
            self.assertEqual(self.client.put(route, json={"threads": 1, "expected_base": old}).status_code, 409)
            self.assertFalse((self.root / "goya-performance.json").exists())
            self.assertFalse((self.root / "goya-persian-performance.json").exists())
            self.assertEqual(self.client.put(route, json={"threads": 1, "expected_base": new}).status_code, 200)
            installed.remove(new)
            self.assertEqual(self.client.put(route, json={"threads": 0, "expected_base": new}).status_code, 409)
            self.assertFalse((self.root / "goya-performance.json").exists())
            self.assertEqual(runtime.read_json(self.root / "goya-persian-performance.json"), {"threads": 1})
            with patch.object(runtime, "write_json", side_effect=PermissionError):
                self.assertEqual(self.client.put(route, json={"threads": 1, "expected_base": old}).status_code, 503)

    def test_goya_base_download_pending_activation_and_cancel(self):
        old, new = runtime.TINYASR_MODEL_KEY, runtime.TINYASR_PERSIAN_PACKAGE
        installed = {old}
        setup = Mock()
        setup.status.return_value = {"state": "idle"}
        route = "/api/goya/base"
        with patch.object(app, "model_setup", setup), patch.object(app, "goya_base_ready", side_effect=lambda key: key in installed):
            self.assertEqual(self.client.get(route).json["base"], old)
            selected = self.client.put(route, json={"base": new})
            self.assertEqual(selected.status_code, 202)
            self.assertEqual(selected.json["base"], old)
            self.assertEqual(selected.json["pending"], new)
            setup.start.assert_called_once_with(new, "online")
            self.assertEqual(self.client.post(f"/api/setup/control?key={new}&action=cancel").status_code, 200)
            self.assertIsNone(self.client.get(route).json["pending"])
            self.client.put(route, json={"base": new})
            installed.add(new)
            self.assertEqual(self.client.get(route).json["base"], new)
            self.assertEqual(app.goya_package_for("fa"), new)
            self.assertEqual(app.goya_package_for("en"), old)
            self.assertEqual(app.goya_package_for("ar"), runtime.TINYASR_ARABIC_PACKAGE)
            self.assertEqual(self.client.put(route, json={"base": old}).status_code, 200)
            self.assertEqual(self.client.get(route).json["base"], old)
            self.assertEqual(installed, {old, new})

    def test_desktop_theme_uses_profile_and_validates_choices(self):
        path = self.root / "appearance.json"
        self.assertEqual(app.appearance_mode(), "auto")
        runtime.write_json(path, {"theme": "other", "other_option": 7})
        self.assertEqual(app.appearance_mode(), "auto")
        for mode in ("light", "auto", "dark"):
            result = self.client.post("/api/theme", json={"theme": mode})
            self.assertEqual(result.status_code, 200)
            self.assertEqual(result.json, {"theme": mode})
            self.assertEqual(app.appearance_mode(), mode)
            self.assertEqual(runtime.read_json(path), {"theme": mode, "other_option": 7})
        for invalid in ("", "other", True, ["light"], {}, None):
            self.assertEqual(self.client.post("/api/theme", json={"theme": invalid}).status_code, 400)
        self.assertEqual(app.appearance_mode(), "dark")
        path.write_text("{", encoding="utf-8")
        self.assertEqual(app.appearance_mode(), "auto")

    def test_wave_preference_preserves_other_settings(self):
        runtime.write_json(self.root / "performance.json", {"threads": 4, "compute": "cpu"})
        self.assertEqual(runtime.wave_mode(self.root), "auto")
        route = "/api/hardware/wave"
        self.assertEqual(self.client.put(route, json={"wave": "slow"}).status_code, 400)
        self.assertEqual(self.client.put(route, json={"wave": "off"}).json, {"wave": "off"})
        self.assertEqual(runtime.read_json(self.root / "performance.json"), {"threads": 4, "compute": "cpu", "wave": "off"})

    def test_fails_without_consent_and_preserves_report_when_send_fails(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        fault = self.reports.record("worker_exit", "transcribe", {
            "model": "nava-ct2", "threads": 4, "transcript": "private text",
            "path": "C:/Users/private/secret.wav", "source": "inference_worker.py", "line": 90,
        }, 0xC0000005)
        url = f"/api/reports/{fault['id']}"
        with patch.object(self.reports, "online", return_value=True), patch("httpx.post") as send:
            info = self.review(fault["id"])
            report = info["report"]
            payload = {"action": "send", "revision": info["revision"], "confirmed": True}
            self.assertNotIn("private", json.dumps(report))
            self.assertEqual(report["errors"][0]["source"], "inference_worker.py")
            self.assertEqual(report["errors"][0]["exit_code"], "C0000005")
            self.assertEqual(self.client.post(url, json={"action": "send"}).status_code, 400)
            send.assert_not_called()
            send.return_value = Mock(status_code=500)
            self.assertEqual(self.client.post(url, json=payload).status_code, 502)
            self.assertEqual(self.review(fault["id"])["report"], report)
            send.return_value = Mock(status_code=201, **{"json.return_value": {"id": report["id"]}})
            self.assertEqual(self.client.post(url, json=payload).status_code, 204)
            self.assertEqual(send.call_args.kwargs["json"], report)
            self.assertEqual(self.pending(), [])

    def test_manual_report_is_local_until_consent_and_uses_whitelisted_data(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        previous = {"schema": 1, "id": "a" * 32, "version": "1.8.0",
                    "at": "2025-01-01T10:00:00+00:00", "code": "model_error", "phase": "load"}
        previous_file = self.reports.pending / f"{previous['id']}.json"
        runtime.write_json(previous_file, previous)
        with patch.object(self.reports, "online", return_value=True), patch("httpx.post") as send:
            created = self.client.post("/api/reports/manual", json={"path": "private.wav"})
            self.assertEqual(created.status_code, 201)
            report = created.json["report"]
            self.assertEqual(report["code"], "manual_report")
            self.assertEqual(report["phase"], "request")
            self.assertGreaterEqual(report["threads"], 1)
            self.assertNotIn("path", report)
            self.assertEqual(report["errors"], [{key: value for key, value in previous.items() if key != "schema"}])
            self.assertFalse(previous_file.exists())
            url = f"/api/reports/{created.json['id']}"
            revision = created.json["revision"]
            self.assertEqual(self.client.get(f"{url}/download?revision={revision}").json, report)
            self.assertEqual(len(self.pending()), 2)
            self.assertEqual(self.client.post(url, json={"action": "send"}).status_code, 400)
            send.assert_not_called()
            send.return_value = Mock(status_code=201, **{"json.return_value": {"id": report["id"]}})
            self.assertEqual(self.client.post(url, json={"action": "send", "confirmed": True,
                                                         "revision": revision}).status_code, 204)
            self.assertEqual(send.call_args.kwargs["json"], report)
            self.assertEqual(self.pending(), [])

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
            self.assertEqual(self.pending(), [])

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
            fault = self.review(self.pending()[0]["id"])["report"]["errors"][0]
            self.assertNotIn("Private", str(fault))
            self.assertEqual(fault["exit_code"], "C0000005")
            self.assertEqual((fault["audio_ms"], fault["processed_ms"]), (20000, 4000))

            app.jobs.clear()
            app.load_saved_jobs()
            self.assertEqual(app.jobs[second]["status"], "interrupted")
            self.assertTrue(app.job_media(app.jobs[second]).is_file())
            self.assertEqual(self.client.post(f"/api/jobs/{first}/retry").status_code, 202)
            self.assertEqual(app.jobs[first]["status"], "queued")
            saved_id = self.client.get("/api/history").json[0]["id"]
            self.assertEqual(self.client.get(f"/api/jobs/{saved_id}").json["transcript"], "Private transcript")

    def test_first_decode_failure_keeps_input_and_retries_with_one_decoder_thread(self):
        payloads = []

        def decode_or_fail(payload, *_args, **_kwargs):
            payloads.append(dict(payload))
            yield {"kind": "loaded"}
            yield {"kind": "audio", "duration": 20.0}
            if len(payloads) == 1:
                raise runtime.WorkerFailure("media_error", "decode")
            yield {"kind": "segment", "text": "recovered", "start": 0.0, "end": 20.0}
            yield {"kind": "done", "duration": 20.0}

        with patch.object(app.executor, "submit"), patch.object(app, "model_is_available", return_value=True), \
             patch.object(runtime, "worker_events", side_effect=decode_or_fail):
            batch = self.client.post("/api/batches", data={
                "model": "nava-ct2", "files": (BytesIO(b"test input"), "sample.wav"),
            }).json
            job_id = batch["jobs"][0]["id"]
            app.run_transcription(job_id)
            result = self.client.get(f"/api/jobs/{job_id}").json
            self.assertEqual(result["status"], "interrupted")
            self.assertTrue(result["can_retry"])
            self.assertEqual(app.job_media(app.jobs[job_id]).read_bytes(), b"test input")
            self.assertNotIn("decode_retry", result)
            self.assertEqual(self.client.get("/api/history").json, [])
            app.jobs.clear()
            app.load_saved_jobs()
            self.assertEqual(self.client.post(f"/api/jobs/{job_id}/retry").status_code, 202)
            app.run_transcription(job_id)
            result = self.client.get(f"/api/jobs/{job_id}").json
            self.assertEqual((result["status"], result["transcript"]), ("completed", "recovered"))
        self.assertNotIn("decode_threads", payloads[0])
        self.assertEqual(payloads[1]["decode_threads"], 1)
        self.assertEqual(payloads[0]["threads"], payloads[1]["threads"])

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

    def test_legacy_compute_modes_are_automatic_and_preserve_cpu_threads(self):
        route = "/api/hardware/compute"
        with patch.object(runtime, "has_gpu_package", return_value=True):
            self.assertEqual(runtime.compute_mode(self.root), "auto")
            for value in (None, True, "cuda", []):
                self.assertEqual(self.client.put(route, json={"compute": value}).status_code, 400)
            for mode in ("gpu", "cpu", "auto"):
                # Read an old profile without overwriting its settings, then
                # handle a legacy client PUT as an automatic preference.
                runtime.write_json(self.root / "performance.json", {"compute": mode, "threads": 1, "wave": "off"})
                self.assertEqual(runtime.compute_mode(self.root), "auto")
                self.assertEqual(self.client.put(route, json={"compute": mode}).json, {"compute": "auto"})
                self.assertEqual(runtime.read_json(self.root / "performance.json"),
                                 {"compute": "auto", "threads": 1, "wave": "off"})

    def test_gpu_workers_always_probe_and_never_used_for_live(self):
        def finish(*_args, **_kwargs):
            yield {"kind": "loaded"}
            yield {"kind": "done"}

        (self.root / runtime.NATIVE_TINYASR_LIBRARY).touch()
        (self.root / "projection.ptx").touch()
        for mode, live, expected_backend in (
            ("auto", None, "cuda"), ("gpu", None, "cuda"),
            ("auto", runtime.LiveAudio(), "native"), ("gpu", runtime.LiveAudio(), "native"),
            ("cpu", None, "native"),
        ):
            with (
                self.subTest(mode=mode, live=live is not None),
                patch.object(runtime, "has_gpu_package", return_value=True),
                patch.object(runtime, "has_nvidia_driver", return_value=True),
                patch.object(runtime, "TINYASR_RUNTIME", self.root),
                patch.object(runtime, "worker_events", side_effect=finish) as worker,
            ):
                result = list(runtime.tinyasr_events({"automatic": False}, threading.Event(), None, mode, live=live))
                self.assertEqual(result[0], {"kind": "backend", "backend": expected_backend})
                call = worker.call_args.args[0]
                self.assertEqual(call["backend"], expected_backend)
                self.assertEqual(call["automatic"], expected_backend == "cuda")

    def test_tinyasr_retries_on_cpu_after_a_gpu_worker_exit(self):
        def finish_or_crash(payload, *_args, **_kwargs):
            yield {"kind": "loaded"}
            yield {"kind": "audio", "duration": 8.0}
            device = payload["backend"]
            yield {"kind": "segment", "text": device, "start": 0.0, "end": 4.0,
                   "words": [{"start": 0.1, "end": 0.5, "text": device}]}
            if device == "direct3d":
                raise runtime.WorkerFailure("worker_exit", "transcribe")
            yield {"kind": "done", "duration": 8.0}

        key = runtime.TINYASR_MODEL_KEY
        spec = {"label": "گویا", "short_label": "گویا", "path": self.root, "forced_language": None}
        with (
            patch.object(app.executor, "submit"),
            patch.object(app, "model_is_available", return_value=True),
            patch.dict(app.MODEL_SPECS, {key: spec}),
        ):
            batch = self.client.post("/api/batches", data={
                "model": key, "language": "fa", "files": (BytesIO(b"audio"), "sample.wav"),
            }).json
        job = batch["jobs"][0]["id"]
        with (
            patch.object(runtime, "has_gpu_package", return_value=True),
            patch.object(runtime, "has_nvidia_driver", return_value=False),
            patch.object(runtime, "TINYASR_RUNTIME", self.root),
            patch.object(runtime, "worker_events", side_effect=finish_or_crash) as worker,
            patch.dict(app.MODEL_SPECS, {key: spec}),
            patch.dict(app.model_paths, {key: self.root}),
            patch.object(app, "WINDOWS_PRODUCT", True),
            patch.object(app, "DIARIZATION_PRODUCT", True),
        ):
            (self.root / "tinyasr.dll").touch()
            app.run_transcription(job)
        self.assertEqual([call.args[0]["backend"] for call in worker.call_args_list], ["direct3d", "native"])
        result = self.client.get(f"/api/jobs/{job}").json
        self.assertEqual(result["status"], "completed")
        self.assertEqual(result["transcript"], "native")
        self.assertEqual(result["inference_device"], "cpu_fallback")
        self.assertNotIn("words", result)
        stored = json.loads(app.job_file(job).read_text(encoding="utf-8"))
        self.assertEqual(stored["words"], [{"start": 0.1, "end": 0.5, "text": "native"}])
        trace = self.client.post("/api/reports/manual").json["report"]["details"]["conversions"][0]
        self.assertEqual(trace["device"], "cpu_fallback")
        self.assertEqual([attempt["status"] for attempt in trace["attempts"]], ["fallback", "completed"])
        self.assertEqual(trace["attempts"][0]["error"], "worker_exit")

    def test_restart_interrupts_only_speaker_stage_for_completed_text(self):
        key = runtime.TINYASR_MODEL_KEY
        spec = {"label": "گویا", "short_label": "گویا", "path": self.root, "forced_language": None}
        with (
            patch.object(app.executor, "submit"),
            patch.object(app, "model_is_available", return_value=True),
            patch.dict(app.MODEL_SPECS, {key: spec}),
        ):
            data = self.client.post("/api/batches", data={
                "model": key, "language": "fa", "files": (BytesIO(b"audio"), "sample.wav"),
            }).json
            job = data["jobs"][0]["id"]
            app.update_job(job, status="completed", transcript="متن کامل",
                           words=[{"start": 0.2, "end": 0.8, "text": "متن کامل"}],
                           diarization=app.diarization_state("running", "تفکیک گویندگان"))
            app.jobs.clear()
            app.load_saved_jobs()
            restored = self.client.get(f"/api/jobs/{job}").json
            self.assertEqual(restored["status"], "completed")
            self.assertEqual(restored["transcript"], "متن کامل")
            self.assertEqual(restored["diarization"]["status"], "interrupted")
            self.assertEqual(app.jobs[job]["words"][0]["start"], 0.2)

    def test_microphone_refusals_are_reviewable_without_an_unexpected_error_prompt(self):
        for event, phase, code in (
            ("failed", "permission", "permission_denied"),
            ("failed", "permission", "device_busy"),
            ("failed", "permission", "unsupported"),
            ("failed", "capture", "device_missing"),
            ("interrupted", "capture", "device_missing"),
        ):
            response = self.client.post("/api/live/diagnostics", json={
                "event": event, "phase": phase, "error": code, "device_id": "private",
            })
            self.assertEqual(response.status_code, 204)
        with patch.object(self.reports, "online", return_value=True) as online:
            overview = self.client.get("/api/reports/pending?alert=1").json
            self.assertEqual(overview["count"], 5)
            self.assertIsNone(overview["alert"])
            online.assert_not_called()
            for item in overview["items"]:
                view = self.review(item["id"])
                detail = next(r for r in view["report"]["errors"] if r["id"] == item["id"])
                self.assertEqual(detail["area"], "microphone")
                self.assertEqual(view["microphone"], detail["code"])
                self.assertEqual(item["microphone"], detail["code"])
                self.assertIn("میکروفون", view["message"])
                self.assertTrue(view["guidance"])
                self.assertNotIn("پیش‌بینی‌نشده", view["message"])
                self.assertNotIn("private", json.dumps(view))
                # UI hints must not change the report accepted by the existing intake.
                self.assertNotIn("microphone", view["report"])
                self.assertIn(view["report"]["code"], runtime.FAULTS)
                self.assertIn(view["report"]["phase"], runtime.PHASES)

    def test_expected_microphone_status_cannot_mask_an_earlier_fault_or_a_later_recording_failure(self):
        serious = self.reports.record("disk_full", "request")
        self.reports.event("microphone", "failed", "permission", error="permission_denied")
        summary = self.reports.journal.summary()
        expected_id = summary[0][0]["id"]
        # Older installations used to set prompt=1 for all microphone events.
        with self.reports.journal.connect() as db:
            db.execute("UPDATE reports SET prompt=1 WHERE id=?", (expected_id,))
        with patch.object(self.reports, "online", return_value=True):
            latest = self.client.get("/api/reports/pending?alert=1").json
            self.assertEqual(latest["alert"], serious["id"])
            view = self.review(latest["alert"])
            self.assertEqual(view["message"], app.fault_message("disk_full"))
            self.assertEqual(view["report"]["errors"][0]["code"], "permission_denied")
            self.assertFalse(view.get("microphone"))
            self.assertEqual(self.review(expected_id)["microphone"], "permission_denied")
            self.reports.journal.mark_offered(serious["id"], view["revision"])
            self.assertIsNone(self.client.get("/api/reports/pending?alert=1").json["alert"])
            self.reports.event("microphone", "interrupted", "stream", error="capture_error")
            failure = self.client.get("/api/reports/pending?alert=1").json["alert"]
            self.assertTrue(failure)
            self.assertEqual(self.review(failure)["report"]["errors"][0]["code"], "capture_error")

    def test_malformed_microphone_diagnostic_does_not_create_an_error_dialog(self):
        for value in ([], {}, 42, False):
            response = self.client.post("/api/live/diagnostics", json={
                "event": "failed", "phase": "permission", "error": value,
            })
            self.assertEqual(response.status_code, 400)
        self.assertEqual(self.pending(), [])

    def test_manual_report_includes_three_runs_and_other_activity_without_private_data(self):
        for duration in range(1, 5):
            self.reports.remember("conversions", {
                "model": runtime.TINYASR_MODEL_KEY, "input": "file", "status": "completed", "audio_ms": duration,
                "filename": "private.wav", "transcript": "Private text", "attempts": [
                    {"backend": "direct3d", "device": "direct3d", "elapsed_ms": 400, "path": "Private path"},
                ],
            })
        self.reports.event("model_setup", "failed", "transfer", source="github", error="network", url="unsafe")
        self.client.post("/api/live/diagnostics", json={
            "event": "failed", "phase": "permission", "error": "permission_denied", "device_id": "private",
        })
        info = self.client.post("/api/reports/manual").json
        report = info["report"]
        self.assertEqual(report["schema"], 3)
        details = report["details"]
        self.assertEqual([run["audio_ms"] for run in details["conversions"]], [4, 3, 2])
        self.assertEqual({event["area"] for event in details["activity"]}, {"microphone", "model_setup"})
        self.assertTrue(all(word.lower() not in json.dumps(details).lower() for word in ("Private", "unsafe", "device_id")))
        self.reports.endpoint = "https://support.example/v1/reports"
        self.assertEqual([error["code"] for error in report["errors"]], ["permission_denied", "network"])
        report_url = f"/api/reports/{info['id']}"
        with patch.object(self.reports, "online", return_value=True), patch("httpx.post", return_value=Mock(status_code=400)) as sender:
            response = self.client.post(report_url, json={"action": "send", "confirmed": True,
                                                          "revision": info["revision"]})
            self.assertEqual(response.status_code, 502)
            sender.assert_called_once()
        self.assertEqual(self.client.get(f"{report_url}/download?revision={info['revision']}").json, report)

    def test_error_archive_survives_restart_and_a_new_error_survives_saving_an_older_snapshot(self):
        for _ in range(31):
            self.reports.record("model_error", "load", at="2024-01-01T00:00:00+00:00")
        report = self.client.post("/api/reports/manual").json
        self.assertEqual(len(report["report"]["errors"]), 31)
        first_page = self.client.get("/api/reports/pending").json
        self.assertEqual(len(first_page["items"]), 30)
        self.assertEqual(len(self.client.get(f"/api/reports/pending?before={first_page['next_before']}").json["items"]), 2)
        new_fault = self.reports.record("worker_exit", "decode")
        url = f"/api/reports/{report['id']}"
        self.assertEqual(self.client.get(f"{url}/download?revision={report['revision']}").json, report["report"])
        self.assertEqual(len(self.pending()), 30)
        self.assertEqual(self.client.post(url, json={"action": "saved", "revision": report["revision"]}).status_code, 400)
        self.assertEqual(self.client.post(url, json={"action": "saved", "revision": report["revision"],
                                                     "confirmed": True}).status_code, 204)
        restarted = runtime.Reports(self.root, self.root, "1.9.7")
        with patch.object(app, "reports", restarted):
            self.assertEqual([item["id"] for item in self.pending()], [new_fault["id"]])
            later = self.client.post("/api/reports/manual").json["report"]
            self.assertEqual(len(later["errors"]), 32)
            self.assertEqual(later["errors"][-1]["at"], "2024-01-01T00:00:00+00:00")

    def test_alert_matches_receiver_capability_and_never_submits_before_consent(self):
        self.reports.endpoint = "https://support.example/v1/reports"
        fault_id = "e" * 32
        marker = self.reports.folder / f"native-{fault_id}.txt"
        marker.parent.mkdir()
        marker.write_text("desktop_error", encoding="utf-8")
        url = "/api/reports/pending?alert=1"
        with patch("httpx.get") as capability, patch("httpx.post") as submit:
            capability.return_value = Mock(status_code=200, **{"json.return_value": {"report_schemas": [1, 2]}})
            self.assertIsNone(self.client.get(url).json["alert"])
            self.assertEqual(self.pending()[0]["id"], fault_id)
            self.assertFalse(marker.exists())
            capability.return_value.json.return_value = {"report_schemas": [1, 2, 3]}
            self.reports.online(refresh=True)
            self.assertEqual(self.client.get(url).json["alert"], fault_id)
            opened = self.review(fault_id)
            self.assertTrue(opened["online"])
            self.client.post(f"/api/reports/{fault_id}", json={"action": "offered", "revision": opened["revision"]})
            self.assertIsNone(self.client.get(url).json["alert"])
            submit.assert_not_called()
        self.assertEqual(len(self.pending()), 1)

    def test_platform_is_negotiated_and_review_is_stable(self):
        self.reports.endpoint = "https://support.invalid/v1/reports"
        self.reports.desktop_platform = "macos"
        with patch("httpx.get") as capability, patch("httpx.post") as submit:
            capability.return_value = Mock(status_code=200, **{"json.return_value": {"report_schemas": [3]}})
            old = self.client.post("/api/reports/manual").json
            self.assertNotIn("desktop_platform", old["report"]["details"])
            capability.return_value.json.return_value = {"report_schemas": [3], "desktop_platform": True}
            self.reports.online(refresh=True)
            new = self.client.post("/api/reports/manual").json
            self.assertEqual(new["report"]["details"]["desktop_platform"], "macos")
            self.assertEqual(self.reports.prepare(old["id"], old["revision"])[0], old["report"])
            submit.assert_not_called()

    def test_client_errors_store_only_a_known_category(self):
        url = "/api/reports/client-fault"
        self.assertEqual(self.client.post(url, json={"type": "some private error"}).status_code, 400)
        self.assertEqual(self.client.post(url, json={"type": "promise", "stack": "private text"}).status_code, 204)
        report = self.review(self.pending()[0]["id"])["report"]
        self.assertEqual(report["errors"][0]["client_fault"], "promise")
        self.assertNotIn("private", json.dumps(report))

    def test_journal_write_failure_preserves_diagnostics_for_later_import(self):
        with patch.object(self.reports.journal, "add", side_effect=sqlite3.OperationalError("locked")):
            fault = self.reports.record("worker_exit", "decode")
        self.assertTrue((self.reports.recovery / f"{fault['id']}.json").exists())
        self.assertEqual(self.pending()[0]["id"], fault["id"])
        self.assertEqual(list(self.reports.recovery.iterdir()), [])

    def test_supervisor_records_unclean_shutdown_and_preserves_known_conversion_context(self):
        marker = self.reports.folder / "session.json"
        active = self.reports.folder / "active.json"
        supervise = runpy.run_path(str(Path(__file__).resolve().parents[1] / "packaging" / "product_start.py"))["supervise"]
        with patch.dict(supervise.__globals__, {"DesktopWatch": Mock()}), patch("subprocess.Popen") as launch:
            engine = launch.return_value.__enter__.return_value
            engine.poll.return_value = engine.returncode = 0
            runtime.write_json(marker, {"pid": 1})
            self.assertEqual(supervise(self.root), 0)
            startup = self.pending()[0]
            self.assertEqual((startup["code"], startup["phase"]), ("interrupted", "startup"))
            self.assertIsNone(self.reports.journal.summary()[2])
            runtime.write_json(marker, {"pid": 1})
            runtime.write_json(active, {"phase": "transcribe", "model": "nava-ct2", "threads": 4})
            self.assertEqual(supervise(self.root), 0)
            report = self.review(self.pending()[0]["id"])["report"]
            self.assertEqual(report["code"], "interrupted")
            self.assertEqual(report["model"], "nava-ct2")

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

    def test_unix_pilots_render_required_assets_and_transfer_controls(self):
        manifest = runpy.run_path(str(Path(app.__file__).parent / "packaging/linux/build.py"))
        self.assertIn("desktop_download.py", manifest["MODULES"])
        self.assertIn("permissions.js", manifest["STATIC"])
        for name in manifest["STATIC"]:
            self.assertTrue((Path(app.__file__).parent / "static" / name).is_file(), name)
        for platform in ("macos", "linux"):
            with self.subTest(platform=platform), patch.multiple(
                app, WINDOWS_PRODUCT=False, MACOS_PRODUCT=platform == "macos", LINUX_PRODUCT=platform == "linux",
                updater=Mock(whats_new=lambda: [], public=lambda: {"state": "paused"}),
            ):
                response = self.client.get("/")
                self.assertEqual(response.status_code, 200)
                page = response.get_data(as_text=True)
                self.assertIn(f'id="permissions-dialog" data-platform="{platform}"', page)
                self.assertIn(f'id="update-settings" data-platform="{platform}"', page)
                for id in ("setup-report", "setup-resume", "update-pause", "update-report", "open-manual-report"):
                    self.assertIn(f'id="{id}"', page)
                self.assertNotIn('id="open-direct-typing"', page)
                for script in page.split('src="/static/')[1:]:
                    self.assertIn(script.split('"', 1)[0].split('?')[0], manifest["STATIC"])
                self.assertNotIn("WebView2", app.report_guidance({"code":"webview_error"}))
                self.assertEqual(self.client.post("/api/update", json={"action": "pause"}).status_code, 202)
                app.updater.control.assert_called_once_with("pause")

    def test_low_disk_mid_recording_stops_accepting_without_discard(self):
        shenava = {runtime.SHENAVA_MODEL_KEY: {"label": "شیوا", "path": self.root}}
        with patch.object(app, "model_is_available", return_value=True), patch.dict(app.MODEL_SPECS, shenava), patch.object(app.executor, "submit"):
            created = self.client.post("/api/live")
            self.assertEqual(created.status_code, 201)
            job_id = created.json["id"]
            live = app.jobs[job_id]["live_input"]
            url = f"/api/live/{job_id}/chunks"
            packet = dict(data=b"ab", content_type="application/octet-stream")
            self.assertEqual(self.client.put(f"{url}/0", **packet).status_code, 204)
            live.received = runtime.MIB - 2
            with patch.object(app.shutil, "disk_usage") as disk:
                disk.return_value.free = runtime.MIB
                self.assertEqual(self.client.put(f"{url}/1", **packet).status_code, 507)
            self.assertTrue(live.finished.is_set())
            self.assertFalse(live.discard)
            self.assertEqual(live.packets.get_nowait(), b"ab")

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

    def test_goya_live_requires_pilot_and_waits_for_model_before_reading_audio(self):
        key = runtime.TINYASR_MODEL_KEY
        spec = {key: {"label": "گویا", "path": self.root}}
        request = {"model": key, "language": "en"}
        with patch.dict(app.MODEL_SPECS, spec), patch.object(app.executor, "submit"), \
                patch.object(app, "model_is_available", return_value=True) as available:
            with patch.dict(os.environ, AVANEVIS_PILOT="0"):
                self.assertEqual(self.client.post("/api/live", json=request).status_code, 400)
            with patch.dict(os.environ, AVANEVIS_PILOT="1"):
                self.assertEqual(self.client.post("/api/live", json={**request, "language": "invalid"}).status_code, 400)
                response = self.client.post("/api/live", json=request)
            self.assertEqual(response.status_code, 201)
            available.assert_called_once_with(key, "en")
            job_id = response.json["id"]
            self.assertEqual(app.jobs[job_id]["requested_language"], "en")
            url = f"/api/live/{job_id}/chunks/0"
            self.assertEqual(self.client.put(url, data=b"ab", content_type="application/octet-stream").status_code, 409)
            self.assertEqual(app.jobs[job_id]["live_input"].next_index, 0)
            app.update_job(job_id, status="transcribing")
            self.assertEqual(self.client.put(url, data=b"ab", content_type="application/octet-stream").status_code, 204)
            self.assertEqual(app.jobs[job_id]["live_input"].received, 2)

    def test_direct_typing_buffers_audio_before_goya_is_ready_and_finishes_in_order(self):
        key = runtime.TINYASR_MODEL_KEY
        with (
            patch.object(app, "WINDOWS_PRODUCT", True),
            patch.dict(app.MODEL_SPECS, {key: {"label": "گویا", "path": self.root}}),
            patch.object(app, "model_is_available", return_value=True),
            patch.object(app.executor, "submit"),
        ):
            created = self.client.post("/api/live", json={"model": key, "direct_application": "Sample editor"})
        self.assertEqual(created.status_code, 201)
        job = app.jobs[created.json["id"]]
        url = f"/api/live/{job['id']}"
        packets = [bytes((index, index)) for index in range(12)]
        for index, packet in enumerate(packets):
            self.assertEqual(self.client.put(f"{url}/chunks/{index}", data=packet,
                                            content_type="application/octet-stream").status_code, 204)
        self.assertEqual(job["status"], "queued")
        self.assertEqual(self.client.post(f"{url}/finish").status_code, 204)
        live = job["live_input"]
        self.assertTrue(live.finished.is_set())
        self.assertEqual([live.packets.get_nowait() for _ in packets], packets)

    def test_audio_waits_in_the_queue_when_the_worker_fails_before_load(self):
        live = runtime.LiveAudio()
        live.packets.put_nowait(b"early audio")
        live.finished.set()
        stop = threading.Event()
        worker = [sys.executable, "-c", "import json, sys, time; sys.stdin.readline(); time.sleep(.2); "
                  "print(json.dumps({'kind': 'error', 'code': 'gpu_error'}))"]
        with patch.object(runtime, "child_command", return_value=worker):
            with self.assertRaises(runtime.WorkerFailure):
                list(runtime.worker_events({}, stop, live=live))
        fallback = [sys.executable, "-c", "import json, sys; sys.stdin.readline(); "
                    "print(json.dumps({'kind': 'loaded'}), flush=True); "
                    "print(json.dumps({'kind': 'done', 'audio': sys.stdin.read().strip()}))"]
        with patch.object(runtime, "child_command", return_value=fallback):
            events = list(runtime.worker_events({}, stop, live=live, timeout=5))
        self.assertEqual(events[-1]["audio"], "ZWFybHkgYXVkaW8=")
        self.assertTrue(live.packets.empty())


if __name__ == "__main__":
    unittest.main()
