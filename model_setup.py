from __future__ import annotations

import gzip
import hashlib
from functools import lru_cache
import logging
import os
import re
import shutil
import threading
import time
import uuid
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

import httpx

from desktop_download import InvalidDownload, github_limit_message, response_stream, retry, transfer

from runtime_support import (
    GIVIA_MODEL_KEY, GIVIA_V5_PACKAGE, LOMBALO_MODEL_KEY, NEMOTRON_MODEL_KEY,
    SHENAVA_MODEL_KEY, SHENAVA_RIZEH_PACKAGE, TARANEH_MODEL_KEY, TINYASR_ARABIC_PACKAGE, TINYASR_MODEL_KEY, TINYASR_PERSIAN_PACKAGE,
    fault_code, read_json, write_json,
)

logger = logging.getLogger(__name__)
logging.getLogger("httpx").setLevel(logging.WARNING)
BLOCK = 1024 * 1024
HEADROOM = 256 * BLOCK
DISPLAY_GB = 10**9
GITHUB_DOWNLOAD_REPO = "Ali-Tafakkor/AvaNevis-Downloads"
GITHUB_MODEL_ASSETS = f"https://github.com/{GITHUB_DOWNLOAD_REPO}/releases/download/models/"
DOWNLOAD_SOURCES = {"online", "github"}
TINYASR_UPSTREAM = "https://github.com/dkaraush/tinyasr"
# Preserve the pinned Gooya ZIP format for existing offline packages.
TINYASR_REVISION = "fd5849b95a9bc7512f0c834158451aae219191fe"
TINYASR_RUNTIME_REVISION = "9511b37225efa610c9b7c7740d735c81f3fd03aa"
LOMBALO_REPO = "https://huggingface.co/lombalo/persian-lombalo"
LOMBALO_REVISION = "b9fd3776ae7146c530740fb886ce9704d8dd1b34"
NEMOTRON_REPO = "https://huggingface.co/mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8"
NEMOTRON_REVISION = "773e3d8f6ce043100a5dff6083271aa7811299bd"
DIARIZATION_PACKAGE = "nemotron-diarization"
DIARIZATION_RECEIPT = ".avanevis-verified-v1"
CATALOG = {
    DIARIZATION_PACKAGE: {
        "archive": "AvaNevis-Diarization-Windows.zip",
        "pinned_github": (895826848, 137799683, "478d8469ff31996f6c23cbd08f1b3dc2c233477e2e2c387bbc24017bd2d30adf"),
        "url": None,
        "source": "https://huggingface.co/onnx-community/Nemotron-3-Diarization-ONNX/tree/353b6f8ad2cac3580e982d7fbdf0a010786b0406/onnx",
        "original_name": "Nemotron-3 Diarization (INT8)",
        "companion_model": (
            "ERes2Net VoxCeleb",
            "https://huggingface.co/csukuangfj/speaker-embedding-models/blob/main/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx",
        ),
        "license": "OpenMDW 1.1 / Apache 2.0",
        "files": {
            "nemo/onnx/model_quantized.onnx": (364375, "fff7d18c7439c9fdc1c6c4dfec924cb42d3344264ca879780dfaf7ee886e6c1e"),
            "nemo/onnx/model_quantized.onnx_data": (120479872, "002d7483e1c865c35c82220fdb378f185ff213c6d35922b38ae421c8ec72c338"),
            "embedding.onnx": (26485264, "c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee"),
        },
    },
    "nava-ct2": {
        "archive": "Nava-CT2-Windows.zip",
        "pinned_github": (806976734, 1621668069, "1c16f82859ecdf40a10b941adf1d1aa2d1629f6d5c050eb5be2b6ee11889d630"),
        "url": "https://huggingface.co/Nimruz/Nava-ct2/resolve/f13b8604be2e0776b5015a4b8ccb3b6ea1dfa99c/",
        "source": "https://huggingface.co/Nimruz/Nava-ct2",
        "original_name": "Nava-ct2 (Nimruz)",
        "license": "MIT",
        "files": {
            "config.json": (2263, "b0253ea6c0d3bea6b1e19e91a02acfd3b53f4467362efcb5a3e6b16c9b3a9b7e"),
            "model.bin": (1617884929, "ced47a50241dbec7eef02464aa9a3acb525d197d95f2961bc22974f9f2ba93f9"),
            "preprocessor_config.json": (340, "7ccc62c6f2765af1f3b46c00c9b5894426835a05021c8b9c01eecb6dfb542711"),
            "tokenizer.json": (2710337, "297b13372ac43916285644fb9687add3cc62ee2a1adb60da3dc25cc94c1871fd"),
            "vocabulary.json": (1068114, "c69260f2ab26d659b7c398f9a2b2b48ed0df16c3b47d7326782fd9cba71690c1"),
        },
    },
    GIVIA_MODEL_KEY: {
        "archive": "Givia-Persian-Turbo-CT2-Windows.zip",
        "pinned_github": (806946332, 825371812, "8133518ed3e6331da25d80a4d179e6b9836100c7fb5e742b58b8517848371337"),
        "url": "https://huggingface.co/givia/whisper-large-v3-turbo-persian/resolve/main/",
        "probe_ct2": True,
        "source": "https://huggingface.co/givia/whisper-large-v3-turbo-persian",
        "original_name": "whisper-large-v3-turbo-persian v3",
        "license": "CC BY 4.0",
        "files": {
            "config.json": (2487, "27ec8ecb8ba05f3ac81522a7a035bd5ab19a5b567640bf68ccec90ded4fc1726"),
            "model.bin": (820316291, "b88e9a1e8a2b1a763d3f024279e16b2c111f078e4ec48e15a67c99dd516caee8"),
            "preprocessor_config.json": (340, "7ccc62c6f2765af1f3b46c00c9b5894426835a05021c8b9c01eecb6dfb542711"),
            "tokenizer.json": (3931381, "826d9a9e02130598d138f73598bc96821d9e05b0ef7e99f03fe9a4bcedaf6c77"),
            "vocabulary.json": (1119981, "697ee5a65726e46b4d294d1a243d98e1878f5d81caba17891b1c5ebab7a912a9"),
        },
    },
    GIVIA_V5_PACKAGE: {
        "archive": "Givia-Persian-Turbo-v5-CT2-Windows.zip",
        "github_split": (825396823, 32 * BLOCK, "dca3cde5adaba71be2865f6c06bf50869d04ace40e2b62768760b7a9a74c9359"),
        # Published parts .001 through .025 in order. Validate each part and
        # the joined ZIP without depending on anonymous GitHub API quota.
        "pinned_parts": (
            "7e15041dfda5311bad3c50e5151fabf83dd5142bb6e37cc21569f874d6d208aa",
            "98d021a9209f09f8ddb29c4c32ac99ec227846b080105535bea092003de22c32",
            "c012cf42576c76dd306aa9ccb4a65452850c25bfdf92ab524c4fd686c50c4379",
            "3b55744fb220d9ef55e827fad71979056cb1ac8bd4f5af84f1b0920f865d9fff",
            "aad8072a3e43e0eebd7da721271a89c3fea24937ada073838e68e8b3ff1bcc21",
            "bf1db60ff917c59da254c075aa2bd8620edbe4db751ccdd8acee5cbd5906443c",
            "c9b523ff59ba084b2c5e67a990aae5ffea9896759b5a8f5d52c109c4f69feea0",
            "d0f008eca13d05046c6c20bc54dc587d2d248305f3eaaf3096bce8edb3fa8cce",
            "496bf0aee271975492cc95e6d2971eea4ee894f9becda7471eec66d1f017f785",
            "e7ed45c2e19573dddc26ef3395c8126ce9510ca6babde8ff17ae789e80ec55fc",
            "8802308720a77a438ab840cbeec2f064853160bf656018e886fbbebe9556d465",
            "d61d4ce973ec5c1cc56603b695f22bebd9def9471668658d37da941f5457de75",
            "45659c59d9fc4a8b4b1640c53d9435108eca069cbfe611c787b7a37073b23b8a",
            "0aa061e776a672cf28fadc4afe665f96f9a71b06f67fce751e6d67aa8f7c5374",
            "b9229512c8ee8c5315f8e4c767c4c8023b8ee0e1e3977ceefbb70c3ebc70c654",
            "9e9847128ec3d1bd9db9be5b1444786e243b480e20202eca611b4750a693c4fe",
            "17478fa51478f0d5585d457f3fc9ac89cd5eb5fa7361da06201f9e7a26d4b324",
            "4ea406def9d405ac58dbe324efdfd6dedb541e420b5dd0df1376289625cfb0e1",
            "e1f9433371e8828ad9ee1813849190308910ae342b40b1bed6749a63db5b7211",
            "0e77e436da5375131722a5a9c253d2ea623b8b6989a41561123f62b3e195d205",
            "27cb44c2815a7eab414f2aada9b08fd0816a994694c4638fbbb8f814e3e73c7a",
            "c73545cfbcad45707529c2ec4b6f57a92256fd42a3a6c2989890793942f57365",
            "a855df582bb3e32efcfd38928ef865ee978a0b2086256b1384a94928530b0e62",
            "0952b1bee82ed165bf5bac62d50b7dc859262b4bc6bde950d77b79bc82a7d9d6",
            "854c046bde65d882393117dd210cdb150ccb3cfd574473795fa94a9c9e282972",
        ),
        "url": None,
        "source": "https://huggingface.co/givia/whisper-large-v3-turbo-persian/tree/3cec3f6a877694a08c3b0b53f3a04bba940c2e0a",
        "original_name": "whisper-large-v3-turbo-persian v5",
        "license": "CC BY 4.0",
        "files": {
            "config.json": (2487, "27ec8ecb8ba05f3ac81522a7a035bd5ab19a5b567640bf68ccec90ded4fc1726"),
            "model.bin": (820316291, "b3355f19307af031034397cc0e235549db1c1c2938c9f2917229c10285e8b77f"),
            "preprocessor_config.json": (340, "7ccc62c6f2765af1f3b46c00c9b5894426835a05021c8b9c01eecb6dfb542711"),
            "tokenizer.json": (3931381, "826d9a9e02130598d138f73598bc96821d9e05b0ef7e99f03fe9a4bcedaf6c77"),
            "vocabulary.json": (1119981, "697ee5a65726e46b4d294d1a243d98e1878f5d81caba17891b1c5ebab7a912a9"),
            "LICENSE.txt": (391, "6631e8e7900b8c117c966f377fd7d3ea28b8fe060b586e241012adf6628c42e2"),
            "Whisper-LICENSE.txt": (1063, "b5d65a59060e68c4ff940e1eddfa6f94b2d68fdf58ed7f4dd57721c997e35e9d"),
            "UPSTREAM-MODEL-CARD.md": (23699, "e63b57bd744e315fbc1e5b1b1668b5b8befa19c5de523436534006471e9ed6ed"),
        },
    },
    TARANEH_MODEL_KEY: {
        "archive": "Taraneh-WMedium-CT2-Windows.zip",
        "url": None,
        "source": "https://huggingface.co/areffarhadi/Taraneh-WMedium/tree/09b6de55ecb64bb450360dbd30a7d3d88d08165b",
        "original_name": "Taraneh-WMedium",
        "license": "MIT",
        "github": False,
        "files": {
            "config.json": (2480, "8c2bab8a9c4491a048e03899fb01efcca85bef1a971eaacc3921b3a0348b10c3"),
            "model.bin": (774731149, "5474643520b2c6a2afa9687bb75a0ebdf495f2eecc36f6cb2c021ea151ec2913"),
            "preprocessor_config.json": (339, "a6a76d28c93edb273669eb9e0b0636a2bddbb1272c3261e47b7ca6dfdbac1b8d"),
            "tokenizer.json": (3930494, "7b469ff15eb7816315aa45eec391f5943d639b9d73d110f5c003df5192fd54e3"),
            "vocabulary.json": (1119969, "aa4e6188766a36f6a7f3e44db3f74823c6fee0bf33a9559247e18fedb3bc8d55"),
            "Whisper-LICENSE.txt": (1063, "b5d65a59060e68c4ff940e1eddfa6f94b2d68fdf58ed7f4dd57721c997e35e9d"),
            "UPSTREAM-MODEL-CARD.md": (2310, "3992880507a6756e31dacaab88a5c092425c4def5ec366264eb616fe42887572"),
        },
    },
    LOMBALO_MODEL_KEY: {
        "archive": "Lombalo-Persian-Windows.zip",
        "url": f"{LOMBALO_REPO}/resolve/{LOMBALO_REVISION}/",
        "source": f"{LOMBALO_REPO}/tree/{LOMBALO_REVISION}",
        "original_name": "persian-lombalo",
        "license": "GPL-3.0-or-later",
        "github": False,
        "files": {
            "en-fa.tzf": (34619127, "ab1d1a7c78eab2c372800789cb4a2e45f0b74564e860d392cd15bc345f839731"),
            "silero_vad.onnx": (2204103, "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"),
            "LICENSE": (35149, "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986"),
        },
    },
    NEMOTRON_MODEL_KEY: {
        "archive": "Nemotron-Farsi-INT8-Windows.zip",
        "url": f"{NEMOTRON_REPO}/resolve/{NEMOTRON_REVISION}/",
        "source": f"{NEMOTRON_REPO}/tree/{NEMOTRON_REVISION}",
        "original_name": "Nemotron ASR Streaming Farsi INT8",
        "license": "OpenMDW 1.1",
        "github": False,
        "files": {
            "encoder.int8.onnx": (657573705, "13c1d630f1c82a3534c76ff36a38b4823bdc2413254d5cf7489927b000d57aa2"),
            "decoder.int8.onnx": (7257753, "548a4763366e3ba4ba5272f3d68465425f5c62b207922ee2d617be920a921b06"),
            "joiner.int8.onnx": (1735861, "e5e365bd22a7f678899674ecad00a9fae23323973de73b508e54ea79eb56b3cc"),
            "tokens.txt": (15037, "7ace7d33f3784d50f9a46156cce7c411f39faab64b43df17bd5796abc56a3057"),
            "LICENSE": (2629, "be21b29b1c69af5b4a4e60a6bd7bc933eec374e52be29d1ebb9e6a17a6588491"),
            "NOTICE": (1401, "aa6f023739a3398c8439955b6c568be47d2cf01a032dbb1062b8a78b65da7e70"),
        },
    },
    SHENAVA_MODEL_KEY: {
        "archive": "Shenava-Koochik-v1.0-ONNX-Windows.zip",
        "pinned_github": (803094682, 426300005, "2c645343540cc352350ffb0e39ddf58c416cc449dbb84c192fe1ecda40c2efa0"),
        "url": "https://huggingface.co/Reza2kn/Shenava-Koochik-v1.0-sherpa-onnx/resolve/8ec923790853cc3e516cbca048dfb8a5b10592d5/",
        "source": "https://huggingface.co/Reza2kn/Shenava-Koochik-v1.0-sherpa-onnx",
        "original_name": "Shenava Koochik v1.0 (sherpa-onnx)",
        "license": "Apache 2.0",
        "files": {
            "model.onnx": (458819249, "6a564b5541920ce1c37bbc91d22e4b3a6838648b9b327eb88997e8db1f90950d"),
            "tokens.txt": (12236, "8e192963f6e666dfa5721e5cbd4710bc1ef592460a45f08cefc94b2db16a6954"),
            "LICENSE": (11358, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
        },
    },
    SHENAVA_RIZEH_PACKAGE: {
        "archive": "Shenava-Rizeh-v1.6-TinyASR.zip",
        "pinned_github": (952282909, 31996663, "ceb783e0ceeb38a750a9d9630e159988886a63c7ca3a24ed18f725da8f2d8ac0"),
        "url": "https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.6/resolve/ba40e475ebb59484ef5ffbfdd7cb030848525e34/",
        "source": "https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.6/tree/ba40e475ebb59484ef5ffbfdd7cb030848525e34",
        "original_name": "Shenava Rizeh v1.6",
        "license": "GPL-3.0-or-later",
        "upstream_paths": {"en-fa.tzf": "shenava-rizeh-v1.6.tzf"},
        "files": {
            "en-fa.tzf": (34619127, "df181fd7664592c013d0b8346f41331be16c50ddc7ddea8c38bbc3abe9965fc1"),
            "silero_vad.onnx": (2204103, "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"),
        },
    },
    TINYASR_MODEL_KEY: {
        "archive": "TinyASR-en-fa-Windows.zip",
        "url": f"https://raw.githubusercontent.com/dkaraush/tinyasr/{TINYASR_REVISION}/",
        "source": f"{TINYASR_UPSTREAM}/tree/{TINYASR_REVISION}",
        "original_name": "TinyASR en-fa",
        "original_url": "https://huggingface.co/Speech2TextPro/tinyasr-models/blob/main/en-fa.tzf.gz",
        "license": "GPL-3.0-or-later",
        "online_label": "دانلود از گیت‌هاب سازنده",
        "online_unavailable": "فایل‌های مدل فعلاً در گیت‌هاب سازنده در دسترس نیستند.",
        "github": False,
        "upstream_paths": {
            "en-fa.tzf.gz": "models/en-fa.tzf.gz",
            "silero_vad.onnx.gz": "models/silero_vad.onnx.gz",
            "tinyasr.wasm": "web/tinyasr.wasm",
        },
        "files": {
            "en-fa.tzf.gz": (30111631, "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411"),
            "silero_vad.onnx.gz": (1936861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
            "tinyasr.wasm": (686448, "1fd707f881907f75b5be5838a8dd3ba1260d53a5065ed6b1aebaa7e93f7ba215"),
            "LICENSE": (35149, "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986"),
        },
    },
}
goya_package = CATALOG[TINYASR_MODEL_KEY]
# Both distributors publish the same intended Persian weight. GitHub's gzip
# container differs from Telegram's HF artifact; only accept the exact tested
# decompressed bytes, with a bounded read, before installing either container.
PERSIAN_GITHUB_REVISION = "39021c5372df3d311c9968583c60331e03ab097b"
PERSIAN_GITHUB_SIZE = 35815700
PERSIAN_WEIGHT_SIZE = 40114515
PERSIAN_WEIGHT_SHA256 = "a80a02ad9ebf8d07b44ab748f7117a76406dab060b4db24d919095e4aab18d8e"
PERSIAN_HF_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/7a22af6ecb5b28aab96afb92be6b528b079a4d7d/models/fa.tzf.gz"
CATALOG[TINYASR_PERSIAN_PACKAGE] = {
    **goya_package,
    "archive": "TinyASR-fa-Windows.zip",
    "original_name": "Telegram TinyASR fa",
    "original_url": "https://huggingface.co/TelegramMessenger/TinyASR/blob/7a22af6ecb5b28aab96afb92be6b528b079a4d7d/models/fa.tzf.gz",
    "source": f"{TINYASR_UPSTREAM}/blob/{PERSIAN_GITHUB_REVISION}/models/fa.tzf.gz",
    "upstream_paths": {"silero_vad.onnx.gz": "models/silero_vad.onnx.gz", "fa.tzf.gz": "models/fa.tzf.gz"},
    "files": {"fa.tzf.gz": (35815690, "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f"),
              "silero_vad.onnx.gz": goya_package["files"]["silero_vad.onnx.gz"], "LICENSE": goya_package["files"]["LICENSE"]},
}
CATALOG[TINYASR_ARABIC_PACKAGE] = {
    **goya_package,
    "archive": "TinyASR-Ar-Windows.zip",
    "online_label": "دانلود عربی",
    "original_name": "TinyASR ar",
    "original_url": "https://huggingface.co/Speech2TextPro/tinyasr-models/blob/main/ar.tzf.gz",
    "source": f"{TINYASR_UPSTREAM}/blob/{TINYASR_REVISION}/models/ar.tzf.gz",
    "upstream_paths": {name: upstream for name, upstream in goya_package["upstream_paths"].items()
                       if name != "en-fa.tzf.gz"} | {"ar.tzf.gz": "models/ar.tzf.gz"},
    "files": {name: value for name, value in goya_package["files"].items() if name != "en-fa.tzf.gz"}
             | {"ar.tzf.gz": (31288207, "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4")},
}


class SetupError(Exception):
    pass


class SourceUnavailable(SetupError):
    pass


class TransferInterrupted(Exception):
    pass


def verify_file(path: Path, size: int, sha256: str) -> bool:
    if not path.is_file() or path.stat().st_size != size:
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest() == sha256


def verify_persian_weight(path: Path) -> bool:
    size, digest = CATALOG[TINYASR_PERSIAN_PACKAGE]["files"]["fa.tzf.gz"]
    if verify_file(path, size, digest):
        return True
    try:
        if path.stat().st_size != PERSIAN_GITHUB_SIZE:
            return False
        hasher = hashlib.sha256()
        count = 0
        with gzip.open(path, "rb") as stream:
            for block in iter(lambda: stream.read(BLOCK), b""):
                count += len(block)
                if count > PERSIAN_WEIGHT_SIZE:
                    return False
                hasher.update(block)
        return count == PERSIAN_WEIGHT_SIZE and hasher.hexdigest() == PERSIAN_WEIGHT_SHA256
    except (OSError, EOFError, ValueError, zlib.error):
        return False


def verify_asset(key, path, size, digest):
    return verify_persian_weight(path) if key == TINYASR_PERSIAN_PACKAGE and path.name == "fa.tzf.gz" else verify_file(path, size, digest)


def valid_asset_size(key, name, actual, expected):
    """Both official Persian gzip containers still require verify_persian_weight."""
    return actual == expected or (key == TINYASR_PERSIAN_PACKAGE and name == "fa.tzf.gz"
                                  and actual == PERSIAN_GITHUB_SIZE)


def catalog_files_ready(path: Path, package: str) -> bool:
    """Fast size check for the installed desktop packages. Downloads also check hashes and load."""
    try:
        return all(valid_asset_size(package, name, (path / name).stat().st_size, size) and (path / name).is_file()
                   for name, (size, _) in CATALOG[package]["files"].items())
    except OSError:
        return False


@lru_cache(maxsize=4)
def diarization_files_verified(directory, _fingerprint):
    return all(verify_file(directory / name, size, digest)
               for name, (size, digest) in CATALOG[DIARIZATION_PACKAGE]["files"].items())


def diarization_package_ready(directory):
    if directory is None or not (directory / DIARIZATION_RECEIPT).is_file():
        return False
    try:
        stats = ((directory / name).stat() for name in CATALOG[DIARIZATION_PACKAGE]["files"])
        fingerprint = tuple((stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns, stat.st_ino) for stat in stats)
        return diarization_files_verified(directory, fingerprint)
    except OSError:
        return False


class ModelSetup:
    def __init__(self, paths: dict[str, Path], validate, legacy_root: Path | None = None, diagnostic=None):
        self.paths = paths
        self.validate = validate
        self.legacy_root = legacy_root
        self.diagnostic = diagnostic
        self.lock = threading.Lock()
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="model-setup")
        self.requested_action = None
        self.state = {"state": "idle", "key": None, "source": None, "progress": 0,
                      "received": 0, "total": 0, "action": None, "message": ""}

        self.restore_download()

    def restore_download(self):
        # Expose the most recent unfinished transfer after a restart. Starting
        # any other model from its card also resumes its own staging files.
        newest = -1
        for key in self.paths.keys() & CATALOG.keys():
            folder = self.staging_directory(key)
            marker = folder / ".download.json"
            if self.paths[key].exists() or not marker.is_file():
                continue
            try:
                source = read_json(marker).get("source")
                if source not in ("github", "online") or marker.stat().st_mtime_ns <= newest:
                    continue
                info = CATALOG[key]
                if source == "online":
                    total = sum(size for size, _ in info["files"].values())
                    received = sum(min((folder / name).stat().st_size, size)
                                   for name, (size, _) in info["files"].items() if (folder / name).is_file())
                    if key == TINYASR_PERSIAN_PACKAGE and (folder / ".persian-github.part").is_file():
                        received += min((folder / ".persian-github.part").stat().st_size, info["files"]["fa.tzf.gz"][0])
                else:
                    received = sum(f.stat().st_size for f in folder.glob(".*.part") if f.is_file())
                    total = 0  # Re-read release metadata before appending.
                newest = marker.stat().st_mtime_ns
                self.state.update(state="paused", key=key, source=source, retryable=True,
                                  received=min(received, total) if total else received, total=total,
                                  progress=min(100, 100 * received / total) if total else 0,
                                  message="دانلود قبلی ناتمام مانده است. برای بررسی و ادامه، «ادامهٔ دانلود» را بزنید.")
            except OSError:
                continue

    def retry_notice(self, number, limit):
        self.update(message=f"ارتباط کامل نشد. تلاش دوبارهٔ خودکار {number} از {limit}…")

    def status(self):
        with self.lock:
            return dict(self.state)

    def diagnostic_fields(self, state=None):
        state = self.status() if state is None else state
        return dict(model=state["key"], source=state["source"],
                    received_mib=state["received"] // BLOCK, total_mib=state["total"] // BLOCK)

    def report(self, event, phase, *, started=None, error=None, state=None):
        if not self.diagnostic:
            return
        fields = self.diagnostic_fields(state)
        if started is not None:
            fields["elapsed_ms"] = (time.monotonic_ns() - started) // 1_000_000
        if isinstance(error, str):
            fields["error"] = error
        elif isinstance(error, httpx.HTTPStatusError):
            fields.update(error="http_status", http_status=error.response.status_code)
        elif isinstance(error, httpx.HTTPError):
            fields["error"] = "network"
        elif isinstance(error, SourceUnavailable):
            fields["error"] = "unavailable"
        elif error is not None:
            code = fault_code(error, "setup")
            fields["error"] = (
                code if code in {"disk_full", "low_memory"} else
                "model_error" if phase == "verify" else
                "io_error" if isinstance(error, OSError) else "invalid_package"
            )
        self.diagnostic("model_setup", event, phase, **fields)

    def update(self, **changes):
        with self.lock:
            self.state.update(changes)

    def check_transfer(self):
        with self.lock:
            if self.requested_action is not None:
                raise TransferInterrupted()

    def control(self, action, key):
        with self.lock:
            state = self.state["state"]
            source = self.state["source"]
            if key != self.state["key"] or source not in DOWNLOAD_SOURCES:
                raise SetupError("دانلود فعالی برای این مدل پیدا نشد.")
            if action == "resume" and (state == "paused" or (state == "error" and self.state.get("retryable", True))):
                pass
            elif action in {"pause", "cancel"} and state == "working":
                if self.requested_action != "cancel":
                    self.requested_action = action
                    self.state.update(action=action, message="در حال توقف دانلود…" if action == "pause" else "در حال لغو دانلود…")
                return
            elif action == "cancel" and state in {"paused", "error"}:
                self.finish_interruption("cancel", self.staging_directory(key))
                if self.diagnostic:
                    self.diagnostic("model_setup", self.state["state"] if self.state["state"] == "cancelled" else "failed",
                                    "transfer", model=key, source=source)
                return
            else:
                raise SetupError("این گزینه در وضعیت فعلی دانلود در دسترس نیست.")
        self.start(key, source, resuming=True)

    def staging_directory(self, key):
        target = self.paths[key]
        return target.with_name(f".{target.name}.partial")

    def finish_interruption(self, action, staging):
        if action == "pause":
            self.state.update(state="paused", action=None, message="دانلود متوقف شد. می‌توانید از همین‌جا ادامه دهید.")
            return
        try:
            if staging.exists():
                shutil.rmtree(staging)
            self.state.update(state="cancelled", action=None, received=0, progress=0,
                              message="دانلود لغو شد و فایل‌های موقت پاک شدند.")
        except OSError:
            logger.exception("Could not discard partial model files")
            self.state.update(state="error", action=None, message="پاک کردن فایل‌های موقت انجام نشد. دوباره تلاش کنید.")

    def nearby(self, key):
        folder = os.environ.get("WHISPER_OFFLINE_FOLDER")
        if folder:
            path = Path(folder) / CATALOG[key]["archive"]
            if path.is_file():
                return path
        return None

    def legacy_model(self, key):
        if self.legacy_root is None:
            return None
        target = self.paths[key]
        source = self.legacy_root / target.name
        if source.resolve() == target.resolve():
            return None
        try:
            for name, (size, _) in CATALOG[key]["files"].items():
                if not (source / name).is_file() or not valid_asset_size(key, name, (source / name).stat().st_size, size):
                    return None
        except OSError:
            return None
        return source

    def incomplete_directory(self, key):
        if key not in self.paths or key not in CATALOG:
            return None
        directory = self.paths[key]
        try:
            if not directory.is_dir() or directory.is_symlink() or directory.is_junction():
                return None
            ready = (diarization_package_ready(directory) if key == DIARIZATION_PACKAGE
                     else catalog_files_ready(directory, key))
            return None if ready else directory
        except OSError:
            return None

    def backup_incomplete(self, key):
        # A separate, explicitly confirmed action. Never erase or overwrite the
        # old directory, even if a subsequent download or verification fails.
        with self.lock:
            if self.state["state"] == "working":
                raise SetupError("ابتدا منتظر پایان آماده‌سازی مدل بمانید.")
            directory = self.incomplete_directory(key)
            if directory is None:
                raise SetupError("پوشهٔ ناقصی برای این بسته پیدا نشد. صفحه را دوباره باز کنید.")
            backup = directory.with_name(f"{directory.name}.backup-{uuid.uuid4().hex[:12]}")
            try:
                if backup.exists() or backup.is_symlink():
                    raise SetupError("نام پوشهٔ پشتیبان در دسترس نیست. دوباره تلاش کنید.")
                directory.rename(backup)
            except OSError as exc:
                raise SetupError("تغییر نام پوشه ممکن نشد. دسترسی نوشتن و باز بودن فایل‌ها را بررسی کنید.") from exc
            return backup.name

    def catalog(self):
        return {
            key: {
                "archive": info["archive"], "online": bool(info["url"]),
                "online_label": info.get("online_label", "دانلود از هاگینگ‌فیس"),
                # Only expose an alternate network after a failed transfer.
                # Packages without our own verified ZIP keep their native source.
                "online_backup": bool(info.get("pinned_github") and info["url"]),
                "github": info.get("github", True),
                "github_archive_url": GITHUB_MODEL_ASSETS + info["archive"] if info.get("pinned_github") else None,
                "nearby": self.nearby(key) is not None, "source": info["source"],
                "original_name": info.get("original_name"),
                "original_url": info.get("original_url", info["source"]),
                "companion_model": info.get("companion_model"),
                "legacy": self.legacy_model(key) is not None,
                "incomplete": self.incomplete_directory(key) is not None,
                "license": info["license"],
                "megabytes": round(sum(size for size, _ in info["files"].values()) / 10**6),
                "gigabytes": round(sum(size for size, _ in info["files"].values()) / DISPLAY_GB, 2),
                "required_gb": round((sum(size for size, _ in info["files"].values()) + HEADROOM) / DISPLAY_GB, 1),
            }
            for key, info in CATALOG.items() if key in self.paths
        }

    def start(self, key, source, upload=None, *, resuming=False):
        if key not in self.paths or key not in CATALOG or source not in DOWNLOAD_SOURCES | {"nearby", "upload", "legacy"}:
            raise SetupError("بستهٔ مدل معتبر نیست.")
        archive = self.nearby(key) if source == "nearby" else None
        legacy = self.legacy_model(key) if source == "legacy" else None
        if ((source == "online" and not CATALOG[key]["url"])
                or (source == "github" and not CATALOG[key].get("github", True))
                or (source == "nearby" and archive is None)
                or (source == "legacy" and legacy is None)
                or (source == "upload" and upload is None)):
            raise SetupError("این منبع در دسترس نیست.")
        target = self.paths[key]
        info = CATALOG[key]
        size = sum(length for length, _ in info["files"].values())
        with self.lock:
            if self.state["state"] == "working":
                raise SetupError("آماده‌سازی یک مدل در جریان است.")
            if target.exists():
                raise SetupError("پوشهٔ این مدل از قبل وجود دارد. اگر مدل ناقص است، پوشهٔ آن را از مسیر نصب جابه‌جا کنید و دوباره تلاش کنید.")
            self.requested_action = None
            self.state.update(state="working", key=key, source=source, progress=0, action=None,
                              received=0, total=0 if source == "github" else size,
                              diagnostic_phase="transfer", retryable=True, message="در حال آماده‌سازی مدل…")

        started = time.monotonic_ns()
        self.report("resumed" if resuming else "started", "transfer")
        out_of_space = False
        try:
            target.parent.mkdir(parents=True, exist_ok=True)
            staging = self.staging_directory(key)
            staging.mkdir(exist_ok=True)
            if source in DOWNLOAD_SOURCES:
                write_json(staging / ".download.json", {"source": source})
            downloaded = sum(min((staging / name).stat().st_size, length)
                             for name, (length, _) in info["files"].items() if (staging / name).is_file())
            if shutil.disk_usage(target.parent).free < size - downloaded + HEADROOM + (size if upload else 0):
                out_of_space = True
                raise SetupError("فضای آزاد کافی نیست. فضای دیسک را آزاد کنید و دوباره تلاش کنید.")
            if upload:
                archive = target.parent / f".{target.name}.upload.zip"
                upload.save(archive)
            self.worker.submit(self.install, key, target, staging, archive, legacy, upload is not None, source, started)
        except Exception as exc:
            if upload and archive is not None:
                archive.unlink(missing_ok=True)
            message = str(exc) if isinstance(exc, SetupError) else "ذخیرهٔ بسته انجام نشد. فضای آزاد دیسک را بررسی کنید."
            self.update(state="error", message=message)
            self.report("failed", "transfer", started=started, error="disk_full" if out_of_space else exc)
            if not isinstance(exc, SetupError):
                logger.exception("Could not stage model package")
            raise SetupError(message) from exc

    def install(self, key, target, staging, archive, legacy, uploaded, source, started):
        info = CATALOG[key]
        total = sum(size for size, _ in info["files"].values())
        completed = 0
        copying = archive is not None or legacy is not None
        verifying_runtime = False
        downloaded_archive = None
        phase = "transfer"
        diagnostic_error = None

        def report(received):
            self.check_transfer()
            self.update(received=received, total=total, progress=100 * received / total,
                        message="در حال کپی فایل‌های مدل…" if copying else "در حال دریافت مدل…")

        try:
            self.update(message="در حال کپی فایل‌های مدل…" if copying else "در حال دریافت مدل…")
            with ExitStack() as stack:
                client = stack.enter_context(online_client()) if not copying else None
                if source == "github":
                    self.update(message="در حال بررسی بسته در گیت‌هاب…")
                    downloaded_archive = self.download_github(client, info, staging)
                    self.update(message="در حال بررسی و باز کردن بستهٔ گیت‌هاب…")
                    copying = True
                if source == "online" and info.get("probe_ct2"):
                    def probe():
                        with response_stream(client, info["url"] + "model.bin", {"Range": "bytes=0-0"},
                                             self.check_transfer) as response:
                            if response.status_code == 404:
                                raise SourceUnavailable("نسخهٔ سازگار جیوا (CT2) فعلاً در هاگینگ‌فیس موجود نیست.")
                            response.raise_for_status()
                    retry(probe, self.check_transfer, self.retry_notice)
                bundle_path = archive or downloaded_archive
                bundle = stack.enter_context(zipfile.ZipFile(bundle_path)) if bundle_path is not None else None
                if bundle is not None:
                    members = [entry.filename for entry in bundle.infolist() if entry.filename in info["files"]]
                    if len(members) != len(set(members)):
                        raise SetupError("فایل تکراری در بستهٔ مدل وجود دارد. بستهٔ اصلی را انتخاب کنید.")
                for name, (size, sha256) in info["files"].items():
                    self.check_transfer()
                    path = staging / name
                    # Check the selected offline source even after an interrupted
                    # network install left otherwise valid files in staging.
                    if copying or not verify_asset(key, path, size, sha256):
                        path.parent.mkdir(parents=True, exist_ok=True)
                        def progress(count):
                            if downloaded_archive is None:
                                report(completed + count)

                        if copying:
                            actual_size = bundle.getinfo(name).file_size if bundle is not None else (legacy / name).stat().st_size
                            if not valid_asset_size(key, name, actual_size, size):
                                raise SetupError("این بسته با مدل انتخابی مطابقت ندارد.")
                            stream = bundle.open(name) if bundle is not None else (legacy / name).open("rb")
                            with stream as data, path.open("wb") as output:
                                copy_blocks(iter(lambda: data.read(BLOCK), b""), output, 0, actual_size,
                                            lambda count: progress(min(size, count)), self.check_transfer)
                        elif key == TINYASR_PERSIAN_PACKAGE and name == "fa.tzf.gz":
                            url = f"https://raw.githubusercontent.com/dkaraush/tinyasr/{PERSIAN_GITHUB_REVISION}/models/fa.tzf.gz"
                            # These two gzip streams are not byte-compatible. Keep separate prefixes.
                            primary = staging / ".persian-github.part"
                            try:
                                if not verify_persian_weight(primary):
                                    download(client, url, primary, PERSIAN_GITHUB_SIZE,
                                             lambda count: progress(min(size, count)), self.check_transfer,
                                             on_retry=self.retry_notice)
                                if not verify_persian_weight(primary):
                                    primary.unlink(missing_ok=True)
                                    raise SetupError("وزن مدل با نسخهٔ تأییدشدهٔ تلگرام مطابقت ندارد.")
                                primary.replace(path)
                            except (SetupError, httpx.HTTPError):
                                self.check_transfer()
                                self.update(message="دریافت از منبع پشتیبان تلگرام…")
                                download(client, PERSIAN_HF_URL, path, size, progress, self.check_transfer,
                                         on_retry=self.retry_notice)
                        else:
                            upstream = info.get("upstream_paths", {}).get(name, name)
                            download(client, info["url"] + upstream, path, size, progress, self.check_transfer,
                                     on_retry=self.retry_notice)
                        if not verify_asset(key, path, size, sha256):
                            if copying or path.stat().st_size >= size:
                                path.unlink(missing_ok=True)
                            raise SetupError("فایل مدل کامل یا سالم نیست. دوباره تلاش کنید.")
                    completed += size
                    if downloaded_archive is None:
                        report(completed)
            verifying_runtime = True
            phase = "verify"
            self.update(diagnostic_phase=phase, message="در حال بررسی اجرای مدل روی این رایانه…")
            self.validate(staging, key)
            if key == DIARIZATION_PACKAGE:
                (staging / DIARIZATION_RECEIPT).touch()
            with self.lock:
                if self.requested_action is not None:
                    raise TransferInterrupted()
                phase = "install"
                for cached_archive in staging.glob(".github-*.zip.part"):
                    cached_archive.unlink()
                (staging / ".persian-github.part").unlink(missing_ok=True)
                (staging / ".download.json").unlink(missing_ok=True)
                staging.rename(target)
                self.state.update(state="ready", progress=100, diagnostic_phase=phase, message="مدل آماده است.")
                outcome = dict(self.state)
        except Exception as exc:
            with self.lock:
                if self.requested_action is not None:
                    self.finish_interruption(self.requested_action, staging)
                    self.requested_action = None
                else:
                    diagnostic_error = exc
                    if not isinstance(exc, (SetupError, httpx.HTTPError)):
                        logger.exception("Model preparation failed from %s", source)
                    if isinstance(exc, SetupError):
                        message = str(exc)
                    elif fault_code(exc, "setup") == "disk_full":
                        message = "فضای ذخیره‌سازی کافی نیست. پس از آزاد کردن فضا دانلود را ادامه دهید."
                    elif isinstance(exc, (KeyError, zipfile.BadZipFile)) and (archive or downloaded_archive):
                        message = "فایل ZIP سالم نیست یا برای مدل دیگری ساخته شده است."
                    elif verifying_runtime:
                        message = "مدل روی این رایانه بارگذاری نشد. مشخصات رایانه را برای پشتیبانی بفرستید."
                    elif copying:
                        message = "کپی مدل انجام نشد. فضای دیسک و دسترسی به فایل را بررسی کنید."
                    elif source == "github":
                        limit = github_limit_message(exc.response) if isinstance(exc, httpx.HTTPStatusError) else None
                        message = limit or "دانلود از گیت‌هاب کامل نشد. اتصال اینترنت را بررسی کنید و دوباره تلاش کنید."
                    elif isinstance(exc, httpx.HTTPStatusError) and exc.response.status_code in {401, 403, 404}:
                        message = info.get("online_unavailable", "فایل‌های سازگار مدل در هاگینگ‌فیس در دسترس نیستند.")
                    else:
                        message = "دانلود کامل نشد. اتصال اینترنت را بررسی کنید و «ادامهٔ دانلود» را بزنید."
                    unavailable = isinstance(exc, SourceUnavailable)
                    if downloaded_archive is not None and not verifying_runtime and isinstance(
                            exc, (zipfile.BadZipFile, KeyError, SetupError, zlib.error, EOFError)):
                        try:
                            downloaded_archive.unlink(missing_ok=True)
                        except OSError:
                            logger.warning("Could not remove invalid GitHub archive")
                    self.state.update(state="error", action=None, retryable=not unavailable, message=message)
                outcome = dict(self.state)
        finally:
            if uploaded:
                archive.unlink(missing_ok=True)
        status = outcome["state"]
        event = "completed" if status == "ready" else status if status in {"paused", "cancelled"} else "failed"
        self.report(event, phase, started=started, error=diagnostic_error, state=outcome)

    def download_github(self, client, info, staging):
        # A known ZIP needs no API round-trip or token. Never let a change to the
        # release metadata replace the reviewed archive digest or resume key.
        self.check_transfer()
        if "github_split" in info:
            return self.download_github_split(client, info, staging)
        if pinned := info.get("pinned_github"):
            asset_id, size, pinned_digest = pinned
        else:
            def metadata():
                release = client.get(f"https://api.github.com/repos/{GITHUB_DOWNLOAD_REPO}/releases/tags/models",
                                     headers={"X-GitHub-Api-Version": "2022-11-28", "Accept": "application/vnd.github+json"},
                                     follow_redirects=False)
                if release.status_code >= 500 or release.status_code in {408, 425, 429}:
                    release.raise_for_status()
                check_github_response(release)
                return release

            release = retry(metadata, self.check_transfer, self.retry_notice)
            self.check_transfer()
            assets = {item["name"]: item for item in release.json().get("assets", [])
                      if item.get("state") == "uploaded"}
            asset = assets.get(info["archive"])
            if asset is None:
                raise SourceUnavailable("فعلاً این امکان موجود نیست.")
            asset_id, size = asset["id"], asset["size"]
            digest = re.fullmatch(r"sha256:([a-f0-9]{64})", str(asset.get("digest")))
            if not digest:
                raise SourceUnavailable("اثر انگشت بستهٔ گیت‌هاب در دسترس نیست.")
            pinned_digest = digest[1]
        if type(asset_id) is not int or type(size) is not int or not 0 < size < 2 * 1024**3:
            raise SetupError("بستهٔ مدل در گیت‌هاب معتبر نیست.")
        archive = staging / f".github-{asset_id}.zip.part"
        for previous in staging.glob(".github-*.zip.part"):
            if previous != archive:
                previous.unlink()
        received = archive.stat().st_size if archive.is_file() else 0
        if received > size:
            archive.unlink()
            received = 0
        remaining = sum(length for name, (length, _) in info["files"].items()
                        if not (staging / name).is_file() or (staging / name).stat().st_size != length)
        if shutil.disk_usage(staging).free < size - received + remaining + HEADROOM:
            raise SetupError("برای دریافت و باز کردن بستهٔ گیت‌هاب فضای آزاد کافی وجود ندارد.")

        def report(count):
            self.check_transfer()
            self.update(message="در حال دانلود از گیت‌هاب…", received=count, total=size, progress=100 * count / size)

        report(received)
        if received != size:
            url = GITHUB_MODEL_ASSETS + info["archive"]
            download(client, url, archive, size, report, self.check_transfer, check_response=check_github_response,
                     on_retry=self.retry_notice)
        if not archive.is_file() or archive.stat().st_size != size:
            raise SetupError("بستهٔ گیت‌هاب کامل دریافت نشد. دوباره تلاش کنید.")
        if not verify_file(archive, size, pinned_digest):
            archive.unlink(missing_ok=True)
            raise SetupError("چک‌سام بستهٔ کامل مدل مطابقت ندارد.")
        return archive

    def download_github_split(self, client, info, staging):
        size, chunk_size, digest = info["github_split"]
        checksums = info.get("pinned_parts", ())
        offsets = range(0, size, chunk_size)
        if len(checksums) != len(offsets) or not all(re.fullmatch(r"[a-f0-9]{64}", s) for s in checksums):
            raise SetupError("فهرست بررسی بخش‌های بستهٔ مدل کامل نیست.")
        archive = staging / f".github-{digest[:12]}.zip.part"
        parts = []
        for index, (offset, checksum) in enumerate(zip(offsets, checksums, strict=True), 1):
            name = f"{info['archive']}.{index:03}"
            part_size = min(chunk_size, size - offset)
            parts.append((name, staging / f".{name}.part", part_size, checksum))
        if not verify_file(archive, size, digest):
            archive.unlink(missing_ok=True)
            cached = sum(min(path.stat().st_size, length) for _, path, length, _ in parts if path.is_file())
            required = max(size, sum(length for length, _ in info["files"].values()))
            if shutil.disk_usage(staging).free < size - cached + required + HEADROOM:
                raise SetupError("برای دریافت و باز کردن بستهٔ گیت‌هاب فضای آزاد کافی وجود ندارد.")
            completed = 0

            def report(count):
                self.check_transfer()
                received = completed + count
                self.update(message="در حال دانلود از گیت‌هاب…", received=received, total=size,
                            progress=100 * received / size)

            for name, path, length, checksum in parts:
                self.check_transfer()
                if not verify_file(path, length, checksum):
                    if path.is_file() and path.stat().st_size >= length:
                        # A full but corrupt cached part cannot be resumed.
                        path.unlink()
                    url = GITHUB_MODEL_ASSETS + name
                    download(client, url, path, length, report, self.check_transfer, check_response=check_github_response,
                             on_retry=self.retry_notice)
                    if not verify_file(path, length, checksum):
                        if path.is_file() and path.stat().st_size >= length:
                            path.unlink()
                        raise SetupError("یکی از بخش‌های بسته کامل یا سالم نیست. دوباره تلاش کنید.")
                completed += length
                report(0)
            self.update(message="در حال بررسی بستهٔ دریافت‌شده…")
            with archive.open("wb") as target:
                for _, path, _, _ in parts:
                    with path.open("rb") as source:
                        for block in iter(lambda: source.read(BLOCK), b""):
                            self.check_transfer()
                            target.write(block)
            if not verify_file(archive, size, digest):
                archive.unlink(missing_ok=True)
                raise SetupError("چک‌سام بستهٔ کامل مدل مطابقت ندارد.")
        for _, path, _, _ in parts:
            path.unlink(missing_ok=True)
        return archive


def check_github_response(response):
    if response.status_code == 404:
        raise SourceUnavailable("فعلاً این امکان موجود نیست.")
    if message := github_limit_message(response):
        raise SetupError(message)
    if response.status_code in {401, 403}:
        raise SourceUnavailable("گیت‌هاب اجازهٔ دریافت این بسته را نداد. عمومی بودن انتشار را بررسی کنید.")
    response.raise_for_status()


def online_client():
    return httpx.Client(follow_redirects=True, timeout=httpx.Timeout(12), headers={"Accept-Encoding": "identity"})


def copy_blocks(blocks, output, count, size, progress, check_transfer=lambda: None):
    for block in blocks:
        check_transfer()
        count += len(block)
        if count > size:
            raise SetupError("حجم فایل دریافتی با نسخهٔ این مدل مطابقت ندارد.")
        output.write(block)
        progress(count)


def download(client, url, path, size, progress, check_transfer=lambda: None, check_response=None, *, on_retry=None):
    try:
        transfer(client, url, path, size, progress, check_transfer, check_response=check_response, on_retry=on_retry)
    except InvalidDownload as error:
        raise SetupError(str(error)) from error
