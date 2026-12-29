"""Run native model and audio libraries outside the window and queue server."""
from __future__ import annotations

import base64
import ctypes
import hashlib
import json
import os
import sys
import threading
import time
import tempfile
import wave
from contextlib import contextmanager, nullcontext
from itertools import chain
from pathlib import Path

from support_diagnostics import peak_working_set_mib
from model_setup import DIARIZATION_PACKAGE
from runtime_support import (
    GIVIA_V5_PACKAGE, LIVE_CHUNK_BYTES, LIVE_MODELS, NEMOTRON_MODEL_KEY,
    SHENAVA_MODEL_KEY, TARANEH_MODEL_KEY, TINYASR_LIVE_PACKAGES, TINYASR_MODEL_KEY,
    TINYASR_MODELS, TINYASR_PERSIAN_PACKAGE, UNPACKED_TINYASR_PACKAGES, fault_code, fault_location,
)


SAMPLE_RATE = 16000
WINDOW_SECONDS = 60
SHENAVA_WINDOW_SECONDS = 24
NEMOTRON_CHUNK_SAMPLES = 1120 * SAMPLE_RATE // 1000


def emit(kind: str, **fields) -> None:
    print(json.dumps({"kind": kind, **fields}, ensure_ascii=True), flush=True)


def emit_metrics(model, *, memory=False) -> None:
    values = model.metrics() if hasattr(model, "metrics") else {}
    if memory and (peak := peak_working_set_mib()) is not None:
        values["peak_working_set_mib"] = peak
    if values:
        emit("metrics", **values)


def watch_parent() -> None:
    parent = os.environ.get("AVANEVIS_PARENT_PID")
    if not parent:
        return
    if sys.platform in {"linux", "darwin"}:
        def watch_unix() -> None:
            while os.getppid() == int(parent):
                time.sleep(0.5)
            os._exit(1)

        threading.Thread(target=watch_unix, daemon=True).start()
        return
    if os.name != "nt":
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


def load_model(payload: dict):
    key = payload["model"]
    directory = Path(payload["model_path"])
    if key in TINYASR_MODELS:
        backend = payload.get("backend", "wasm")
        if backend in {"native", "cuda", "direct3d"}:
            from tinyasr_native import NativeTinyASR

            return NativeTinyASR(directory, payload["threads"], payload.get("beam", 1),
                                 payload.get("language", "fa"), unpacked=key in UNPACKED_TINYASR_PACKAGES,
                                 backend=backend, automatic=payload.get("automatic", False),
                                 dedicated=key == TINYASR_PERSIAN_PACKAGE)
        from tinyasr_engine import TinyASR

        return TinyASR(directory, threads=payload["threads"], beam=payload.get("beam", 1),
                       language=payload.get("language", "fa"), unpacked=key in UNPACKED_TINYASR_PACKAGES,
                       dedicated=key == TINYASR_PERSIAN_PACKAGE)
    if key == SHENAVA_MODEL_KEY:
        from sherpa_onnx import OfflineRecognizer

        return OfflineRecognizer.from_nemo_ctc(
            model=str(directory / "model.onnx"), tokens=str(directory / "tokens.txt"),
            num_threads=payload["threads"], provider="cpu",
        )
    if key == NEMOTRON_MODEL_KEY:
        from sherpa_onnx import OnlineRecognizer

        return OnlineRecognizer.from_transducer(
            tokens=str(directory / "tokens.txt"), encoder=str(directory / "encoder.int8.onnx"),
            decoder=str(directory / "decoder.int8.onnx"), joiner=str(directory / "joiner.int8.onnx"),
            num_threads=payload["threads"], provider="cpu", decoding_method="greedy_search",
            enable_endpoint_detection=True,
            rule3_min_utterance_length=30.0,
        )
    from faster_whisper import WhisperModel

    return WhisperModel(payload["model_path"], device="cpu", compute_type="int8",
                        cpu_threads=payload["threads"], num_workers=1)


