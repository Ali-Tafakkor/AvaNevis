from __future__ import annotations

import importlib.metadata
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parent
MODELS = {
    "givia-persian-turbo": ROOT / "models" / "faster-whisper-large-v3-turbo-persian",
    "nava-ct2": ROOT / "models" / "nava-ct2",
}


def main() -> None:
    packages = ["faster-whisper", "ctranslate2", "av", "Flask", "waitress", "fpdf2", "uharfbuzz", "wasmtime",
                "httpx", "socksio"]
    versions = {name: importlib.metadata.version(name) for name in packages}
    from faster_whisper import WhisperModel

    required = ["config.json", "model.bin", "tokenizer.json", "vocabulary.json"]
    verified_models = {}
    for model_key, model_path in MODELS.items():
        for name in required:
            path = model_path / name
            if not path.is_file() or path.stat().st_size == 0:
                raise RuntimeError(f"Missing or empty model file: {path}")
        print(f"Loading {model_key} on CPU/int8 for verification...")
        model = WhisperModel(
            str(model_path), device="cpu", compute_type="int8", cpu_threads=8
        )
        del model
        verified_models[model_key] = {
            "available": True,
            "model_bin_gib": round(
                (model_path / "model.bin").stat().st_size / (1024**3), 3
            ),
        }
    result = {
        "ok": True,
        "models": verified_models,
        "device": "cpu",
        "compute_type": "int8",
        "packages": versions,
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

