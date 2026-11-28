"""Run native model and audio libraries outside the window and queue server."""
from __future__ import annotations

import base64
import ctypes
import json
import os
import shutil
import subprocess
import sys
import threading
import time
import wave
from pathlib import Path

from runtime_support import LIVE_CHUNK_BYTES, SHENAVA_MODEL_KEY, fault_code, fault_location, graphics_diagnostic


SAMPLE_RATE = 16000
WINDOW_SECONDS = 60
SHENAVA_WINDOW_SECONDS = 24


def emit(kind: str, **fields) -> None:
    print(json.dumps({"kind": kind, **fields}, ensure_ascii=True), flush=True)


def watch_parent() -> None:
    parent = os.environ.get("AVANEVIS_PARENT_PID")
    if os.name != "nt" or not parent:
        return
    kernel = ctypes.windll.kernel32
    kernel.OpenProcess.restype = ctypes.c_void_p
    handle = ctypes.c_void_p(kernel.OpenProcess(0x00100000, False, int(parent)))
    if not handle.value:
        os._exit(1)

    def wait() -> None:
        if kernel.WaitForSingleObject(handle, 0xffffffff) == 0:
            os._exit(1)
        kernel.CloseHandle(handle)

    threading.Thread(target=wait, daemon=True).start()


def phase_event(phase: str) -> None:
    emit("phase", phase=phase)


class CudaUnavailable(RuntimeError):
    def __init__(self, reason: str) -> None:
        super().__init__(f"CUDA: {reason}")
        self.reason = reason


def load_windows_cublas() -> bool:
    # CTranslate2 opens cuBLAS by basename. Preload it from its installed
    # directory so Windows can also resolve its dependencies there.
    library = "cublas64_12.dll"
    toolkits = [Path(value) for key, value in os.environ.items()
                if value and (key == "CUDA_PATH" or key.startswith("CUDA_PATH_V12_"))]
    if program_files := os.environ.get("ProgramFiles"):
        installed = Path(program_files) / "NVIDIA GPU Computing Toolkit" / "CUDA"
        toolkits.extend(sorted(installed.glob("v12.*"), reverse=True))
    directories = [root / "bin" for root in toolkits]
    directories.extend(Path(value.strip('"')) for value in os.get_exec_path() if value)
    for directory in dict.fromkeys(directories):
        if directory.is_absolute() and (path := directory / library).is_file():
            try:
                ctypes.WinDLL(str(path))
            except OSError:
                continue
            return True
    try:
        ctypes.WinDLL(library, winmode=0x1000)  # LOAD_LIBRARY_SEARCH_DEFAULT_DIRS
    except OSError:
        return False
    return True


def cuda_info() -> dict:
    info = {"supported": False}
    smi = shutil.which("nvidia-smi")
    if smi:
        try:
            output = subprocess.check_output(
                [smi, "--id=0", "--query-gpu=name,driver_version,memory.free,memory.total",
                 "--format=csv,noheader,nounits"],
                text=True, timeout=4, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                stderr=subprocess.DEVNULL,
            )
            name, driver, free, total = (part.strip() for part in output.splitlines()[0].rsplit(",", 3))
            info.update(graphics_diagnostic({"name": name, "driver_version": driver}))
            for key, value in (("vram_available_mib", free), ("vram_total_mib", total)):
                if value.isascii() and value.isdecimal() and len(value) <= 8:
                    info[key] = int(value)
        except (OSError, ValueError, IndexError, subprocess.SubprocessError):
            pass
    emit("graphics", **info)
    import ctranslate2

    try:
        if ctranslate2.get_cuda_device_count() < 1:
            return {**info, "reason": "cuda_driver" if "driver_version" in info else "no_cuda_device"}
        supported = ctranslate2.get_supported_compute_types("cuda", 0)
    except RuntimeError:
        return {**info, "reason": "cuda_driver"}
    compute = next((value for value in ("int8_float16", "float16", "int8_float32") if value in supported), None)
    if compute is None:
        return {**info, "reason": "unsupported_cuda"}
    info.update(supported=True, compute_type=compute)
    if os.name == "nt" and not load_windows_cublas():
        info.update(supported=False, reason="cuda_libraries")
    return info


def load_model(payload: dict, set_phase):
    if payload.get("model") == SHENAVA_MODEL_KEY:
        from sherpa_onnx import OfflineRecognizer

        directory = Path(payload["model_path"])
        return OfflineRecognizer.from_nemo_ctc(
            model=str(directory / "model.onnx"), tokens=str(directory / "tokens.txt"),
            num_threads=payload["threads"], provider="cpu",
        )
    device = payload["device"]
    if device == "cuda":
        info = cuda_info()
        emit("graphics", **info)
        if not info["supported"]:
            raise CudaUnavailable(info["reason"])
        set_phase("load")
        compute = info["compute_type"]
    else:
        compute = "int8"
    from faster_whisper import WhisperModel

    return WhisperModel(payload["model_path"], device=device, compute_type=compute,
                        cpu_threads=payload["threads"], num_workers=1)


