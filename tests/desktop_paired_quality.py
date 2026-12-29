"""Paired CPU accuracy checks for the installed desktop on disposable Unix machines.

The first 96 PSRB recordings are covered by the multilingual comparison. This
workflow uses the remaining 248 recordings in two groups. Each group uses
the same files and ordering across platforms. The reference and media hashes
are checked before the first inference. No audio or text is stored in this tree
or in the returned counts. https://huggingface.co/datasets/PartAI/PSRB
"""
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import unicodedata

import httpx

from desktop_models import (
    ACTIVE, GOYA, PERSIAN, GIVIA, NAVA, RASA, SHIVA, RIZEH, V5,
    wait_for, request, prepare,
)

SOURCE = "9e98ac4b963328c7fc2bb72ac93a12b89df76136"
PSRB = "626745e790667d6cbf70bdb10a260d3af90ed2d2"
SHARDS = {
    "b": (96, 216, 2651, "c7f0d1f13f3887f7bddb18ec34dbe5fd77eb72f3c582ffe1ab27d2e9b91ce04c"),
    "c": (216, 344, 3049, "034af19ca0056efbc3cb7fab7e1da8b50da7b88d7d223bac4b36347ce15c79bb"),
}
SHARD = os.environ["SHARD"]
BEGIN, END, WORDS, DIGEST = SHARDS[SHARD]
ORDER = (
    241, 39, 46, 80, 265, 289, 68, 223, 21, 269, 272, 30, 162, 55, 28, 15,
    124, 238, 308, 75, 213, 151, 99, 198, 53, 172, 232, 10, 63, 255, 203, 230,
    27, 225, 286, 140, 188, 325, 67, 333, 197, 5, 106, 247, 206, 158, 173, 187,
    91, 175, 202, 93, 136, 157, 76, 147, 177, 254, 181, 134, 276, 127, 105, 37,
    56, 306, 120, 179, 182, 294, 20, 143, 270, 317, 111, 344, 322, 296, 216, 123,
    16, 164, 186, 328, 204, 168, 235, 297, 119, 88, 279, 329, 268, 135, 323, 275,
    139, 304, 222, 169, 108, 336, 72, 338, 102, 161, 18, 152, 8, 251, 301, 239,
    340, 312, 149, 219, 22, 288, 305, 36, 43, 50, 195, 287, 78, 319, 29, 19,
    89, 226, 74, 49, 85, 14, 210, 100, 191, 313, 253, 114, 320, 138, 196, 84,
    155, 339, 160, 220, 282, 145, 25, 40, 277, 45, 118, 233, 12, 307, 227, 229,
    79, 330, 126, 1, 163, 66, 295, 215, 342, 267, 24, 242, 4, 23, 264, 291,
    98, 285, 3, 150, 266, 83, 62, 183, 90, 257, 7, 207, 302, 310, 112, 61,
    48, 231, 54, 31, 237, 137, 117, 96, 130, 42, 337, 144, 94, 283, 47, 170,
    244, 171, 201, 190, 259, 11, 300, 113, 334, 214, 258, 249, 69, 243, 132, 131,
    125, 178, 97, 293, 245, 116, 165, 92, 315, 327, 121, 311, 156, 260, 280, 261,
    35, 73, 343, 129, 273, 332, 335, 184, 9, 58, 341, 87, 176, 65, 60, 133,
    6, 180, 326, 38, 221, 217, 146, 200, 34, 51, 212, 174, 228, 13, 240, 263,
    153, 59, 185, 26, 166, 110, 101, 236, 271, 141, 284, 303, 33, 77, 194, 189,
    82, 252, 281, 95, 2, 70, 324, 81, 142, 57, 148, 122, 224, 208, 86, 167,
    278, 192, 211, 298, 64, 154, 115, 321, 248, 309, 41, 246, 290, 218, 250, 193,
    331, 52, 316, 299, 159, 234, 209, 104, 256, 205, 44, 32, 318, 103, 274, 292,
    17, 71, 314, 109, 262, 107, 199, 128,
)
assert set(ORDER) == set(range(1, 345)) and len(ORDER) == 344
NUMBERS = ORDER[BEGIN:END]
assert len(NUMBERS) % 8 == 0
PINS = {"psrb": DIGEST}
FOLD = str.maketrans(
    'يىكأإٱۀة٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹',
    'ییکاااهه01234567890123456789',
)


def normalize(text):
    text = unicodedata.normalize('NFKC', text).casefold().translate(FOLD)
    text = text.replace('\u200c', ' ').replace('ـ', '')
    pieces = []
    for character in text:
        category = unicodedata.category(character)
        if category[0] in 'LN':
            pieces.append(character)
        elif category[0] != 'M' and category != 'Cf':
            pieces.append(' ')
    return ''.join(pieces).split()


