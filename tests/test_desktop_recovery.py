import base64
from contextlib import nullcontext
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import wave

import av
import inference_worker as worker
import numpy as np

from cuda_projection import CudaProjection
from gpu_projection import GpuError
from inference_worker import audio_decode_threads, audio_windows
from tinyasr_native import NativeTinyASR


class FakeCudaDriver:
    """Driver API stub, intentionally not a mapping, like ctypes.WinDLL."""

    def __init__(self, *, capability=(7, 5), reject_binary=False):
        self.capability = capability
        self.reject_binary = reject_binary
        self.modules = []
        self.destroyed = False

    def __getattr__(self, name):
        def call(*args):
            if name == "cuDeviceGetCount":
                args[0]._obj.value = 1
            elif name == "cuDeviceGetName":
                args[0].value = b"NVIDIA GeForce RTX 2080 Ti"
            elif name == "cuDeviceTotalMem_v2":
                args[0]._obj.value = 11 * 1024**3
            elif name == "cuDriverGetVersion":
                args[0]._obj.value = 12080
            elif name == "cuDeviceGetAttribute":
                args[0]._obj.value = self.capability[0 if args[1] == 75 else 1]
            elif name == "cuModuleLoadData":
                self.modules.append(args[1])
                if self.reject_binary and args[1] == b"cubin":
                    return 218
                args[0]._obj.value = 2
            elif name in {"cuCtxCreate_v2", "cuModuleGetFunction"}:
                args[0]._obj.value = 1
            elif name == "cuCtxDestroy_v2":
                self.destroyed = True
            return 0
        return call