def audio_windows(container, stream, window_seconds=WINDOW_SECONDS, *, frames=None):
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

    # A corrupt/truncated stream may fail after yielding valid audio but before
    # a full transcription window has been collected. Deliver those samples,
    # then propagate the decoder failure so the result remains marked partial.
    decode_error = None
    frames = iter(container.decode(stream) if frames is None else frames)
    source_format = None
    while True:
        try:
            frame = next(frames)
        except StopIteration:
            break
        except (av.error.InvalidDataError, av.error.EOFError, ValueError) as error:
            decode_error = error
            break
        try:
            # Concatenated recordings may change layout or rate mid-stream.
            current = (frame.format.name, frame.layout.name, frame.sample_rate)
            if source_format and source_format != current:
                yield from take_windows(resampler.resample(None))
                resampler = av.AudioResampler(format="fltp", layout="mono", rate=SAMPLE_RATE)
            source_format = current
            yield from take_windows(resampler.resample(frame))
        except (av.error.InvalidDataError, av.error.EOFError, ValueError) as error:
            decode_error = error
            break
    if decode_error is None:
        yield from take_windows(resampler.resample(None))
    if fifo.samples:
        tail = np.concatenate((tail, fifo.read().to_ndarray().reshape(-1)))
    if len(tail):
        yield offset / SAMPLE_RATE, tail
    if decode_error is not None:
        raise decode_error


def recovery_frames(container, stream):
    """Continue past a bounded number of corrupt packets. Never certify a gap as success."""
    import av

    damaged = 0
    for packet in container.demux(stream):
        try:
            if packet.is_corrupt:
                raise av.error.InvalidDataError(1094995529, "Corrupt packet")
            yield from packet.decode()
        except av.error.InvalidDataError:
            damaged += 1
            if damaged > 16:
                raise
    if damaged:
        raise av.error.InvalidDataError(1094995529, "Incomplete audio after packet recovery")


def recoverable_audio_windows(payload, container, stream, window_seconds):
    """Retry decoding once, without re-transcribing or splicing a different prefix."""
    import av

    prefix = hashlib.sha256()
    delivered = 0
    try:
        for offset, samples in audio_windows(container, stream, window_seconds):
            prefix.update(samples)
            delivered += len(samples)
            yield offset, samples
        return
    except (av.error.InvalidDataError, av.error.EOFError, ValueError):
        emit("recovery")

    replay = hashlib.sha256()
    with open_local_media(payload["media"]) as retry:
        if not retry.streams.audio:
            raise ValueError("Missing audio stream")
        alternate = retry.streams.audio[0]
        alternate.codec_context.thread_count = 1
        pending = delivered
        for _, samples in audio_windows(retry, alternate, window_seconds,
                                        frames=recovery_frames(retry, alternate)):
            if pending:
                skip = min(pending, len(samples))
                replay.update(samples[:skip])
                pending -= skip
                samples = samples[skip:]
                if not pending and replay.digest() != prefix.digest():
                    raise ValueError("Decoded audio changed on retry")
            if len(samples):
                yield delivered / SAMPLE_RATE, samples
                delivered += len(samples)
        if pending:
            raise ValueError("Incomplete audio on retry")


def audio_decode_threads(payload):
    return max(1, min(payload.get("decode_threads", 2), payload["threads"], 2))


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


