"""Use the TinyASR C API in the isolated inference process."""

import ctypes as C
import json
import math
import time
from contextlib import contextmanager
from pathlib import Path

from gpu_projection import PROJECTION
from runtime_support import NATIVE_TINYASR_LIBRARY
from tinyasr_engine import RUNTIME_DIR, model_files, word_segment


class NativeTinyASR:
    MINIMUM_TERMS = {"direct3d": 24_000_000, "cuda": 8_000_000}

    def __init__(self, path: Path, threads: int, beam: int, language: str, *,
                 unpacked: bool, backend: str, automatic: bool = False, dedicated=False) -> None:
        self.language = language.encode("ascii")
        self.beam = beam
        self.gpu = None
        self.model = None
        self.fell_back = False
        self.backend = backend
        self.automatic = automatic
        self.probe_attempts = 0
        self.gpu_setup_ms = 0
        self.statistics = {}
        self.library = C.CDLL(str(RUNTIME_DIR / NATIVE_TINYASR_LIBRARY))
        addr, string, size, unsigned = C.c_void_p, C.c_char_p, C.c_size_t, C.c_uint
        for name, result, arguments in (
            ("tinyasr_load", addr, (string, size, string, size, addr, size)),
            ("tinyasr_set_threads", None, (addr, unsigned)),
            ("tinyasr_free", None, (addr,)),
            ("tinyasr_file_new", addr, (addr, addr, size, string, unsigned)),
            ("tinyasr_file_next", string, (addr,)),
            ("tinyasr_file_free", None, (addr,)),
            ("tinyasr_session_new", addr, (addr, string, string, addr, unsigned, C.c_int)),
            ("tinyasr_session_push", string, (addr, addr, size)),
            ("tinyasr_session_finish", string, (addr,)),
            ("tinyasr_session_free", None, (addr,)),
        ):
            function = getattr(self.library, name)
            function.restype = result
            function.argtypes = arguments
        try:
            if backend in {"cuda", "direct3d"}:
                projection = self.library.avanevis_set_projection
                projection.restype = None
                projection.argtypes = (PROJECTION, size)
            gpu_started = time.perf_counter_ns()
            if backend == "cuda":
                from cuda_projection import CudaProjection

                self.gpu = CudaProjection(RUNTIME_DIR / "projection.ptx")
            elif backend == "direct3d":
                from d3d_projection import DirectCompute

                self.gpu = DirectCompute(RUNTIME_DIR / "projection.cso")
            if self.gpu:
                self.gpu_setup_ms = (time.perf_counter_ns() - gpu_started) / 1_000_000
                self.statistics.update(adapter=self.gpu.adapter, **self.gpu.driver)
                if not automatic:
                    self.enable_gpu()
            weights, vad = model_files(path, language, unpacked, dedicated)
            error = C.create_string_buffer(256)
            self.model = self.library.tinyasr_load(weights, len(weights), vad, len(vad), error, len(error))
            if not self.model:
                raise RuntimeError(error.value.decode("utf-8", "replace") or "TinyASR could not load its weights")
            self.library.tinyasr_set_threads(self.model, threads)
        except Exception:
            self.close()
            raise

    @property
    def device(self):
        if self.fell_back:
            return "cpu_fallback"
        return self.backend if self.gpu and self.gpu.launches else "cpu"

    def enable_gpu(self):
        self.library.avanevis_set_projection(self.gpu.callback, self.MINIMUM_TERMS[self.backend])

    def prepare(self, audio, *, remaining_seconds=None):
        """In automatic mode compare the same short piece of real speech."""
        if not self.gpu or not self.automatic or "decision" in self.statistics:
            return
        rate = 16000
        size = min(len(audio), 18 * rate)
        remaining = len(audio) / rate
        if remaining_seconds is not None and math.isfinite(remaining_seconds):
            remaining = max(remaining, remaining_seconds)
        # When the probe spans all remaining audio, its CPU pass alone
        # consumes the entire possible saving. Skip both trial decodes.
        if len(audio) < 10 * rate or remaining <= size / rate:
            self.statistics["decision"] = "short_audio"
            self.close_gpu()
            return
        self.probe_attempts += 1
        # Try the loudest short window to skip silent introductions. The probe
        # never contributes words or timing offsets to the result.
        candidates = [audio[start:start + size] for start in range(0, len(audio) - size + 1, 6 * rate)]
        sample = max(candidates, key=lambda piece: float((piece * piece).mean()))
        started = time.perf_counter_ns()
        cpu = list(self.segments(sample))
        cpu_ms = (time.perf_counter_ns() - started) // 1_000_000
        if not cpu:
            if self.probe_attempts >= 3:
                self.statistics["decision"] = "no_speech"
                self.close_gpu()
            return
        self.enable_gpu()
        started = time.perf_counter_ns()
        accelerator = self.gpu
        accelerated = list(self.segments(sample))
        gpu_ms = (time.perf_counter_ns() - started) // 1_000_000
        self.statistics.update(probe_cpu_ms=cpu_ms, probe_gpu_ms=gpu_ms, probe_audio_ms=len(sample) * 1000 // rate)
        if self.fell_back:
            self.statistics["decision"] = "gpu_error"
            return
        launched = accelerator.launches > 0
        accelerator.launches = accelerator.projection_ns = accelerator.transfer_bytes = 0
        same_text = " ".join(part[2] for part in cpu) == " ".join(part[2] for part in accelerated)
        # A faster kernel alone does not mean a faster file. Charge both
        # comparisons and the GPU's setup to the predicted total; if duration
        # is unknown, assume only the samples we have already decoded.
        predicted_saving = (cpu_ms - gpu_ms) * remaining / (len(sample) / rate)
        probe_cost = cpu_ms + gpu_ms + self.gpu_setup_ms
        faster = gpu_ms * 1.10 < cpu_ms and predicted_saving > probe_cost
        if not launched or not same_text or not faster:
            self.statistics["decision"] = (
                "no_large_projection" if not launched else "probe_text_mismatch" if not same_text else "gpu_slower"
            )
            self.close_gpu()
        else:
            self.statistics["decision"] = "gpu_faster"

    def metrics(self):
        if not self.gpu:
            return dict(self.statistics)
        return {**self.statistics, "gpu_launches": self.gpu.launches,
                "gpu_projection_ms": self.gpu.projection_ns // 1_000_000,
                "gpu_transfer_mib": self.gpu.transfer_bytes // (1024 * 1024)}

    def segments(self, audio, *, include_words=False):
        if not len(audio):
            return
        pcm = audio.astype("float32", order="C", copy=False)
        handle = self.library.tinyasr_file_new(self.model, pcm.ctypes.data, len(pcm), self.language, self.beam)
        if not handle:
            raise RuntimeError("TinyASR could not open the decoded audio")
        try:
            while True:
                data = self.library.tinyasr_file_next(handle)
                self.check_projection()
                if data is None:
                    break
                words = json.loads(data)
                if part := word_segment(words):
                    yield (*part, words) if include_words else part
        finally:
            self.library.tinyasr_file_free(handle)

    @contextmanager
    def live_session(self):
        handle = self.library.tinyasr_session_new(self.model, self.language, self.language, None, self.beam, 1)
        if not handle:
            raise RuntimeError("TinyASR could not start a live session")
        try:
            yield handle
        finally:
            self.library.tinyasr_session_free(handle)

    def live_events(self, handle, audio=None):
        if audio is None:
            data = self.library.tinyasr_session_finish(handle)
        else:
            pcm = audio.astype("float32", order="C", copy=False)
            data = self.library.tinyasr_session_push(handle, pcm.ctypes.data, len(pcm))
        self.check_projection()
        return json.loads(data)

    def check_projection(self):
        if self.gpu and self.gpu.failure:
            # The encoder reran the failed projection on the CPU within the same inference.
            failure = self.gpu.failure
            self.statistics.update(self.metrics(), gpu_reason=failure.reason)
            if failure.status is not None:
                self.statistics["driver_code"] = f"{failure.status & 0xFFFFFFFF:08X}"
            self.close_gpu()
            self.fell_back = True

    def close_gpu(self):
        if self.gpu:
            self.library.avanevis_set_projection(PROJECTION(), 0)
            self.gpu.close()
            self.gpu = None

    def close(self):
        self.close_gpu()
        if self.model:
            self.library.tinyasr_free(self.model)
            self.model = None
