"""Use the Windows DirectCompute API with a hardware adapter from any vendor."""

import ctypes as C
from functools import partial
import uuid

from gpu_projection import GpuError, GpuProjection


ADDR, UINT, HR, SIZE = C.c_void_p, C.c_uint, C.c_long, C.c_size_t
OUT = C.POINTER(ADDR)


def method(pointer, slot, result, *arguments):
    table = C.cast(pointer, C.POINTER(C.POINTER(ADDR))).contents
    return partial(C.WINFUNCTYPE(result, ADDR, *arguments)(table[slot]), pointer)


def check(result, operation, reason="gpu_error"):
    if result < 0:
        status = result & 0xFFFFFFFF
        if status == 0x8007000E:
            reason = "gpu_memory"
        elif status in {0x887A0005, 0x887A0006, 0x887A0007}:
            reason = "gpu_device_lost"
        raise GpuError(f"{operation} failed (0x{status:08X})", status=status, reason=reason)


def release(pointer):
    if pointer:
        method(pointer, 2, UINT)()


class AdapterDescription(C.Structure):
    _fields_ = [
        ("name", C.c_wchar * 128), ("vendor", UINT), ("device", UINT), ("subsystem", UINT),
        ("revision", UINT), ("vram", SIZE), ("system_ram", SIZE), ("shared_ram", SIZE),
        ("luid_low", UINT), ("luid_high", HR), ("flags", UINT),
    ]


def hardware_adapters():
    factory = ADDR()
    create = C.WinDLL("dxgi.dll", winmode=0x800).CreateDXGIFactory1
    create.argtypes = [ADDR, OUT]
    create.restype = HR
    iid = C.create_string_buffer(uuid.UUID("770aae78-f26f-4dba-a829-253c83d1b387").bytes_le)
    check(create(iid, C.byref(factory)), "CreateDXGIFactory1")
    adapters = []
    try:
        enum_adapters = method(factory, 12, HR, UINT, OUT)  # IDXGIFactory1::EnumAdapters1
        index = 0
        while True:
            adapter = ADDR()
            status = enum_adapters(index, C.byref(adapter))
            if status & 0xFFFFFFFF == 0x887A0002:  # DXGI_ERROR_NOT_FOUND
                break
            check(status, "EnumAdapters1")
            index += 1
            desc = AdapterDescription()
            describe = method(adapter, 10, HR, C.POINTER(AdapterDescription))  # IDXGIAdapter1::GetDesc1
            if describe(C.byref(desc)) >= 0 and not desc.flags & 2:  # DXGI_ADAPTER_FLAG_SOFTWARE
                adapters.append((adapter, desc))
            else:
                release(adapter)
        return sorted(adapters, key=lambda item: item[1].vram, reverse=True)
    except Exception:
        for adapter, _ in adapters:
            release(adapter)
        raise
    finally:
        release(factory)


class BufferDescription(C.Structure):
    _fields_ = [(name, UINT) for name in ("bytes", "usage", "bind", "access", "misc", "stride")]


class Subresource(C.Structure):
    _fields_ = [("data", ADDR), ("row_pitch", UINT), ("depth_pitch", UINT)]


class Box(C.Structure):
    _fields_ = [(name, UINT) for name in ("left", "top", "front", "right", "bottom", "back")]