def edit_distance(reference, hypothesis):
    row = list(range(len(hypothesis) + 1))
    for i, expected in enumerate(reference, start=1):
        previous, row = row, [i]
        for j, actual in enumerate(hypothesis, start=1):
            row.append(min(row[-1] + 1, previous[j] + 1, previous[j - 1] + (expected != actual)))
    return row[-1]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def digest(values):
    return sha(json.dumps(values, ensure_ascii=True, separators=(",", ":")).encode("ascii"))


def fetch(function):
    for attempt in range(5):
        try:
            return function()
        except (httpx.HTTPError, EOFError) as err:
            print("Public sample fetch", type(err).__name__, attempt + 1, flush=True)
            if attempt == 4:
                break
            if isinstance(err, httpx.HTTPStatusError) and err.response.status_code == 429:
                delay = err.response.headers.get("retry-after", "")
                time.sleep(min(int(delay), 300) if delay.isdigit() else 70)
            else:
                time.sleep(2**attempt)
    raise RuntimeError("Public speech source temporarily unavailable")


def persian(client):
    url = f"https://huggingface.co/datasets/PartAI/PSRB/resolve/{PSRB}/"
    raw = fetch(lambda: client.get(url + "Labels.csv").raise_for_status().content)
    assert sha(raw) == "eedcf595a500fa5c928c650b15ae2cbf3b6d38393542a38519e38ef7d99f0ebd"
    refs = {r["audio_path"]: r for r in csv.DictReader(io.StringIO(raw.decode("utf-8-sig")))}
    assert len(refs) == 344 and len(set(NUMBERS)) == END - BEGIN
    rows, review = [], []
    for n in NUMBERS:
        name = f"Files/audio_{n}.wav"
        data = fetch(lambda: client.get(url + name).raise_for_status().content)
        assert 44 < len(data) < 32 * 1024**2 and data[:4] == b"RIFF" and data[8:12] == b"WAVE"
        # This revision stores the reference text under audio_duration.
        review.append((n, sha(data)))
        rows.append((data, normalize(refs[name]["audio_duration"])))
    assert digest(review) == PINS["psrb"]
    assert sum(len(ref) for _, ref in rows) == WORDS
    print("Verified", len(NUMBERS), "paired PSRB recordings and reference labels", flush=True)
    return rows


def check_jobs(client, records, samples, model, package):
    title = f"psrb/{package}/file"
    errors = []
    print("Begin", title, len(samples), flush=True)
    for offset in range(0, len(samples), 8):
        items = samples[offset:offset+8]
        assert len(items) == 8
        files = [("files", (f"نمونه {BEGIN+offset+i}.wav", data, "audio/wav"))
                 for i, (data, _) in enumerate(items)]
        reply = request(client, "POST", "/api/batches", data={"model": model, "language": "fa"}, files=files)
        assert reply.status_code == 202
        ids = [r["id"] for r in reply.json()["jobs"]]
        for (original, ref), uid in zip(items, ids, strict=True):
            uri = "/api/jobs/" + uid

            def done():
                item = request(client, "GET", uri).json()
                return item if item["status"] not in ACTIVE else None

            job = wait_for(done, 600)
            assert uid not in records
            assert job["status"] == "completed" and job["progress"] == 100
            assert job["inference_package"] == package and job["inference_device"] == "cpu"
            assert job["detected_language"] == job["requested_language"] == "fa"
            assert job["requested_model"] == model
            media = request(client, "GET", uri + "/media").content
            assert media == original
            hyp = normalize(job["transcript"])
            saved = bool(job.get("history_saved_at"))
            assert saved or not job["transcript"].strip()
            records[uid] = (saved, sha(media), sha(job["transcript"].encode("utf-8")))
            a, b = "".join(ref), "".join(hyp)
            assert ref and a
            recovered = any(seg.get("stream_recovered") for seg in job.get("segments", []))
            assert not recovered or hyp
            errors.append([len(ref), len(a), edit_distance(ref, hyp), edit_distance(a, b),
                           int(not hyp), int(recovered)])
        if len(errors) % 24 == 0:
            print("Checked", title, len(errors), "of", len(samples), flush=True)
    assert len(errors) == len(samples)
    summary = [sum(col) for col in zip(*errors, strict=True)]
    print("PASS", title, len(samples), "WER", round(summary[2] * 100 / summary[0], 2), "CER",
          round(summary[3] * 100 / summary[1], 2), "empty", summary[4], "recovery", summary[5], flush=True)
    return title, errors


def shutdown(proc, client):
    try:
        request(client, "POST", "/api/exit", json={"confirmed": True})
        assert proc.wait(timeout=60) == 0
    finally:
        client.close()