def timestamped_whisper_segments(model, audio, beam: int):
    parts, _ = model.transcribe(
        audio, language="fa", beam_size=beam, temperature=0.0, without_timestamps=False,
        vad_filter=True, vad_parameters={"min_silence_duration_ms": 500}, condition_on_previous_text=False,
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


class NemotronStream:
    def __init__(self, recognizer):
        import numpy as np

        self.recognizer = recognizer
        self.stream = recognizer.create_stream()
        self.stream.set_option("language", "fa-IR")
        # Prime the encoder so the export can recognize words at the very start.
        self.stream.accept_waveform(SAMPLE_RATE, np.zeros(SAMPLE_RATE // 2, dtype=np.float32))
        self.samples = 0
        self.start = 0.0
        self.preview = ""

    @property
    def duration(self):
        return self.samples / SAMPLE_RATE

    def accept(self, audio):
        self.stream.accept_waveform(SAMPLE_RATE, audio)
        self.samples += len(audio)
        yield from self.decode()

    def decode(self):
        while self.recognizer.is_ready(self.stream):
            self.recognizer.decode_stream(self.stream)
            self.preview = self.recognizer.get_result(self.stream).strip()
            if self.recognizer.is_endpoint(self.stream):
                if self.preview:
                    yield self.start, self.duration, self.preview
                self.start = self.duration
                self.preview = ""
                self.recognizer.reset(self.stream)

    def finish(self):
        import numpy as np

        if not self.samples:
            return
        # Feature extraction and the streaming encoder need trailing context to decode the last chunk.
        self.stream.accept_waveform(SAMPLE_RATE, np.zeros(2 * NEMOTRON_CHUNK_SAMPLES, dtype=np.float32))
        self.stream.input_finished()
        yield from self.decode()
        if self.preview:
            yield self.start, self.duration, self.preview
            self.preview = ""


def emit_segments(parts):
    for start, end, text in parts:
        if text:
            emit("segment", start=start, end=end, text=text)


@contextmanager
def open_local_media(path):
    import av

    def deny_external(*args):
        raise ValueError("Only single local media files are supported")

    with open(path, "rb") as stream, av.open(
        stream, mode="r", metadata_errors="ignore", io_open=deny_external,
        options={"protocol_whitelist": "pipe"},
    ) as container:
        yield container


def quiet_english_input(audio):
    """Return recognizer input and whether a live stream is still below normal level."""
    low, high = float(audio.min()), float(audio.max())
    if not (-0.01 < low <= high < 0.01):
        return audio, False
    # Leave digital silence, constant offsets and the quantization floor alone.
    # A fixed gain keeps even the largest eligible peak below 0.16 of full scale.
    return (audio * 16 if high - low > 0.001 else audio), True


def replay_file_window(model, audio, capture_words):
    """Run the same PCM through the streaming recognizer, without opening a microphone."""
    from tinyasr_engine import live_word_segment

    def committed(events):
        for event in events:
            if event["type"] != "commit":
                continue
            words = event["words"]
            if part := live_word_segment(words):
                yield (*part, words) if capture_words else part

    # Match the 320 ms live packets, including a final short packet. Never use
    # preview text: it can be superseded by a later commit or the final flush.
    width = SAMPLE_RATE * 320 // 1000
    with model.live_session() as handle:
        for begin in range(0, len(audio), width):
            yield from committed(model.live_events(handle, audio[begin:begin + width]))
        yield from committed(model.live_events(handle))


def tinyasr_file_segments(model, audio, key, capture_words):
    """Keep normal decoding intact. Retry only a wholly missed, non-quiet window."""
    parts = iter(model.segments(audio, include_words=True) if capture_words else model.segments(audio))
    first = next(parts, None)
    if first is not None:
        return chain((first,), parts), False
    if key not in TINYASR_LIVE_PACKAGES or len(audio) < SAMPLE_RATE // 4:
        return (), False
    # Skip silence, constant offsets and the quantization floor. This is only
    # a cost guard; the model still decides whether speech was present.
    if not (float(audio.max()) - float(audio.min()) > 0.001):
        return (), False
    return replay_file_window(model, audio, capture_words), True


def timed_words(words, offset, duration, floor):
    for word in words:
        start = max(floor, min(word["start"], duration))
        end = max(start, min(word["end"], duration))
        text = word["text"].strip()
        if text:
            item = {"start": offset + start, "end": offset + end, "text": text}
            if word.get("join"):
                item["join"] = True
            yield item
        floor = start


def convert(payload: dict, model, set_phase) -> None:
    import av

    set_phase("decode")
    with open_local_media(payload["media"]) as container:
        if not container.streams.audio:
            raise ValueError("No audio stream")
        stream = container.streams.audio[0]
        stream.codec_context.thread_count = audio_decode_threads(payload)
        duration = float(stream.duration * stream.time_base) if stream.duration and stream.time_base else (
            float(container.duration) / av.time_base if container.duration else 0.0
        )
        emit("audio", duration=max(0, duration))
        key = payload["model"]
        window_seconds = SHENAVA_WINDOW_SECONDS if key == SHENAVA_MODEL_KEY else WINDOW_SECONDS
        streaming = NemotronStream(model) if key == NEMOTRON_MODEL_KEY else None
        prompt = ""
        actual = 0.0
        device = "cpu"
        capture_words = payload.get("capture_words", False)
        for offset, audio in recoverable_audio_windows(payload, container, stream, window_seconds):
            window_duration = len(audio) / SAMPLE_RATE
            actual = offset + window_duration
            word_floor = 0.0
            replayed = False
            set_phase("transcribe")
            if streaming:
                for begin in range(0, len(audio), NEMOTRON_CHUNK_SAMPLES):
                    emit_segments(streaming.accept(audio[begin:begin + NEMOTRON_CHUNK_SAMPLES]))
                    emit("progress", seconds=streaming.duration)
                set_phase("decode")
                continue
            elif key == SHENAVA_MODEL_KEY:
                parts = shenava_segments(model, audio)
            elif key in TINYASR_MODELS:
                if key == TINYASR_MODEL_KEY and payload.get("language") == "en":
                    audio, _ = quiet_english_input(audio)
                if hasattr(model, "prepare"):
                    model.prepare(audio, remaining_seconds=max(0.0, duration - offset))
                parts, replayed = tinyasr_file_segments(model, audio, key, capture_words)
            elif key == "nava-ct2":
                parts = nava_segments(model, audio)
            elif key in {GIVIA_V5_PACKAGE, TARANEH_MODEL_KEY}:
                parts = timestamped_whisper_segments(model, audio, beam=1 if key == GIVIA_V5_PACKAGE else 3)
            else:
                parts = givia_segments(model, audio, prompt)
            for start, end, text, *details in parts:
                used = getattr(model, "device", "cpu") if key in TINYASR_MODELS else "cpu"
                if used != device:
                    device = used
                    emit("device", device=device)
                start = max(0.0, min(start, window_duration))
                end = max(start, min(end, window_duration))
                if text:
                    prompt = (prompt + " " + text)[-160:]
                    extra = {"stream_recovered": True} if replayed else {}
                    if details:
                        words = list(timed_words(details[0], offset, window_duration, word_floor))
                        if words:
                            word_floor = words[-1]["start"] - offset
                        extra["words"] = words
                    emit("segment", start=offset + start, end=offset + end, text=text, **extra)
            if key in TINYASR_MODELS and (used := getattr(model, "device", "cpu")) != device:
                device = used
                emit("device", device=device)
            emit_metrics(model)
            emit("progress", seconds=actual)
            set_phase("decode")
        if not actual:
            raise ValueError("No decodable audio")
        if streaming:
            set_phase("transcribe")
            emit_segments(streaming.finish())
        emit_metrics(model, memory=True)
        emit("done", duration=actual)


def diarize(payload, set_phase):
    import numpy as np
    from diarization import build_conversation
    from meeting_lab.fusion import align_words, analyze, group_words, review_attribution, review_pairs
    from meeting_lab.nemotron import create_engine
    from meeting_lab.voices import Voices

    started = time.monotonic()
    weights = Path(payload["model_path"])
    engine = create_engine(weights, payload["threads"])
    voices = Voices(weights / "embedding.onnx", payload["threads"])
    if payload["action"] == "verify":
        sample = np.sin(np.arange(SAMPLE_RATE, dtype=np.float32) * (2 * np.pi * 180 / SAMPLE_RATE)) * 0.1
        if engine(sample).shape != (100, 8) or voices.encode(sample) is None:
            raise ValueError("Speaker models failed their inference check")
        emit("done")
        return

    loaded = time.monotonic()
    set_phase("diarize")
    job_path = Path(payload["job_path"])
    words = json.loads(job_path.read_text(encoding="utf-8"))["words"]
    samples = 0
    # Windows removes this temporary file when the worker handle closes, even if killed.
    with tempfile.TemporaryFile(dir=job_path.parent) as pcm:
        with open_local_media(payload["media"]) as container:
            stream = container.streams.audio[0]
            stream.codec_context.thread_count = audio_decode_threads(payload)
            for _, block in audio_windows(container, stream):
                pcm.write(block.tobytes())
                samples += len(block)
                emit("pcm", seconds=samples / SAMPLE_RATE)
        if not samples or (expected := payload.get("duration_samples")) not in (None, samples):
            raise ValueError("Diarization and recognition audio clocks differ")
        pcm.flush()
        audio = np.memmap(pcm, mode="r", dtype=np.float32, shape=(samples,))
        decoded = time.monotonic()
        try:
            def windows(audio, step):
                return engine(audio, step, progress=lambda done, total: emit("windows", done=done, total=total))

            result = analyze(audio, windows, voices)
            result["review_pairs"] = review_pairs(audio, result, voices)
        finally:
            del audio
    identified = time.monotonic()
    set_phase("align")
    groups = group_words(review_attribution(align_words(words, result), result))
    conversation = build_conversation(result, groups, words, payload.get("speaker_limit", 0))
    finished = time.monotonic()
    emit("done", conversation=conversation, elapsed=round(finished - started, 3),
         load_seconds=round(loaded - started, 3), decode_seconds=round(decoded - loaded, 3),
         speaker_seconds=round(identified - decoded, 3), alignment_seconds=round(finished - identified, 3),
         peak_working_set_mib=peak_working_set_mib())


def emit_goya_live(events, duration):
    from tinyasr_engine import live_word_segment

    for event in events:
        if event["type"] == "commit":
            if part := live_word_segment(event["words"]):
                start, end, text = part
                start = max(0.0, min(start, duration))
                emit("segment", start=start, end=max(start, min(end, duration)), text=text)
        elif event["type"] == "partial":
            part = live_word_segment(event["open"] + event["tail"])
            start, end, text = part if part else (duration, duration, "")
            emit("preview", start=max(0.0, min(start, duration)), end=min(end, duration), text=text)


def convert_live(payload: dict, model, set_phase) -> None:
    import numpy as np

    samples = 0
    key = payload["model"]
    streaming = NemotronStream(model) if key == NEMOTRON_MODEL_KEY else None
    goya_session = model.live_session() if key in TINYASR_LIVE_PACKAGES else nullcontext()
    quiet_english = key == TINYASR_MODEL_KEY and payload.get("language") == "en"
    device = "cpu"
    with goya_session as goya, wave.open(payload["media"], "wb") as recording:
        recording.setparams((1, 2, SAMPLE_RATE, 0, "NONE", "not compressed"))
        emit("loaded")
        set_phase("decode")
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
            if streaming:
                emit_segments(streaming.accept(audio))
                emit("preview", start=streaming.start, end=streaming.duration, text=streaming.preview)
            elif goya is not None:
                # Never alter the WAV. Once we receive a normal-level packet,
                # leave subsequent pauses and quiet syllables at their own level.
                if quiet_english:
                    audio, quiet_english = quiet_english_input(audio)
                emit_goya_live(model.live_events(goya, audio), samples / SAMPLE_RATE)
                if (used := getattr(model, "device", "cpu")) != device:
                    device = used
                    emit("device", device=device)
            else:
                emit_segments((offset + start, offset + end, text) for start, end, text in shenava_segments(model, audio))
            emit("progress", seconds=samples / SAMPLE_RATE)
            set_phase("decode")
        if streaming:
            set_phase("transcribe")
            emit_segments(streaming.finish())
        elif goya is not None:
            set_phase("transcribe")
            emit_goya_live(model.live_events(goya), samples / SAMPLE_RATE)
            if (used := getattr(model, "device", "cpu")) != device:
                emit("device", device=used)
    emit_metrics(model, memory=True)
    emit("done", duration=samples / SAMPLE_RATE)


def main() -> None:
    watch_parent()
    payload = json.loads(sys.stdin.readline())
    action = payload["action"]
    phase = "load"
    model = None

    def set_phase(value: str) -> None:
        nonlocal phase
        phase = value
        phase_event(value)

    try:
        set_phase(phase)
        if payload["model"] == DIARIZATION_PACKAGE:
            diarize(payload, set_phase)
            return
        model = load_model(payload)
        emit_metrics(model)
        if action == "convert":
            emit("loaded")
            convert(payload, model, set_phase)
        elif action == "live":
            if payload["model"] not in LIVE_MODELS and payload["model"] not in TINYASR_LIVE_PACKAGES:
                raise ValueError("Unsupported model for microphone capture")
            convert_live(payload, model, set_phase)
        else:
            emit("loaded")
            key = payload["model"]
            if key in TINYASR_MODELS | set(LIVE_MODELS):
                import numpy as np

                silence = np.zeros(SAMPLE_RATE, dtype=np.float32)
                if key in TINYASR_MODELS:
                    for _ in model.segments(silence):
                        pass
                elif key == NEMOTRON_MODEL_KEY:
                    stream = NemotronStream(model)
                    list(stream.accept(silence))
                    list(stream.finish())
                else:
                    next(shenava_segments(model, silence))
            emit("done")
    except Exception as error:
        from gpu_projection import GpuError

        details = fault_location(error)
        code = fault_code(error, phase)
        if isinstance(error, GpuError):
            code = "gpu_error"
            details["gpu_reason"] = error.reason
            if error.status is not None:
                details["driver_code"] = f"{error.status & 0xFFFFFFFF:08X}"
        emit("error", code=code, location=details)
    finally:
        if model is not None and payload["model"] in TINYASR_MODELS:
            model.close()


if __name__ == "__main__":
    main()