class DesktopRecoveryTests(unittest.TestCase):
    def test_quiet_input_ignores_silence_offsets_and_normal_peaks(self):
        for data, active in (
            (np.zeros(16000), True), (np.full(2000, .003), True),
            (np.linspace(-.0003, .0003, 5120), True),
            (np.array([.01, -.002]), False), (np.array([.002, -.01]), False),
            (np.array([-1., .15]), False), (np.array([np.nan, 0.]), False),
        ):
            result, keep_checking = worker.quiet_english_input(data)
            self.assertIs(data, result)
            self.assertIs(active, keep_checking)
        data = np.linspace(-.0099, .0099, 5120, dtype=np.float32)
        original = data.copy()
        result, active = worker.quiet_english_input(data)
        self.assertTrue(active)
        self.assertIsNot(data, result)
        self.assertEqual(result.dtype, data.dtype)
        np.testing.assert_array_equal(data, original)
        np.testing.assert_array_equal(result, original * 16)
        self.assertLess(float(np.max(np.abs(result))), .16)

    def test_file_gain_is_scoped_to_english_goya_and_passed_to_both_inference_steps(self):
        for key, lang, gain in (
            ("tinyasr-en-fa", "en", 16), ("tinyasr-en-fa", "ar", 1),
            ("tinyasr-en-fa", "fa", 1), ("tinyasr-fa", "fa", 1), ("shenava-rizeh-v1.6", "en", 1),
        ):
            with self.subTest(model=key, language=lang):
                source = SimpleNamespace(segments=Mock(return_value=iter([(.05, .2, "test")])), prepare=Mock())
                stream = SimpleNamespace(codec_context=SimpleNamespace(thread_count=1), duration=1, time_base=1)
                container = SimpleNamespace(streams=SimpleNamespace(audio=[stream]))
                audio = np.linspace(-.006, .004, 16000, dtype=np.float32)
                original = audio.copy()
                with patch.object(worker, "emit") as emit, \
                        patch.object(worker, "open_local_media", return_value=nullcontext(container)), \
                        patch.object(worker, "recoverable_audio_windows", return_value=[(0., audio)]):
                    worker.convert({"media": "local", "model": key, "language": lang, "threads": 2},
                                   source, lambda phase: None)
                np.testing.assert_array_equal(audio, original)
                np.testing.assert_array_equal(source.segments.call_args.args[0], original * gain)
                self.assertIs(source.segments.call_args.args[0], source.prepare.call_args.args[0])
                emit.assert_any_call("segment", start=.05, end=.2, text="test")
                emit.assert_any_call("done", duration=1.)

    def test_live_gain_latches_off_on_normal_speech_and_wav_keeps_every_sample(self):
        quiet = np.tile(np.array([128, -154], dtype="<i2"), 2560)
        packets = [np.zeros_like(quiet), quiet, quiet * 32, quiet, quiet[:35]]
        for lang, gain in (("en", 16), ("fa", 1), ("ar", 1)):
            with self.subTest(language=lang), tempfile.TemporaryDirectory() as work:
                path = str(Path(work) / "raw.wav")
                model = SimpleNamespace(live_session=lambda: nullcontext(123), live_events=Mock(return_value=[]))
                lines = [base64.b64encode(x.tobytes()).decode("ascii") for x in packets]
                with patch.object(worker.sys, "stdin", lines), patch.object(worker, "emit") as emit:
                    worker.convert_live({"media": path, "model": "tinyasr-en-fa", "language": lang},
                                        model, lambda phase: None)
                count = sum(map(len, packets))
                with wave.open(path) as wav:
                    self.assertEqual(wav.getnframes(), count)
                    self.assertEqual(wav.readframes(count), b"".join(x.tobytes() for x in packets))
                calls = model.live_events.call_args_list
                self.assertEqual(len(calls), len(packets) + 1)
                self.assertEqual(calls[-1].args, (123,))
                for i, x in enumerate(packets):
                    expected = x.astype(np.float32) / 32768 * (gain if i == 1 else 1)
                    np.testing.assert_array_equal(calls[i].args[1], expected)
                emit.assert_any_call("done", duration=count / 16000)

    def test_file_text_is_kept_lazily_and_never_duplicated_by_replay(self):
        audio = np.linspace(-.2, .2, 16000, dtype=np.float32)
        words = [{"start": .01, "end": .1, "text": "سلام"}]
        def normal():
            yield .01, .1, "سلام", words
            yield .2, .6, "دوباره", []
            raise RuntimeError("decoder stopped")
        model = Mock()
        model.segments.return_value = normal()
        parts, replayed = worker.tinyasr_file_segments(model, audio, "tinyasr-en-fa", True)
        self.assertFalse(replayed)
        self.assertEqual(next(parts), (.01, .1, "سلام", words))
        self.assertEqual(next(parts), (.2, .6, "دوباره", []))
        with self.assertRaisesRegex(RuntimeError, "decoder stopped"):
            next(parts)
        model.segments.assert_called_once_with(audio, include_words=True)
        model.live_session.assert_not_called()

    def test_file_replay_commits_only_final_words_and_uses_every_sample_once(self):
        audio = np.linspace(-.1, .1, 12001, dtype=np.float32)
        words = [{"start": .01, "end": .15, "text": "می"},
                 {"start": .15, "end": .3, "text": "روم", "join": True}]
        final = [{"start": .65, "end": .72, "text": "خانه"}]
        for key in ("tinyasr-en-fa", "tinyasr-fa", "shenava-rizeh-v1.6"):
            for capture in (True, False):
                with self.subTest(key=key, capture=capture):
                    model = Mock()
                    model.segments.return_value = iter(())
                    model.live_session.return_value = nullcontext(123)
                    model.live_events.side_effect = [
                        [{"type": "partial", "open": words, "tail": final}],
                        [{"type": "commit", "words": words}], [{"type": "commit", "words": []}],
                        [{"type": "commit", "words": final}],
                    ]
                    parts, replayed = worker.tinyasr_file_segments(model, audio, key, capture)
                    expected = [(.01, .3, "میروم", words), (.65, .72, "خانه", final)]
                    self.assertTrue(replayed)
                    self.assertEqual(list(parts), expected if capture else [item[:3] for item in expected])
                    pushes = model.live_events.call_args_list
                    self.assertEqual(pushes[-1].args, (123,))
                    chunks = [event.args[1] for event in pushes[:-1]]
                    self.assertEqual(list(map(len, chunks)), [5120, 5120, 1761])
                    np.testing.assert_array_equal(np.concatenate(chunks), audio)

    def test_quiet_short_or_file_only_input_does_not_open_stream(self):
        for key, audio in (
            ("tinyasr-en-fa", np.zeros(48000)), ("tinyasr-fa", np.full(8000, .05)),
            ("tinyasr-en-fa", np.linspace(-.0001, .0001, 16000)),
            ("tinyasr-fa", np.linspace(-1, 1, 3999)), ("lombalo", np.linspace(-1, 1, 16000)),
        ):
            model = Mock()
            model.segments.return_value = iter(())
            self.assertEqual(worker.tinyasr_file_segments(model, audio, key, False), ((), False))
            model.live_session.assert_not_called()

    def test_file_replay_is_marked_only_in_the_recovered_window_and_keeps_offsets(self):
        model = SimpleNamespace(segments=Mock(side_effect=[iter(()), iter([(.1, .3, "بعدی", [])])]),
                                live_session=Mock(return_value=nullcontext(12)))
        word = {"start": .3, "end": .8, "text": "آزمون"}
        model.live_events = lambda handle, packet=None: [] if packet is not None else [{"type": "commit", "words": [word]}]
        stream = SimpleNamespace(codec_context=SimpleNamespace(thread_count=1), duration=2, time_base=1)
        source = SimpleNamespace(streams=SimpleNamespace(audio=[stream]))
        data = np.linspace(-.1, .1, 8000, dtype=np.float32)
        with patch.object(worker, "emit") as emit, patch.object(worker, "open_local_media", return_value=nullcontext(source)), \
                patch.object(worker, "recoverable_audio_windows", return_value=[(.5, data), (1., data)]):
            worker.convert({"media": "local", "model": "tinyasr-en-fa", "capture_words": True,
                            "threads": 2}, model, lambda phase: None)
        segments = [c.kwargs for c in emit.call_args_list if c.args == ("segment",)]
        self.assertEqual(len(segments), 2)
        self.assertEqual(segments[0], {"start": .8, "end": 1., "text": "آزمون", "stream_recovered": True,
                                       "words": [{"start": .8, "end": 1., "text": "آزمون"}]})
        self.assertNotIn("stream_recovered", segments[1])
        self.assertEqual(segments[1]["start"], 1.1)
        model.live_session.assert_called_once_with()

    def test_cuda_keeps_native_driver_and_diagnostics_separate(self):
        for capability, reject_binary, expected in (
            ((7, 5), False, "sm75"), ((7, 5), True, "ptx"), ((8, 6), False, "ptx"),
        ):
            with self.subTest(capability=capability, reject_binary=reject_binary), tempfile.TemporaryDirectory() as root:
                ptx = Path(root) / "projection.ptx"
                ptx.write_bytes(b"ptx")
                ptx.with_name("projection-sm75.cubin").write_bytes(b"cubin")
                dll = FakeCudaDriver(capability=capability, reject_binary=reject_binary)
                with patch("cuda_projection.C.WinDLL", return_value=dll, create=True) as load, \
                     patch.object(CudaProjection, "check_projection") as check:
                    gpu = CudaProjection(ptx)
                    try:
                        self.assertIs(gpu.dll, dll)
                        self.assertEqual(gpu.driver, {"cuda_api": 12080, "kernel": expected})
                        self.assertEqual(gpu.adapter["vram_mib"], 11264)
                        self.assertEqual(dll.modules[-1], expected == "sm75" and b"cubin" or b"ptx")
                        check.assert_called_once()
                        load.assert_called_once_with("nvcuda.dll", winmode=0x800)
                    finally:
                        gpu.close()
                self.assertTrue(dll.destroyed)

    def test_invalid_media_keeps_decoded_audio_and_still_reports_failure(self):
        class DamagedContainer:
            def decode(self, stream):
                for index in range(3):
                    frame = av.AudioFrame.from_ndarray(
                        np.full((1, 1600), index / 10, dtype=np.float32), format="fltp", layout="mono")
                    frame.sample_rate = 16000
                    yield frame
                raise av.error.InvalidDataError(1094995529, "damaged packet")

        windows = audio_windows(DamagedContainer(), object())
        offset, samples = next(windows)
        self.assertEqual(offset, 0)
        self.assertEqual(len(samples), 4800)
        np.testing.assert_array_equal(samples[3200:], np.full(1600, 0.2, dtype=np.float32))
        with self.assertRaises(av.error.InvalidDataError):
            next(windows)

    def test_aac_file_with_one_damaged_packet_preserves_both_sides(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "fixture.m4a"
            with av.open(str(path), mode="w", format="mp4") as output:
                stream = output.add_stream("aac", rate=16000)
                stream.layout = "mono"
                random = np.random.default_rng(42)
                for _ in range(160):
                    samples = (random.random((1, 1024), dtype=np.float32) - 0.5) * 0.1
                    frame = av.AudioFrame.from_ndarray(samples, format="fltp", layout="mono")
                    frame.sample_rate = 16000
                    for packet in stream.encode(frame):
                        output.mux(packet)
                for packet in stream.encode(None):
                    output.mux(packet)
            with worker.open_local_media(path) as source:
                packet = list(source.demux(source.streams.audio[0]))[80]
                offset, size = packet.pos, packet.size
            with path.open("r+b") as target:
                target.seek(offset)
                target.write(bytes(size))
            with worker.open_local_media(path) as source, patch.object(worker, "emit") as events:
                stream = source.streams.audio[0]
                stream.codec_context.thread_count = 2
                segments = []
                with self.assertRaises(av.error.InvalidDataError):
                    for t, block in worker.recoverable_audio_windows({"media": path}, source, stream, 60):
                        segments.append((t, len(block) / 16000))
                events.assert_called_once_with("recovery")
                self.assertEqual(len(segments), 2)
                self.assertGreater(segments[0][1], 4)
                self.assertEqual(segments[0][1], segments[1][0])
                self.assertGreater(segments[1][1], 4)

    def test_format_change_does_not_stop_a_recording(self):
        def frames():
            for rate in [44100, 48000, 16000]:
                frame = av.AudioFrame.from_ndarray(np.ones((1, rate), dtype=np.float32), format="fltp", layout="mono")
                frame.sample_rate = rate
                yield frame
        self.assertEqual(sum(len(x) for _, x in audio_windows(None, None, frames=frames())), 48000)

    def simulate_recovery(self, *, changed=False, corrupt=False):
        def frame(value):
            item = av.AudioFrame.from_ndarray(np.full((1, 1600), value, dtype=np.float32), format="fltp", layout="mono")
            item.sample_rate = 16000
            return item

        def decode(stream):
            yield frame(0.25)
            raise av.error.InvalidDataError(1094995529, "damaged packet")

        def demux(stream):
            yield SimpleNamespace(is_corrupt=False, decode=lambda: [frame(0 if changed else 0.25)])
            if corrupt:
                yield SimpleNamespace(is_corrupt=True)
            yield SimpleNamespace(is_corrupt=False, decode=lambda: [frame(0.75)])

        alternate = SimpleNamespace(codec_context=SimpleNamespace(thread_count=2))
        source = SimpleNamespace(streams=SimpleNamespace(audio=[alternate]), demux=demux)
        with patch.object(worker, "emit") as event, patch.object(worker, "open_local_media", return_value=nullcontext(source)):
            try:
                yield from worker.recoverable_audio_windows({"media": "local"}, SimpleNamespace(decode=decode), None, 10)
            finally:
                event.assert_called_once_with("recovery")
                self.assertEqual(alternate.codec_context.thread_count, 1)

    def test_clean_retry_yields_only_new_audio(self):
        self.assertEqual([(t, len(x), x[0]) for t, x in self.simulate_recovery()],
                         [(0.0, 1600, 0.25), (0.1, 1600, 0.75)])

    def test_gap_keeps_following_audio_and_reports_incomplete(self):
        results = []
        with self.assertRaises(av.error.InvalidDataError):
            for t, x in self.simulate_recovery(corrupt=True):
                results.append((t, len(x), x[0]))
        self.assertEqual(results, [(0.0, 1600, 0.25), (0.1, 1600, 0.75)])

    def test_changed_prefix_rejects_splice(self):
        results = []
        with self.assertRaisesRegex(ValueError, "changed"):
            for t, x in self.simulate_recovery(changed=True):
                results.append(t)
        self.assertEqual(results, [0.0])

    def test_media_retry_changes_decoder_threads_not_model_threads(self):
        self.assertEqual(audio_decode_threads({"threads": 8}), 2)
        self.assertEqual(audio_decode_threads({"threads": 8, "decode_threads": 1}), 1)
        self.assertEqual(audio_decode_threads({"threads": 1}), 1)

    def test_auto_gpu_skips_probes_that_cover_the_whole_file(self):
        for samples, remaining in (
            (159999, 300.0), (160000, 10.0), (224000, 14.0), (288000, 18.0),
            (288000, None), (288000, 9.0), (260000, float("nan")), (260000, float("inf")),
        ):
            with self.subTest(samples=samples, remaining=remaining):
                model = NativeTinyASR.__new__(NativeTinyASR)
                model.automatic = True
                model.gpu = object()
                model.statistics = {}
                model.probe_attempts = 0
                model.segments = Mock()
                model.enable_gpu = Mock()
                model.close_gpu = Mock(side_effect=lambda: setattr(model, "gpu", None))
                model.prepare(np.ones(samples, dtype=np.float32), remaining_seconds=remaining)
                self.assertEqual(model.statistics, {"decision": "short_audio"})
                self.assertEqual(model.probe_attempts, 0)
                model.segments.assert_not_called()
                model.enable_gpu.assert_not_called()
                model.close_gpu.assert_called_once()
                self.assertIsNone(model.gpu)

    def test_auto_gpu_requires_speed_and_matching_text(self):
        # Preserve the measured RTX 2080 Ti behavior and the independent
        # correctness guard: a faster accelerator must also match the CPU.
        for gpu_ms, gpu_text, launches, remaining, setup_ms, decision in (
            (599, "same", 3, 120, 0, "gpu_slower"),
            (100, "different", 3, 120, 0, "probe_text_mismatch"),
            (100, "same", 0, 120, 0, "no_large_projection"),
            (100, "same", 3, 120, 100, "gpu_faster"),
            # Faster on a sample but not enough savings to pay back the probe.
            (100, "same", 3, 18.0000625, 100, "gpu_slower"),
            (100, "same", 3, 60, 400, "gpu_slower"),
        ):
            with self.subTest(decision=decision):
                model = NativeTinyASR.__new__(NativeTinyASR)
                model.automatic = True
                model.fell_back = False
                model.probe_attempts = 0
                model.gpu_setup_ms = setup_ms
                model.statistics = {}
                gpu = SimpleNamespace(launches=launches, projection_ns=100, transfer_bytes=100)
                model.gpu = gpu
                model.segments = Mock(side_effect=[[(0, 1, "same")], [(0, 1, gpu_text)]])
                model.enable_gpu = Mock()
                model.close_gpu = Mock(side_effect=lambda: setattr(model, "gpu", None))
                with patch("tinyasr_native.time.perf_counter_ns", side_effect=[
                    0, 329_000_000, 329_000_000, (329 + gpu_ms) * 1_000_000,
                ]):
                    model.prepare(np.ones(18 * 16000, dtype=np.float32), remaining_seconds=remaining)
                self.assertEqual(model.statistics["decision"], decision)
                self.assertEqual(model.statistics["probe_cpu_ms"], 329)
                self.assertEqual(model.statistics["probe_gpu_ms"], gpu_ms)
                self.assertEqual(gpu.launches, 0)
                model.enable_gpu.assert_called_once()
                if decision == "gpu_faster":
                    self.assertIs(model.gpu, gpu)
                    model.close_gpu.assert_not_called()
                else:
                    self.assertIsNone(model.gpu)
                    model.close_gpu.assert_called_once()

    def test_gpu_fallback_retains_reason_and_metrics(self):
        model = NativeTinyASR.__new__(NativeTinyASR)
        model.backend = "cuda"
        model.fell_back = False
        model.statistics = {"kernel": "sm75"}
        model.gpu = SimpleNamespace(failure=GpuError("test", reason="gpu_error", status=999),
                                    launches=4, projection_ns=3_000_000, transfer_bytes=1048576)
        model.close_gpu = Mock(side_effect=lambda: setattr(model, "gpu", None))
        model.check_projection()
        self.assertEqual(model.device, "cpu_fallback")
        self.assertEqual(model.metrics(), {"kernel": "sm75", "gpu_launches": 4, "gpu_projection_ms": 3,
                                           "gpu_transfer_mib": 1, "gpu_reason": "gpu_error",
                                           "driver_code": "000003E7"})
        model.close_gpu.assert_called_once()