def start(command, env, profile):
    endpoint = profile / "endpoint"
    assert not endpoint.exists()
    proc = subprocess.Popen(command, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)

    def ready():
        assert proc.poll() is None, "launcher stopped"
        if endpoint.is_file():
            lines = endpoint.read_text("ascii").splitlines()
            if len(lines) == 2:
                return lines

    address, token = wait_for(ready, 90)
    assert re.fullmatch(r"http://127\.0\.0\.1:\d{1,5}", address)
    assert re.fullmatch(r"[a-f0-9]{64}", token)
    assert profile.stat().st_mode & 0o777 == 0o700 and endpoint.stat().st_mode & 0o777 == 0o600
    client = httpx.Client(base_url=address, trust_env=False, follow_redirects=True, timeout=90)
    request(client, "GET", "/open", params={"key": token})
    assert request(client, "GET", "/api/system").json()["version"] == "3.0.0"
    return proc, client


def run():
    assert sys.platform in ("darwin", "linux")
    assert os.getenv("RUNNER_ENVIRONMENT") == "github-hosted" and os.getenv("GITHUB_ACTIONS") == "true"
    assert os.getenv("GITHUB_REPOSITORY") == "Ali-Tafakkor/AvaNevis"
    assert os.getenv("GITHUB_REF", "").startswith("refs/heads/qa/desktop-quality-3.0.0")
    root = Path(__file__).resolve().parents[1]
    assert subprocess.check_output(["git", "rev-parse", "HEAD^"], cwd=root).decode().strip() == SOURCE
    base = Path(os.environ["RUNNER_TEMP"]).resolve()
    home = base / "آزمون گفتار"
    assert home.resolve() == home and not home.exists()
    home.mkdir()
    profile = home / "avanevis-pilot"
    mac = sys.platform == "darwin"
    if mac:
        sys.path.insert(0, str(root / "packaging"))
        from macos.build import copy_test_app
        folder = home / "Applications"
        folder.mkdir()
        bundle = folder / "AvaNevis Pilot.app"
        copy_test_app(base / "release" / os.environ["PACKAGE"], bundle)
        command = [str(bundle / "Contents/MacOS/AvaNevis"), "--no-browser", "--profile", str(profile)]
    else:
        command = ["avanevis-pilot", "--no-browser"]
    env = dict(os.environ, HOME=str(home), XDG_DATA_HOME=str(home))
    env.pop("WHISPER_PRODUCT_HOME", None)
    with httpx.Client(timeout=70, follow_redirects=True, trust_env=False) as service:
        samples = persian(service)
    result = {"source": SOURCE, "sha256": os.environ["VERIFIED"], "pins": PINS,
              "shard": SHARD, "start": BEGIN, "stop": END,
              "fields": ["words", "chars", "we", "ce", "empty", "recovered"], "tests": {}}
    target = base / "counts.json"
    assert not target.exists() and target.resolve() == target
    proc, client = start(command, env, profile)
    records = {}
    packages = [GOYA, PERSIAN, SHIVA] + ([RIZEH] if mac else []) + [RASA, GIVIA, V5, NAVA]
    try:
        for package in packages:
            prepare(client, package)
            model = {PERSIAN: GOYA, RIZEH: SHIVA, V5: GIVIA}.get(package, package)
            if package in (GOYA, PERSIAN):
                request(client, "PUT", "/api/goya/base", json={"base": package})
            title, scores = check_jobs(client, records, samples, model, package)
            assert title not in result["tests"]
            result["tests"][title] = scores
            target.write_text(json.dumps(result), encoding="utf-8")
        expected = len(packages) * (END - BEGIN)
        assert sum(len(items) for items in result["tests"].values()) == len(records) == expected
        history = {key for key, (saved, _, _) in records.items() if saved}
        assert {item["id"] for item in request(client, "GET", "/api/history").json()} == history
    finally:
        shutdown(proc, client)
    proc, client = start(command, env, profile)
    try:
        assert {item["id"] for item in request(client, "GET", "/api/history").json()} == history
        for key, (_, media, text) in records.items():
            uri = "/api/jobs/" + key
            row = request(client, "GET", uri).json()
            assert sha(row["transcript"].encode("utf-8")) == text
            assert sha(request(client, "GET", uri + "/media").content) == media
        result.update(history=len(history), reopened=len(records))
        target.write_text(json.dumps(result), encoding="utf-8")
        print("PASS reopened", len(records), "results and exact media and text", flush=True)
    finally:
        shutdown(proc, client)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run with assertions enabled")
    try:
        run()
    except Exception as exc:
        # Keep launch URLs, reference text and hypotheses out of the workflow log.
        import traceback
        for frame in traceback.extract_tb(exc.__traceback__):
            print(Path(frame.filename).name, frame.lineno, frame.name, flush=True)
        print("Failure in paired checks", type(exc).__name__)
        sys.exit(1)
