"""Transcribe both sides of a damaged AAC packet using an isolated Windows pilot."""
from pathlib import Path
import argparse
import sys

import av

sys.path.insert(0, str(Path(__file__).resolve().parent))
from windows_product_smoke import launch, stop
from desktop_checkpoint_smoke import submit, terminal


def damage(sample, target):
    resampler = av.AudioResampler(format="fltp", layout="mono", rate=16000)
    with av.open(str(sample)) as source, av.open(str(target), "w", format="mp4") as output:
        stream = output.add_stream("aac", rate=16000)
        stream.layout = "mono"
        for frame in source.decode(audio=0):
            for block in resampler.resample(frame):
                for packet in stream.encode(block):
                    output.mux(packet)
        for block in resampler.resample(None):
            for packet in stream.encode(block):
                output.mux(packet)
        for packet in stream.encode(None):
            output.mux(packet)
    with av.open(str(target)) as source:
        packets = [(p.pos, p.size, float(p.pts * p.time_base))
                   for p in source.demux(source.streams.audio[0]) if p.size]
    position, size, seconds = packets[len(packets) // 2]
    with target.open("r+b") as output:
        output.seek(position)
        output.write(bytes(size))
    return seconds


def verify(program, profile, sample):
    profile.mkdir(parents=True, exist_ok=False)
    target = profile / "fixture.m4a"
    seconds = damage(sample, target)
    data = target.read_bytes()
    client, _ = launch(program, profile, program / "models")
    try:
        job = submit(client, target.name, data)
        result = terminal(client, job)
        assert result["status"] == "interrupted" and result["can_retry"], result["status"]
        assert any(part["end"] < seconds for part in result["segments"])
        assert any(part["start"] >= seconds - 0.1 for part in result["segments"])
        assert result["processed_seconds"] > seconds + 2
        assert "بازیابی" in result["error"]
        assert client.get(f"/api/jobs/{job}/media").content == data
        assert any(entry["id"] == job for entry in client.get("/api/history").json())
        print("Recovered speech on both sides. Partial result, retry, history, warning and original file verified.",
              round(seconds, 2), result["processed_seconds"])
    finally:
        stop(client)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("program", "profile", "sample"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    verify(args.program.resolve(), args.profile.resolve(), args.sample.resolve())
