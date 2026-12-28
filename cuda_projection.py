"""TinyASR encoder matrix products through the Windows NVIDIA driver."""

from __future__ import annotations

import ctypes as C
from pathlib import Path

from gpu_projection import GpuError, GpuProjection

GPU_POINTER = C.c_uint64


class CudaProjection(GpuProjection):
    def __init__(self, ptx: Path) -> None:
        super().__init__()
        self.context = C.c_void_p()
        self.scratch = {}
        try:
            # Search only System32 for the driver installed by NVIDIA.
            # Keep the DLL handle separate from GpuProjection.driver, which
            # contains serializable diagnostics (CUDA API version and kernel).
            self.dll = C.WinDLL("nvcuda.dll", winmode=0x800)
            self.bind()
            self.init(0)
            count = C.c_int()
            self.count(C.byref(count))
            if not count.value:
                raise GpuError("No compatible CUDA device", reason="no_gpu")
            device = C.c_int()
            self.device(C.byref(device), 0)
            name, memory, version = C.create_string_buffer(96), C.c_size_t(), C.c_int()
            self.device_name(name, len(name), device)
            self.device_memory(C.byref(memory), device)
            self.driver_version(C.byref(version))
            self.adapter = {"name": name.value.decode("ascii", "replace"), "vendor": 0x10DE,
                            "vram_mib": memory.value // (1024 * 1024)}
            self.driver["cuda_api"] = version.value
            self.create_context(C.byref(self.context), 4, device)
            module = C.c_void_p()
            major, minor = C.c_int(), C.c_int()
            self.device_attribute(C.byref(major), 75, device)
            self.device_attribute(C.byref(minor), 76, device)
            binary = ptx.with_name("projection-sm75.cubin")
            if (major.value, minor.value) == (7, 5) and binary.is_file():
                try:
                    self.load_module(C.byref(module), binary.read_bytes())
                    self.driver["kernel"] = "sm75"
                except GpuError:
                    pass  # The PTX can still load on a compatible driver.
            if not module:
                self.load_module(C.byref(module), ptx.read_bytes())
                self.driver["kernel"] = "ptx"
            self.kernel = C.c_void_p()
            self.function(C.byref(self.kernel), module, b"project")
            self.check_projection()
        except GpuError:
            self.close()
            raise
        except (OSError, AttributeError) as error:
            self.close()
            raise GpuError(str(error), reason="gpu_driver") from error

    def bind(self) -> None:
        addr, integer, size, ptr = C.c_void_p, C.c_int, C.c_size_t, GPU_POINTER

        def bind(name, *args):
            function = getattr(self.dll, name)
            function.argtypes = args
            function.restype = C.c_int

            def invoke(*values):
                result = function(*values)
                if result:
                    if result == 2:
                        reason = "gpu_memory"
                    elif result in {35, 100, 101, 209, 218, 222} or name == "cuModuleLoadData":
                        reason = "gpu_kernel" if name == "cuModuleLoadData" else "gpu_driver"
                    else:
                        reason = "gpu_error"
                    raise GpuError(f"{name} returned CUDA error {result}", reason=reason, status=result)
            return invoke

        self.init = bind("cuInit", C.c_uint)
        self.count = bind("cuDeviceGetCount", C.POINTER(integer))
        self.device = bind("cuDeviceGet", C.POINTER(integer), integer)
        self.device_name = bind("cuDeviceGetName", addr, integer, integer)
        self.device_attribute = bind("cuDeviceGetAttribute", C.POINTER(integer), integer, integer)
        self.device_memory = bind("cuDeviceTotalMem_v2", C.POINTER(size), integer)
        self.driver_version = bind("cuDriverGetVersion", C.POINTER(integer))
        self.create_context = bind("cuCtxCreate_v2", C.POINTER(addr), C.c_uint, integer)
        self.destroy_context = bind("cuCtxDestroy_v2", addr)
        self.load_module = bind("cuModuleLoadData", C.POINTER(addr), C.c_char_p)
        self.function = bind("cuModuleGetFunction", C.POINTER(addr), addr, C.c_char_p)
        self.allocate = bind("cuMemAlloc_v2", C.POINTER(ptr), size)
        self.free = bind("cuMemFree_v2", ptr)
        self.upload = bind("cuMemcpyHtoD_v2", ptr, addr, size)
        self.download = bind("cuMemcpyDtoH_v2", addr, ptr, size)
        self.launch = bind("cuLaunchKernel", addr, *([C.c_uint] * 7), addr, C.POINTER(addr), addr)

    def allocate_bytes(self, size: int):
        pointer = GPU_POINTER()
        self.allocate(C.byref(pointer), size)
        return pointer

    def buffer(self, name: str, size: int):
        pointer, capacity = self.scratch.get(name, (None, 0))
        if size > capacity:
            if pointer is not None:
                self.free(pointer)
            pointer = self.allocate_bytes(size)
            self.scratch[name] = (pointer, size)
        return pointer

    def run(self, source, weights, output, rows, columns, width) -> None:
        source_bytes = rows * width * 4
        output_bytes = rows * columns * 4
        input_gpu = self.buffer("input", source_bytes)
        output_gpu = self.buffer("output", output_bytes)
        self.upload(input_gpu, source, source_bytes)
        arguments = (input_gpu, weights, output_gpu, C.c_uint(rows), C.c_uint(columns), C.c_uint(width))
        parameters = (C.c_void_p * len(arguments))(*(C.addressof(argument) for argument in arguments))
        self.launch(self.kernel, (columns + 15) // 16, (rows + 15) // 16, 1, 16, 16, 1, 0, None, parameters, None)
        self.download(output, output_gpu, output_bytes)

    def upload_weights(self, data, size):
        weights = self.allocate_bytes(size)
        try:
            self.upload(weights, data, size)
        except GpuError:
            self.free(weights)
            raise
        return weights

    def release_weight(self, weights):
        self.free(weights)

    def close(self) -> None:
        if self.context.value:
            try:
                self.destroy_context(self.context)
            except GpuError:
                pass  # The worker process exits after cleanup.
            self.context = C.c_void_p()
