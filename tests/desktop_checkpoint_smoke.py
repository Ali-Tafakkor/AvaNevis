"""Exercise the private Windows checkpoint, never an installed user's profile."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from windows_product_smoke import launch, stop, until


GOYA = "tinyasr-en-fa"
BAD_MEDIA = b"AvaNevis offline corrupt-media test fixture (not a recording)."


def submit(client, name, contents):
    response = client.post("/api/batches", data={"model": GOYA, "language": "fa"},
                           files={"files": (name, contents, "application/octet-stream")})
    response.raise_for_status()
    return response.json()["jobs"][0]["id"]


def terminal(client, job):
    def poll():
        response = client.get(f"/api/jobs/{job}")
        response.raise_for_status()
        result = response.json()
        return result if result["status"] not in {"queued", "loading_model", "transcribing"} else None
    return until(poll, timeout=180)


def verify(program, profile, sample):
    if profile.exists():
        raise ValueError("The smoke test requires a fresh, separate profile")
    profile.mkdir(parents=True)
    # A legacy forced-GPU preference must never force the accelerator now.
    (profile / "performance.json").write_text(json.dumps({"compute": "gpu", "threads": 2}), encoding="utf-8")
    client = None
    try:
        client, home = launch(program, profile, program / "models")
        assert home.status_code == 200 and 'id="compute-mode"' not in home.text
        assert "پردازش خودکار گویا و رسا" in home.text
        assert client.put("/api/hardware/compute", json={"compute": "gpu"}).json() == {"compute": "auto"}
        healthy = submit(client, "sample.wav", sample.read_bytes())
        result = terminal(client, healthy)
        assert result["status"] == "completed" and result["transcript"].strip(), result["status"]
        assert result["inference_device"] == "cpu", result["inference_device"]  # short fixture
        assert client.get(f"/api/jobs/{healthy}/download/pdf").content.startswith(b"%PDF-")
        print("Windows product: automatic CPU path, text, history and PDF passed.", flush=True)

        failed = submit(client, "corrupt.mp3", BAD_MEDIA)
        broken = terminal(client, failed)
        assert broken["status"] == "interrupted" and not broken["transcript"] and broken["can_retry"]
        # Media playback intentionally requires a saved transcript. Inspect the
        # original only inside this dedicated QA profile, not a user profile.
        retained = profile / "data" / "jobs" / failed / "input.mp3"
        assert retained.read_bytes() == BAD_MEDIA
        assert json.loads((retained.parent / "job.json").read_text(encoding="utf-8"))["decode_retry"] is True
        assert [item["id"] for item in client.get("/api/history").json()] == [healthy]
        print("Early media failure: original bytes preserved; no empty history entry.", flush=True)
        stop(client)
        client = None

        client, _ = launch(program, profile, program / "models")
        reopened = client.get(f"/api/jobs/{failed}").json()
        assert reopened["status"] == "interrupted" and reopened["can_retry"]
        assert retained.read_bytes() == BAD_MEDIA
        response = client.post(f"/api/jobs/{failed}/retry")
        assert response.status_code == 202
        assert terminal(client, failed)["status"] == "interrupted"
        assert retained.read_bytes() == BAD_MEDIA
        assert [item["id"] for item in client.get("/api/history").json()] == [healthy]
        print("Restart and retry: queue, missing transcript and original input safely retained.", flush=True)

        # A confirmed full exit can happen before the second file reaches the worker.
        data = sample.read_bytes()
        batch = client.post("/api/batches", data={"language": "fa", "model": GOYA},
                            files=[("files", (f"queued{i}.wav", data, "audio/wav")) for i in range(3)])
        batch.raise_for_status()
        last = batch.json()["jobs"][-1]["id"]
        assert client.post("/api/exit").status_code == 409
        client.post("/api/exit", json={"confirmed": True}).raise_for_status()
        client.close()
        client = None
        until(lambda: not (profile / "endpoint").exists(), timeout=20)
        client, _ = launch(program, profile, program / "models")
        route = f"/api/jobs/{last}"
        assert client.get(route).json()["can_retry"]
        assert client.post(route + "/retry").status_code == 202
        done = terminal(client, last)
        assert done["status"] == "completed" and done["transcript"].strip()
        assert client.get(route + "/media").content == data
        print("Full exit, relaunch and retry of a queued file with the same bytes passed.", flush=True)
    finally:
        if client is not None:
            stop(client)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--program", type=Path, required=True)
    parser.add_argument("--profile", type=Path, required=True)
    parser.add_argument("--sample", type=Path, required=True, help="short, non-private speech fixture under 10 seconds")
    args = parser.parse_args()
    verify(args.program.resolve(), args.profile.resolve(), args.sample.resolve())
