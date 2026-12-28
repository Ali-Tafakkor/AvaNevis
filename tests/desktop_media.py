"""Black-box media and history tests for a disposable installed desktop profile.

Use speech recorded for testing or generated for the test. No sample is in the
source tree. All encodings, including video tracks, are generated locally.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

# (extension, audio codec, sample rate, channels, optional video codec)
CASES = (
    ("aac", "aac", 32000, 1, None),
    ("avi", "libmp3lame", 44100, 2, "mpeg4"),
    ("flac", "flac", 16000, 1, None),
    ("m4a", "aac", 44100, 2, None),
    ("mkv", "flac", 48000, 1, "mpeg4"),
    ("mov", "pcm_s16le", 48000, 2, "mpeg4"),
    ("mp3", "libmp3lame", 22050, 1, None),
    ("mp4", "aac", 48000, 2, "mpeg4"),
    ("mpeg", "mp2", 44100, 2, "mpeg2video"),
    ("mpg", "mp2", 32000, 1, "mpeg2video"),
    ("oga", "flac", 16000, 1, None),
    ("ogg", "libvorbis", 44100, 2, None),
    ("opus", "libopus", 48000, 1, None),
    ("wav", "pcm_s16le", 8000, 1, None),
    ("webm", "libopus", 48000, 2, "libvpx"),
    ("wma", "wmav2", 44100, 2, None),
)
TERMINAL = {"completed", "failed", "cancelled", "interrupted"}


def encode(folder, sample):
    ffmpeg = os.environ.get("FFMPEG_BINARY") or shutil.which("ffmpeg")
    if not ffmpeg:
        from imageio_ffmpeg import get_ffmpeg_exe
        ffmpeg = get_ffmpeg_exe()
    video = ["-f", "lavfi", "-i", "color=c=teal:s=128x80:r=25"]

    def convert(name, *options):
        dest = folder / name
        subprocess.run([ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", *options, str(dest)],
                       check=True, timeout=40)
        return dest.read_bytes()

    encodings = {}
    for ext, codec, rate, channels, visual in CASES:
        inputs = ["-i", str(sample)]
        if visual:
            inputs += [*video, "-map", "0:a", "-map", "1:v", "-c:v", visual, "-shortest"]
        encodings[ext] = convert("speech." + ext, *inputs, "-t", "8", "-ac", str(channels), "-ar", str(rate),
                                 "-c:a", codec, "-threads", "1")
    encodings["video-only"] = convert("no-sound.mp4", *video, "-t", "1", "-an", "-c:v", "mpeg4")
    encodings["silence"] = convert("silent.wav", "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono", "-t", "2")
    return encodings


def check_media(client, sample):
    with tempfile.TemporaryDirectory(prefix="avanevis-encodings-") as work:
        media = encode(Path(work), sample)

    def send(items):
        return client.post("/api/batches", data={"language": "fa", "model": "tinyasr-en-fa"},
                           files=[("files", (name, data, "application/octet-stream")) for name, data in items])

    before = {item["id"] for item in client.get("/api/history").json()}
    assert send([("invalid.txt", b"no")]).status_code == 400
    assert send([("ok.wav", media["wav"]), ("invalid.wav.txt", b"x")]).status_code == 400
    assert send([("ok.wav", media["wav"]), ("empty.wav", b"")]).status_code == 400
    assert client.post("/api/batches").status_code == 400
    items = [(f"گفتار آزمایشی {i:02}.{ext.upper()}", media[ext]) for i, (ext, *_) in enumerate(CASES)]
    # Degraded inputs should not stop the next speech file.
    items.insert(3, ("no-sound.mp4", media["video-only"]))
    items.insert(5, ("broken.wav", b"broken media"))
    items.insert(8, ("silent.wav", media["silence"]))
    items.append(items[0])
    started = time.monotonic()
    reply = send(items)
    assert reply.status_code == 202, (reply.status_code, reply.text[:200])
    batch = reply.json()
    queue = "/api/batches/" + batch["id"]
    assert client.delete(queue).status_code == 409
    ids = [job["id"] for job in batch["jobs"]]
    assert len(set(ids)) == len(items) == len(ids)
    assert [job["original_name"] for job in batch["jobs"]] == [name for name, _ in items]
    pending = set(ids)
    saved = set()
    errors = []
    while pending and time.monotonic() - started < 480:
        rows = client.get(queue).json()["jobs"]
        for item, (name, body) in zip(rows, items, strict=True):
            job_id = item["id"]
            if job_id not in pending or item["status"] not in TERMINAL:
                continue
            pending.remove(job_id)
            url = "/api/jobs/" + job_id
            job = client.get(url).json()
            state = job["status"]
            text = job.get("transcript", "").strip()
            print(name, state, job.get("duration_seconds"), "seconds,", len(text), "characters", flush=True)
            if name in {"no-sound.mp4", "broken.wav"}:
                if text or job.get("history_saved_at") or state not in {"failed", "interrupted"}:
                    errors.append((name, state, "invalid media"))
                continue
            if name == "silent.wav":
                if text or job.get("history_saved_at"):
                    errors.append((name, state, "unexpected text on silence"))
                continue
            if state != "completed" or not text or not job.get("history_saved_at"):
                errors.append((name, state, job.get("error")))
                continue
            saved.add(job_id)
            assert job["file_size"] == len(body)
            assert client.get(url + "/media").content == body
            block = client.get(url + "/media", headers={"Range": "bytes=7-41"})
            assert block.status_code == 206 and block.content == body[7:42]
            assert block.headers["Content-Range"] == f"bytes 7-41/{len(body)}"
            assert client.get(url + "/media", headers={"Range": f"bytes={len(body)}-"}).status_code == 416
            assert client.get(url + "/download/md").content.decode().strip()
        if pending:
            time.sleep(.25)
    assert not pending and not errors, (len(pending), errors)
    assert len(saved) == len(CASES) + 1
    assert {item["id"] for item in client.get("/api/history").json()} == before | saved
    assert client.delete(queue).status_code == 204
    assert client.get(queue).status_code == 404
    for job_id in sorted(saved):
        route = "/api/jobs/" + job_id
        assert client.get(route + "/media").status_code == 404
        assert client.get(route + "/download/md").content.decode().strip()
        assert client.delete(route).status_code == 204
        assert client.get(route).status_code == 404
    assert before == {item["id"] for item in client.get("/api/history").json()}
    print(f"16 media types, mixed queue, duplicate, errors, byte ranges and history OK ({time.monotonic()-started:.1f}s)",
          flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--program", type=Path, required=True)
    parser.add_argument("--profile", type=Path, required=True)
    parser.add_argument("--sample", type=Path, required=True)
    args = parser.parse_args()
    args.profile.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from windows_product_smoke import launch, stop
    program = args.program.resolve()
    client, _ = launch(program, args.profile.resolve(), program / "models")
    try:
        check_media(client, args.sample.resolve())
    finally:
        stop(client)
