"""Access the upstream TinyASR file recognizer from the isolated worker."""

from __future__ import annotations

import ctypes
import gzip
import json
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path

import wasmtime


RUNTIME_DIR = Path(__file__).parent / "tinyasr-runtime"
STACK_BYTES = 1024 * 1024
MEMORY_BYTES = 512 * 1024 * 1024


def model_files(path: Path, language: str, unpacked: bool, dedicated=False):
    weight_file = "fa.tzf" if dedicated else "ar.tzf" if language == "ar" else "en-fa.tzf"
    def contents(name: str) -> bytes:
        asset = path / name if unpacked else path / f"{name}.gz"
        with (asset.open("rb") if unpacked else gzip.open(asset, "rb")) as source:
            return source.read()

    return contents(weight_file), contents("silero_vad.onnx")


def word_segment(words):
    if words:
        text = " ".join(word["text"] for word in words).strip()
        if text:
            return words[0]["start"], words[-1]["end"], text
    return None


def live_word_segment(words):
    if not words:
        return None
    text = "".join(("" if index == 0 or word.get("join") else " ") + word["text"]
                   for index, word in enumerate(words)).strip()
    if text:
        return words[0]["start"], words[-1]["end"], text
    return None


class TinyASR:
    def __init__(self, path: Path, threads: int = 1, beam: int = 1, language: str = "fa", *,
                 unpacked: bool = False, dedicated=False) -> None:
        self.beam = beam
        self.language = language.encode("ascii") + b"\0"
        self.pool = None
        self.helpers = []
        config = wasmtime.Config()
        config.parallel_compilation = False
        if threads > 1:
            config.wasm_threads = True
            config.shared_memory = True
        engine = wasmtime.Engine(config)
        runtime = RUNTIME_DIR / ("tinyasr-mt.wasm" if threads > 1 else "tinyasr.wasm")
        module = wasmtime.Module.from_file(engine, runtime)
        self.store = wasmtime.Store(engine)
        self.store.set_limits(memory_size=MEMORY_BYTES)
        # The module has no WASI capabilities. Parallel builds also receive shared memory and a CPU callback.
        linker = wasmtime.Linker(engine)
        linker.define_func("env", "now", wasmtime.FuncType([], [wasmtime.ValType.f64()]), time.monotonic)
        if threads > 1:
            # Define the same shared memory for all Wasm stores, with a bounded maximum.
            shared = wasmtime.Module(engine, '(module (memory (export "memory") 1024 8192 shared))')
            memory_instance = wasmtime.Instance(self.store, shared, [])
            linker.define_instance(self.store, "env", memory_instance)
            self.memory = memory_instance.exports(self.store)["memory"]
            linker.define_func("env", "parallel_for", wasmtime.FuncType([wasmtime.ValType.i32()] * 3, []), self.parallel_for)
        self.exports = linker.instantiate(self.store, module).exports(self.store)
        if threads == 1:
            self.memory = self.exports["memory"]

        weights, vad = model_files(path, language, unpacked, dedicated)
        error_size = 256
        with self.buffer(weights) as model_ptr, self.buffer(vad) as vad_ptr, self.buffer(bytes(error_size)) as error_ptr:
            self.model = self.call("load", model_ptr, len(weights), vad_ptr, len(vad), error_ptr, error_size)
            if not self.model:
                raise RuntimeError(self.read_string(error_ptr, error_size) or "TinyASR could not load its weights")
        if threads > 1:
            for _ in range(threads - 1):
                stack = self.call("alloc", STACK_BYTES)
                tls = self.call("alloc", self.exports["__tls_size"].value(self.store))
                if not stack or not tls:
                    raise MemoryError("Could not allocate TinyASR thread memory")
                store = wasmtime.Store(engine)
                helper = linker.instantiate(store, module).exports(store)
                helper["__stack_pointer"].set_value(store, stack + STACK_BYTES)
                helper["__wasm_init_tls"](store, tls)
                self.helpers.append((store, helper["tinyasr_web_task"]))
            self.pool = ThreadPoolExecutor(max_workers=threads - 1, thread_name_prefix="tinyasr")
            self.call("set_parallel_for", self.model, self.call("web_parallel_for"), 0, threads)

    def call(self, operation, *args):
        return self.exports[f"tinyasr_{operation}"](self.store, *args)

    def parallel_for(self, count: int, task: int, context: int) -> None:
        lanes = min(count, len(self.helpers) + 1)

        def run(store, callback, start):
            for index in range(start, count, lanes):
                callback(store, task, context, index)

        futures = []
        try:
            for index, (store, callback) in enumerate(self.helpers[:max(0, lanes - 1)], 1):
                futures.append(self.pool.submit(run, store, callback, index))
            if lanes:
                run(self.store, self.exports["tinyasr_web_task"], 0)
        finally:
            # All helpers must leave the Wasm callback context before it can be freed.
            for future in futures:
                future.exception()
        for future in futures:
            future.result()

    def memory_size(self) -> int:
        if isinstance(self.memory, wasmtime.SharedMemory):
            return self.memory.data_len()
        return self.memory.data_len(self.store)

    def read_memory(self, start: int, end: int) -> bytes:
        if isinstance(self.memory, wasmtime.SharedMemory):
            base = ctypes.addressof(self.memory.data_ptr().contents)
            return ctypes.string_at(base + start, end - start)
        return self.memory.read(self.store, start, end)

    @contextmanager
    def buffer(self, data: bytes):
        pointer = self.call("alloc", len(data))
        if pointer <= 0 or pointer + len(data) > self.memory_size():
            raise MemoryError("Could not allocate TinyASR input memory")
        try:
            if isinstance(self.memory, wasmtime.SharedMemory):
                base = ctypes.addressof(self.memory.data_ptr().contents)
                ctypes.memmove(base + pointer, data, len(data))
            else:
                self.memory.write(self.store, data, pointer)
            yield pointer
        finally:
            self.call("dealloc", pointer, len(data))

    def read_string(self, pointer: int, maximum: int = 1024 * 1024) -> str:
        if pointer <= 0:
            raise ValueError("TinyASR returned an invalid string address")
        end = min(pointer + maximum, self.memory_size())
        data = bytearray()
        for start in range(pointer, end, 4096):
            block = self.read_memory(start, min(start + 4096, end))
            terminator = block.find(b"\0")
            if terminator >= 0:
                data.extend(block[:terminator])
                return data.decode("utf-8")
            data.extend(block)
        raise ValueError("TinyASR returned an invalid string")

    def segments(self, audio, *, include_words=False):
        if not len(audio):
            return
        pcm = audio.astype("<f4", copy=False).tobytes()
        # The file recognizer copies its input.
        with self.buffer(pcm) as pcm_ptr, self.buffer(self.language) as language_ptr:
            handle = self.call("file_new", self.model, pcm_ptr, len(audio), language_ptr, self.beam)
        if not handle:
            raise RuntimeError("TinyASR could not open the decoded audio")
        try:
            while pointer := self.call("file_next", handle):
                words = json.loads(self.read_string(pointer))
                if part := word_segment(words):
                    yield (*part, words) if include_words else part
        finally:
            self.call("file_free", handle)

    @contextmanager
    def live_session(self):
        with self.buffer(self.language) as language:
            handle = self.call("session_new", self.model, language, language, 0, self.beam, 1)
        if not handle:
            raise RuntimeError("TinyASR could not start a live session")
        try:
            yield handle
        finally:
            self.call("session_free", handle)

    def live_events(self, handle, audio=None):
        if audio is None:
            pointer = self.call("session_finish", handle)
        else:
            with self.buffer(audio.astype("<f4", copy=False).tobytes()) as pcm:
                pointer = self.call("session_push", handle, pcm, len(audio))
        return json.loads(self.read_string(pointer))

    def close(self) -> None:
        if self.pool:
            self.pool.shutdown()
        self.call("free", self.model)
