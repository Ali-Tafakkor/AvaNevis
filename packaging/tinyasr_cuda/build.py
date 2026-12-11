"""Build AvaNevis's TinyASR library and driver-loadable PTX on Windows x64."""

import argparse
import ctypes
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1]))
from d3d_projection import ADDR, HR, OUT, SIZE, UINT, method, release


def patch(path, before, after):
    source = path.read_text(encoding="utf-8")
    if source.count(before) != 1:
        raise ValueError(f"TinyASR source does not match the expected revision: {path.name}")
    path.write_text(source.replace(before, after), encoding="utf-8")


def compile_engine(source, work, rustc, output, linker=None):
    src = work / "src"
    shutil.copytree(source / "src", src)
    shutil.copy2(HERE / "encoder_projection.rs", src)
    patch(src / "lib.rs", "mod kernels;", "mod kernels;\nmod encoder_projection;")
    patch(src / "model.rs", "Some(self.encode_full(&feats, t, lang))",
          "Some(crate::encoder_projection::encoder(|| self.encode_full(&feats, t, lang)))")
    patch(src / "kernels.rs", "Weight::Int(q) => q.gemm(x, m, self.b.as_deref()),", """Weight::Int(q) => {
                let weights = || (0..q.n).flat_map(|j| (0..q.k).map(move |i| {
                    let (code, scale) = q.at(j, i);
                    f32::from(code) * scale
                })).collect();
                crate::encoder_projection::project(
                    self as *const Self as usize, x, m, q.n, q.k, weights, self.b.as_deref(),
                ).unwrap_or_else(|| q.gemm(x, m, self.b.as_deref()))
            },""")
    subprocess.run([
        str(rustc), "--crate-type=cdylib", "--crate-name=tinyasr", "--edition=2024",
        "--cfg", 'feature="std"', "--cfg", 'feature="c-api"', "-C", "opt-level=3",
        "-C", "lto=thin", "-C", "panic=abort", "-C", "strip=symbols",
        *(["-C", f"linker={linker}"] if linker else []),
        str(src / "lib.rs"), "-o", str(output),
    ], check=True)


def compile_cuda(nvrtc, output, architecture, representation):
    # NVRTC itself locates its matching builtins DLL through the Windows loader.
    os.environ["PATH"] = str(nvrtc.parent) + os.pathsep + os.environ.get("PATH", "")
    with os.add_dll_directory(str(nvrtc.parent)):
        library = ctypes.CDLL(str(nvrtc))
        program = ctypes.c_void_p()
        source = (HERE / "projection.cu").read_bytes()
        code = library.nvrtcCreateProgram(ctypes.byref(program), source, b"projection.cu", 0, None, None)
        if code:
            raise RuntimeError(f"nvrtcCreateProgram failed ({code})")
        try:
            options = (ctypes.c_char_p * 2)(f"--gpu-architecture={architecture}".encode(), b"--std=c++14")
            code = library.nvrtcCompileProgram(program, len(options), options)
            size = ctypes.c_size_t()
            if code:
                library.nvrtcGetProgramLogSize(program, ctypes.byref(size))
                log = ctypes.create_string_buffer(size.value)
                library.nvrtcGetProgramLog(program, log)
                raise RuntimeError(log.value.decode("utf-8", "replace"))
            if getattr(library, f"nvrtcGet{representation}Size")(program, ctypes.byref(size)):
                raise RuntimeError(f"nvrtcGet{representation}Size failed")
            data = ctypes.create_string_buffer(size.value)
            if getattr(library, f"nvrtcGet{representation}")(program, data):
                raise RuntimeError(f"nvrtcGet{representation} failed")
            output.write_bytes(data.value if representation == "PTX" else data.raw)
        finally:
            library.nvrtcDestroyProgram(ctypes.byref(program))


def compile_hlsl(output):
    compile_shader = ctypes.WinDLL("d3dcompiler_47.dll", winmode=0x800).D3DCompile
    compile_shader.argtypes = [ctypes.c_char_p, SIZE, ctypes.c_char_p, ADDR, ADDR, ctypes.c_char_p,
                               ctypes.c_char_p, UINT, UINT, OUT, OUT]
    compile_shader.restype = HR
    source = (HERE / "projection.hlsl").read_bytes()
    shader, errors = ADDR(), ADDR()
    status = compile_shader(source, len(source), b"projection.hlsl", None, None, b"project", b"cs_5_0",
                            (1 << 11) | (1 << 15), 0, ctypes.byref(shader), ctypes.byref(errors))
    try:
        if status < 0:
            message = ctypes.string_at(method(errors, 3, ADDR)()).decode("utf-8", "replace") if errors else ""
            raise RuntimeError(f"DirectCompute shader compilation failed: {message}")
        output.write_bytes(ctypes.string_at(method(shader, 3, ADDR)(), method(shader, 4, SIZE)()))
    finally:
        release(errors)
        release(shader)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Pinned upstream TinyASR checkout.")
    parser.add_argument("--rustc", type=Path, required=True)
    parser.add_argument("--linker", type=Path, help="Override the Rust toolchain's Windows linker.")
    parser.add_argument("--nvrtc", type=Path, required=True, help="nvrtc64_120_0.dll from CUDA 12.6.")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output, prefix="tinyasr-build-") as temporary:
        work = Path(temporary)
        outputs = (work / "tinyasr.dll", work / "projection.ptx", work / "projection.cso",
                   work / "projection-sm75.cubin")
        compile_hlsl(outputs[2])
        compile_cuda(args.nvrtc.resolve(), outputs[1], "compute_61", "PTX")
        compile_cuda(args.nvrtc.resolve(), outputs[3], "sm_75", "CUBIN")
        compile_engine(args.source, work, args.rustc.resolve(), outputs[0],
                       args.linker.resolve() if args.linker else None)
        for path in outputs:
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            print(f"{digest}  {path.name}")
            path.replace(args.output / path.name)


if __name__ == "__main__":
    main()