class DirectCompute(GpuProjection):
    def __init__(self, shader_path, *, warp=False):
        super().__init__()
        self.device, self.context = ADDR(), ADDR()
        self.shader, self.constants = ADDR(), ADDR()
        self.input = ()
        self.output = ()
        self.input_bytes = self.output_bytes = 0
        try:
            self.open_device(warp)
            self.bind()
            shader = shader_path.read_bytes()
            check(self.create_shader(shader, len(shader), None, C.byref(self.shader)), "CreateComputeShader", "gpu_kernel")
            self.driver["kernel"] = "cs_5_0"
            self.constants = self.buffer(16, bind=4)  # D3D11_BIND_CONSTANT_BUFFER
            self.set_shader(self.shader, None, 0)
            self.set_constants(0, 1, (ADDR * 1)(self.constants.value))
            self.check_projection()
        except GpuError:
            self.close()
            raise
        except OSError as error:
            self.close()
            raise GpuError(str(error), reason="gpu_driver") from error

    def open_device(self, warp):
        create = C.WinDLL("d3d11.dll", winmode=0x800).D3D11CreateDevice
        create.argtypes = [ADDR, UINT, ADDR, UINT, C.POINTER(UINT), UINT, UINT, OUT, ADDR, OUT]
        create.restype = HR
        # WARP is used only by tests. The product requests native hardware.
        adapters = [(None, None)] if warp else hardware_adapters()
        status = None
        try:
            for adapter, description in adapters:
                level = UINT(0xB000)  # D3D_FEATURE_LEVEL_11_0 with shader model 5.0
                status = create(adapter, 5 if warp else 0, None, 0, C.byref(level), 1, 7,
                                C.byref(self.device), None, C.byref(self.context))
                if status >= 0:
                    if description:
                        self.adapter = {"name": description.name, "vendor": description.vendor,
                                        "vram_mib": description.vram // (1024 * 1024),
                                        "shared_mib": description.shared_ram // (1024 * 1024)}
                    return
            if status is not None:
                check(status, "D3D11CreateDevice", "gpu_driver")
            raise GpuError("No compatible Direct3D compute adapter", reason="no_gpu")
        finally:
            for adapter, _ in adapters:
                release(adapter)

    def bind(self):
        device, context = self.device, self.context
        self.create_buffer = method(device, 3, HR, C.POINTER(BufferDescription), C.POINTER(Subresource), OUT)
        self.create_srv = method(device, 7, HR, ADDR, ADDR, OUT)
        self.create_uav = method(device, 8, HR, ADDR, ADDR, OUT)
        self.create_shader = method(device, 18, HR, C.c_char_p, SIZE, ADDR, OUT)
        self.map_read = method(context, 14, HR, ADDR, UINT, UINT, UINT, C.POINTER(Subresource))
        self.unmap = method(context, 15, None, ADDR, UINT)
        self.dispatch = method(context, 41, None, UINT, UINT, UINT)
        self.copy_region = method(context, 46, None, ADDR, UINT, UINT, UINT, UINT, ADDR, UINT, C.POINTER(Box))
        self.update = method(context, 48, None, ADDR, UINT, C.POINTER(Box), ADDR, UINT, UINT)
        self.set_inputs = method(context, 67, None, UINT, UINT, OUT)
        self.set_outputs = method(context, 68, None, UINT, UINT, OUT, ADDR)
        self.set_shader = method(context, 69, None, ADDR, ADDR, UINT)
        self.set_constants = method(context, 71, None, UINT, UINT, OUT)
        self.clear = method(context, 110, None)

    def buffer(self, size, *, bind=0, structured=False, usage=0, access=0, data=None):
        desc = BufferDescription(size, usage, bind, access, 0x40 if structured else 0, 4 if structured else 0)
        initial = C.byref(Subresource(data, 0, 0)) if data else None
        buffer = ADDR()
        check(self.create_buffer(C.byref(desc), initial, C.byref(buffer)), "CreateBuffer")
        return buffer

    def structured(self, size, *, data=None, output=False):
        buffer = self.buffer(size, bind=0x80 if output else 8, structured=True, usage=1 if data else 0, data=data)
        view = ADDR()
        # DXGI_FORMAT_UNKNOWN, BUFFER, first element 0, all elements, flags/reserved 0.
        dimensions = (UINT * 6)(0, 1, 0, size // 4, 0, 0)
        try:
            create_view = self.create_uav if output else self.create_srv
            check(create_view(buffer, dimensions, C.byref(view)), "Create compute buffer view")
            return buffer, view
        except GpuError:
            release(buffer)
            raise

    def upload_weights(self, data, size):
        return self.structured(size, data=data)

    def release_weight(self, weight):
        for pointer in reversed(weight):
            release(pointer)

    def run(self, source, weights, output, rows, columns, width):
        source_bytes, output_bytes = rows * width * 4, rows * columns * 4
        if source_bytes > self.input_bytes:
            self.release_weight(self.input)
            self.input = ()
            self.input = self.structured(source_bytes)
            self.input_bytes = source_bytes
        if output_bytes > self.output_bytes:
            self.release_weight(self.output)
            self.output = ()
            self.output = self.structured(output_bytes, output=True)
            staging = self.buffer(output_bytes, usage=3, access=0x20000)  # STAGING, CPU_ACCESS_READ
            self.output = (*self.output, staging)
            self.output_bytes = output_bytes
        input_buffer, input_view = self.input
        output_buffer, output_view, staging = self.output
        constants = (UINT * 4)(rows, columns, width, 0)
        self.update(self.constants, 0, None, constants, 0, 0)
        source_box = Box(0, 0, 0, source_bytes, 1, 1)
        self.update(input_buffer, 0, C.byref(source_box), source, 0, 0)
        self.set_inputs(0, 2, (ADDR * 2)(input_view.value, weights[1].value))
        self.set_outputs(0, 1, (ADDR * 1)(output_view.value), None)
        self.dispatch((columns + 15) // 16, (rows + 15) // 16, 1)
        self.set_outputs(0, 1, (ADDR * 1)(), None)
        output_box = Box(0, 0, 0, output_bytes, 1, 1)
        self.copy_region(staging, 0, 0, 0, 0, output_buffer, 0, C.byref(output_box))
        mapped = Subresource()
        check(self.map_read(staging, 0, 1, 0, C.byref(mapped)), "Read compute output")
        try:
            C.memmove(output, mapped.data, output_bytes)
        finally:
            self.unmap(staging, 0)

    def close(self):
        if self.context and hasattr(self, "clear"):
            self.clear()
        self.clear_weights()
        self.release_weight(self.input)
        self.release_weight(self.output)
        for pointer in (self.constants, self.shader, self.context, self.device):
            release(pointer)
        self.input = self.output = ()
        self.constants, self.shader, self.context, self.device = ADDR(), ADDR(), ADDR(), ADDR()
