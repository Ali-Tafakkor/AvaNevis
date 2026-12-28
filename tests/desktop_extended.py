"""Long audio, every speaker ceiling and interrupt/resume on a disposable install.

Run with an isolated Windows package containing Gooya and the verified speaker
models. The --sample input must be a non-private 16 kHz mono Persian speech WAV.
The two check functions can also be called with a Unix smoke-test client.
"""
import argparse
from io import BytesIO
from pathlib import Path
import sys
import time
import wave
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from desktop_models import GOYA, ACTIVE, pcm, request, wait_for


def submit(client, data, **options):
    r = request(client, "POST", "/api/batches", data={"language": "fa", "model": GOYA, **options},
                files={"files": ("تمرین فارسی.wav", data, "audio/wav")})
    assert r.status_code == 202
    return "/api/jobs/" + r.json()["jobs"][0]["id"]


def check_speakers(client, data):
    for limit in ("-1", "9", "10", "", "۴", "3.0"):
        r = client.post("/api/batches", data={"model": GOYA, "language": "fa",
                                             "diarization": "1", "speaker_limit": limit},
                        files={"files": ("bad.wav", data, "audio/wav")})
        assert r.status_code == 400, (limit, r.status_code)
    for limit in range(9):
        route = submit(client, data, diarization="1", speaker_limit=str(limit))

        def phase():
            job = request(client, "GET", route).json()
            assert job["status"] in ACTIVE | {"completed"}, (job["status"], job.get("error"))
            speaker = (job.get("diarization") or {}).get("status")
            assert speaker not in {"failed", "interrupted"}, speaker
            return speaker

        if limit == 0:
            wait_for(lambda: phase() in {"queued", "running"})
            cancelled = request(client, "POST", route + "/cancel").json()
            text = cancelled["transcript"]
            assert text and cancelled["history_saved_at"]
            wait_for(lambda: phase() == "cancelled")
            saved = request(client, "GET", route).json()
            assert saved["transcript"] == text and saved["status"] == "completed"
            assert request(client, "GET", route + "/media").content == data
            for value in (True, False, -1, 9, 2.5, "4", None):
                assert client.post(route + "/diarization", json={"speaker_limit": value}).status_code == 400
            for _ in range(2):
                retry = request(client, "POST", route + "/diarization", json={"speaker_limit": 0})
                assert retry.status_code == 202 and retry.json()["id"] == saved["id"]
        wait_for(lambda: phase() == "completed", 300)
        completed = request(client, "GET", route).json()
        response = request(client, "GET", route + "/diarization").json()
        dialogue = response["conversation"]
        assert dialogue["rows"] and completed["history_saved_at"] and completed["transcript"].strip()
        assert (dialogue["engine"] == "single") == (limit == 1)
        assert dialogue["speaker_limit"] == limit
        speakers = {row["speaker"] for row in dialogue["rows"] if row["speaker"]}
        assert not limit or len(speakers) <= limit
        if limit == 1:
            assert len(speakers) == 1
        assert all(row["word_count"] > 0 for row in dialogue["rows"])
        for fmt in ("md", "docx", "pdf"):
            export = request(client, "GET", route + "/download/" + fmt, params={"view": "conversation"})
            assert export.content and "attachment" in export.headers["content-disposition"]
        print("Speaker limit", limit, "assigned", len(speakers), "rows", len(dialogue["rows"]), flush=True)


def check_length(client, data, minutes):
    source = pcm(data)
    assert source and 1 <= minutes <= 60
    frames = 16000 * 60 * minutes
    blob = BytesIO()
    with wave.open(blob, "wb") as w:
        w.setparams((1, 2, 16000, frames, "NONE", "NONE"))
        w.writeframes((source * (1 + frames * 2 // len(source)))[:frames * 2])
    content = blob.getvalue()
    started = time.monotonic()
    route = submit(client, content)
    progress = []

    def final():
        job = request(client, "GET", route).json()
        progress.append(job.get("progress", 0))
        assert job["status"] in ACTIVE | {"completed"}, (job["status"], job.get("error"))
        return job if job["status"] == "completed" else None

    job = wait_for(final, max(360, minutes * 60))
    assert abs(job["duration_seconds"] - 60 * minutes) <= .01 and job["file_size"] == len(content)
    assert job["transcript"].strip() and job["history_saved_at"] and job["progress"] == 100
    assert min(progress) < 100 and max(progress) == 100
    assert job["segments"][0]["start"] < 60 and job["segments"][-1]["end"] > 60 * (minutes - 1)
    assert all(0 <= s["start"] <= s["end"] <= 60 * minutes + .01 for s in job["segments"])
    assert request(client, "GET", route + "/media", headers={"Range": "bytes=-1024"}).content == content[-1024:]
    for fmt in ("md", "docx", "pdf"):
        body = request(client, "GET", route + "/download/" + fmt).content
        if fmt == "pdf":
            assert body.startswith(b"%PDF-") and b"%%EOF" in body[-100:]
        elif fmt == "docx":
            with zipfile.ZipFile(BytesIO(body)) as document:
                assert document.testzip() is None
        else:
            assert body.decode("utf-8").strip()
    print("Long file", minutes, "minutes", len(job["segments"]), "segments",
          len(job["transcript"]), "chars", round(time.monotonic() - started, 2), "s elapsed", flush=True)
    return route, job["transcript"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--program", required=True, type=Path)
    parser.add_argument("--profile", required=True, type=Path)
    parser.add_argument("--sample", required=True, type=Path)
    parser.add_argument("--minutes", type=int, default=20)
    parser.add_argument("--prepare-speakers", action="store_true", help="Download and verify the speech separation package")
    options = parser.parse_args()
    from windows_product_smoke import launch, stop
    program, profile = options.program.resolve(), options.profile.resolve()
    profile.mkdir(parents=True, exist_ok=False)
    client, _ = launch(program, profile, program / "models")
    try:
        if options.prepare_speakers:
            from desktop_models import prepare
            prepare(client, "nemotron-diarization")
        speech = options.sample.read_bytes()
        check_speakers(client, speech)
        long_route, expected = check_length(client, speech, options.minutes)
    finally:
        try:
            stop(client)
        except Exception:
            client.post("/api/exit", json={"confirmed": True})
            client.close()
            raise
    client, _ = launch(program, profile, program / "models")
    try:
        reopened = request(client, "GET", long_route).json()
        assert reopened["transcript"] == expected and reopened["media_available"]
        assert len(request(client, "GET", "/api/history").json()) == 10
        print("All 10 results survived restart.", flush=True)
    finally:
        stop(client)