def audio_windows(container, stream, window_seconds=WINDOW_SECONDS):
    import av
    import numpy as np

    resampler = av.AudioResampler(format="fltp", layout="mono", rate=SAMPLE_RATE)
    fifo = av.AudioFifo()
    target = window_seconds * SAMPLE_RATE
    tail = np.empty(0, dtype=np.float32)
    offset = 0

    def take_windows(frames):
        nonlocal offset, tail
        for frame in frames:
            # Container PTS can jump after a seek or edit. Offsets use decoded audio samples.
            frame.pts = None
            fifo.write(frame)
            while fifo.samples + len(tail) >= target:
                block = fifo.read(target - len(tail)).to_ndarray().reshape(-1)
                if len(tail):
                    block = np.concatenate((tail, block))
                # Prefer a quiet boundary inside the last eight seconds.
                hop = SAMPLE_RATE // 10
                quiet_range = block[-80 * hop:].reshape(80, hop)
                levels = np.mean(quiet_range * quiet_range, axis=1)
                cut = target
                quiet = int(np.argmin(levels))
                if levels[quiet] < 0.00012:
                    cut = target - 80 * hop + quiet * hop + hop // 2
                tail = block[cut:].copy()
                yield offset / SAMPLE_RATE, block[:cut]
                offset += cut

    for frame in container.decode(stream):
        yield from take_windows(resampler.resample(frame))
    yield from take_windows(resampler.resample(None))
    if fifo.samples:
        tail = np.concatenate((tail, fifo.read().to_ndarray().reshape(-1)))
    if len(tail):
        yield offset / SAMPLE_RATE, tail


def nava_segments(model, audio):
    from faster_whisper.vad import VadOptions, get_speech_timestamps

    maximum = 28 * SAMPLE_RATE
    ranges = []
    for span in get_speech_timestamps(
        audio, VadOptions(max_speech_duration_s=28, min_silence_duration_ms=500), sampling_rate=SAMPLE_RATE,
    ):
        start, end = span["start"], span["end"]
        if ranges and start - ranges[-1][1] <= 2 * SAMPLE_RATE and end - ranges[-1][0] <= maximum:
            ranges[-1] = (ranges[-1][0], end)
        else:
            ranges.append((start, end))
    for start, end in ranges:
        for begin in range(start, end, maximum):
            finish = min(begin + maximum, end)
            parts, _ = model.transcribe(
                audio[begin:finish], language="fa", beam_size=1, temperature=0.0,
                without_timestamps=True, condition_on_previous_text=False,
            )
            yield begin / SAMPLE_RATE, finish / SAMPLE_RATE, " ".join(
                item.text.strip() for item in parts if item.text.strip()
            )


def givia_segments(model, audio, prompt: str):
    parts, _ = model.transcribe(
        audio, language="fa", beam_size=5, vad_filter=True,
        vad_parameters={"min_silence_duration_ms": 500}, condition_on_previous_text=True,
        initial_prompt=prompt or None,
    )
    for item in parts:
        yield item.start, item.end, item.text.strip()


def shenava_segments(model, audio):
    import numpy as np

    duration = len(audio) / SAMPLE_RATE
    if len(audio) < SAMPLE_RATE:
        audio = np.pad(audio, (0, SAMPLE_RATE - len(audio)))
    stream = model.create_stream()
    stream.accept_waveform(SAMPLE_RATE, audio)
    model.decode_stream(stream)
    yield 0.0, duration, stream.result.text.strip()


