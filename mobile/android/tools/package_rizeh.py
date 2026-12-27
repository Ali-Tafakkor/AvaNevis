"""Build the portable Shenava Rizeh 1.6 ZIP from verified upstream model files.

Run with the directory containing shenava-rizeh-v1.6.tzf and silero_vad.onnx.
The archive contains no user data, model cache metadata or incidental files.
"""

from argparse import ArgumentParser
from hashlib import sha256
from pathlib import Path
from tempfile import NamedTemporaryFile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

REVISION = "ba40e475ebb59484ef5ffbfdd7cb030848525e34"
UPSTREAM = f"https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.6/tree/{REVISION}"
NOTICE_DIR = Path(__file__).resolve().parents[1] / "app/src/main/assets/notices"
ASSET_NAME = "Shenava-Rizeh-v1.6-TinyASR.zip"
FILES = (
    ("shenava-rizeh-v1.6.tzf", "en-fa.tzf", 34619127,
     "df181fd7664592c013d0b8346f41331be16c50ddc7ddea8c38bbc3abe9965fc1"),
    ("silero_vad.onnx", "silero_vad.onnx", 2204103,
     "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"),
)
NOTICE = f"""Shenava Rizeh v1.6 for TinyASR

Both model files are unchanged upstream bytes. The speech recognition file
shenava-rizeh-v1.6.tzf is named en-fa.tzf for compatibility with TinyASR.
The optional KenLM language models are not included.

Shenava Rizeh v1.6 by Reza Sayar (Reza2kn), GPL-3.0-or-later.
Model, training sources, attribution and model card
{UPSTREAM}
{UPSTREAM}/training

Base model and engine by dkaraush and contributors, GPL-3.0-or-later.
https://github.com/dkaraush/tinyasr
Base training data includes YODAS v3, CC BY 3.0.
https://huggingface.co/datasets/espnet/yodas3
https://creativecommons.org/licenses/by/3.0/
The fine-tuning corpus includes Ganjoor recitations.
See upstream for additional credits and training details.

Silero VAD v5 by Silero Team, MIT.
https://github.com/snakers4/silero-vad/tree/v5.0

AvaNevis integration and packaging source
https://github.com/Ali-Tafakkor/AvaNevis
"""


def build(source: Path, destination: Path) -> Path:
    entries = {}
    manifest = []
    for original, name, size, digest in FILES:
        path = source / original
        if path.stat().st_size != size:
            raise ValueError(f"{original}: size mismatch")
        data = path.read_bytes()
        if sha256(data).hexdigest() != digest:
            raise ValueError(f"{original}: SHA-256 mismatch")
        entries[name] = data
        manifest.append(f"{digest}  {name}\n")

    entries["SHA256SUMS.txt"] = "".join(manifest).encode("ascii")
    entries["NOTICE.txt"] = NOTICE.encode("utf-8")
    entries["GPL-3.0.txt"] = (NOTICE_DIR / "GPL-3.0.txt").read_text(encoding="utf-8").encode()
    entries["MIT-Silero.txt"] = (NOTICE_DIR / "MIT-Silero.txt").read_text(encoding="utf-8").encode()

    destination.mkdir(parents=True, exist_ok=True)
    package = destination / ASSET_NAME
    with NamedTemporaryFile(dir=destination, suffix=".zip.tmp", delete=False) as handle:
        temp = Path(handle.name)
    try:
        with ZipFile(temp, "w") as archive:
            for name, payload in entries.items():
                entry = ZipInfo(name, date_time=(2026, 12, 4, 0, 0, 0))
                entry.create_system = 3
                entry.external_attr = 0o100644 << 16
                archive.writestr(entry, payload, compress_type=ZIP_DEFLATED, compresslevel=9)
        with ZipFile(temp) as archive:
            if archive.testzip() is not None or any(archive.read(k) != v for k, v in entries.items()):
                raise ValueError("ZIP verification failed")
        if package.exists():
            if package.read_bytes() != temp.read_bytes():
                raise FileExistsError(f"Refusing to overwrite a different package at {package}")
        else:
            temp.rename(package)
    finally:
        temp.unlink(missing_ok=True)
    return package


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help=UPSTREAM)
    parser.add_argument("--out", type=Path, default=Path("dist"))
    args = parser.parse_args()
    output = build(args.source, args.out)
    print(f"{sha256(output.read_bytes()).hexdigest()}  {output} ({output.stat().st_size} bytes)")