def convert(payload: dict, model, set_phase) -> None:
    import av

    set_phase("decode")
    with av.open(payload["media"], mode="r", metadata_errors="ignore") as container:
        if not container.streams.audio:
            raise ValueError("No audio stream")
        stream = container.streams.audio[0]
        stream.codec_context.thread_count = max(1, min(payload["threads"], 2))
        duration = float(stream.duration * stream.time_base) if stream.duration and stream.time_base else (
            float(container.duration) / av.time_base if container.duration else 0.0
        )
        emit("audio", duration=max(0, duration))
        key = payload["model"]
        window_seconds = SHENAVA_WINDOW_SECONDS if key == SHENAVA_MODEL_KEY else WINDOW_SECONDS
        prompt = ""
        actual = 0.0
        for offset, audio in audio_windows(container, stream, window_seconds):
            actual = offset + len(audio) / SAMPLE_RATE
            set_phase("transcribe")
            if key == SHENAVA_MODEL_KEY:
                parts = shenava_segments(model, audio)
            elif key == "nava-ct2":
                parts = nava_segments(model, audio)
            else:
                parts = givia_segments(model, audio, prompt)
            for start, end, text in parts:
                start = max(0.0, min(start, len(audio) / SAMPLE_RATE))
                end = max(start, min(end, len(audio) / SAMPLE_RATE))
                if text:
                    prompt = (prompt + " " + text)[-160:]
                    emit("segment", start=offset + start, end=offset + end, text=text)
            emit("progress", seconds=actual)
            set_phase("decode")
        if not actual:
            raise ValueError("No decodable audio")
        emit("done", duration=actual)


def convert_live(payload: dict, model, set_phase) -> None:
    import numpy as np

    samples = 0
    set_phase("decode")
    with wave.open(payload["media"], "wb") as recording:
        recording.setparams((1, 2, SAMPLE_RATE, 0, "NONE", "not compressed"))
        for line in sys.stdin:
            if not line.strip():
                emit("heartbeat")
                continue
            pcm = base64.b64decode(line.strip(), validate=True)
            if not pcm or len(pcm) > LIVE_CHUNK_BYTES or len(pcm) % 2:
                raise ValueError("Invalid microphone audio packet")
            recording.writeframes(pcm)
            audio = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768
            offset = samples / SAMPLE_RATE
            samples += len(audio)
            set_phase("transcribe")
            for start, end, text in shenava_segments(model, audio):
                if text:
                    emit("segment", start=offset + start, end=offset + end, text=text)
            emit("progress", seconds=samples / SAMPLE_RATE)
            set_phase("decode")
    emit("done", duration=samples / SAMPLE_RATE)


def benchmark(model, nava: bool) -> float:
    import numpy as np

    t = np.arange(8 * SAMPLE_RATE, dtype=np.float32) / SAMPLE_RATE
    # Exercise the same encoder and decoder without relying on a recording.
    sample = (np.sin(2 * np.pi * 177 * t) * (0.03 + 0.02 * np.sin(t * 9))).astype(np.float32)

    def once() -> None:
        parts, _ = model.transcribe(sample, language="fa", vad_filter=False, temperature=0.0,
                                    beam_size=1 if nava else 5, without_timestamps=nava)
        for _ in parts:
            pass

    once()
    timings = []
    for _ in range(2):
        started = time.perf_counter()
        once()
        timings.append(time.perf_counter() - started)
    return sum(timings) / len(timings)


def main() -> None:
    watch_parent()
    payload = json.loads(sys.stdin.readline())
    action = payload["action"]
    phase = "benchmark" if action == "capability" or payload.get("device") == "cuda" else "load"

    def set_phase(value: str) -> None:
        nonlocal phase
        phase = value
        phase_event(value)

    try:
        set_phase(phase)
        if action == "capability":
            emit("done", **cuda_info())
            return
        model = load_model(payload, set_phase)
        emit("loaded")
        if action == "convert":
            convert(payload, model, set_phase)
        elif action == "live":
            convert_live(payload, model, set_phase)
        elif action == "benchmark":
            set_phase("benchmark")
            emit("done", seconds=benchmark(model, payload["model"] == "nava-ct2"))
        else:
            if payload.get("model") == SHENAVA_MODEL_KEY:
                import numpy as np

                next(shenava_segments(model, np.zeros(SAMPLE_RATE, dtype=np.float32)))
            emit("done")
    except Exception as error:
        device = payload.get("device", "cpu")
        reason = None
        if isinstance(error, CudaUnavailable):
            reason = error.reason
        elif device == "cuda":
            reason = cuda_failure_reason(error)
        emit("error", code="gpu_error" if reason else fault_code(error, phase, device),
             location=fault_location(error), reason=reason)


def cuda_failure_reason(error: Exception) -> str | None:
    message = str(error).lower()
    if any(name in message for name in ("cublas64_", "libcublas.so", "cudnn64_", "libcudnn.so")):
        return "cuda_libraries"
    if ("cuda" in message and "out of memory" in message) or any(marker in message for marker in (
        "cuda_error_out_of_memory", "cublas_status_alloc_failed", "cudnn_status_alloc_failed",
    )):
        return "gpu_memory"
    if "no kernel image" in message or "cublas_status_arch_mismatch" in message:
        return "cuda_kernel"
    if any(token in message for token in ("cuda", "cublas", "cudnn")):
        return "cuda_error"
    return None


if __name__ == "__main__":
    main()
