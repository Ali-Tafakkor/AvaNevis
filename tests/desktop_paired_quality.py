"""Paired CPU accuracy checks for the installed desktop on disposable Unix machines.

The dataset revisions are pinned. The runners obtain public evaluation speech
directly from PartAI/PSRB and google/fleurs (CC BY 4.0). No recordings, texts,
access material or profile data are included in the repository or results.
https://huggingface.co/datasets/PartAI/PSRB
https://huggingface.co/datasets/google/fleurs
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
import tarfile
import time
import unicodedata
import wave

import httpx
import av
import numpy as np

from desktop_models import (
    ACTIVE, GOYA, PERSIAN, ARABIC, GIVIA, NAVA, RASA, SHIVA, RIZEH, V5,
    wait_for, request, prepare, pcm, submit_live,
)

SOURCE = "b5fe937d3805a062314ab208c8b8286bf915b81b"
PSRB = "626745e790667d6cbf70bdb10a260d3af90ed2d2"
FLEURS = "70bb2e84b976b7e960aa89f1c648e09c59f894dd"
NUMBERS = (
    241, 39, 46, 80, 265, 289, 68, 223, 21, 269, 272, 30, 162, 55, 28, 15,
    124, 238, 308, 75, 213, 151, 99, 198, 53, 172, 232, 10, 63, 255, 203, 230,
    27, 225, 286, 140, 188, 325, 67, 333, 197, 5, 106, 247, 206, 158, 173, 187,
    91, 175, 202, 93, 136, 157, 76, 147, 177, 254, 181, 134, 276, 127, 105, 37,
    56, 306, 120, 179, 182, 294, 20, 143, 270, 317, 111, 344, 322, 296, 216, 123,
    16, 164, 186, 328, 204, 168, 235, 297, 119, 88, 279, 329, 268, 135, 323, 275,
)
PINS = {
    "psrb": "1a945081dac59a21a0c775dedaa8236a5112c9234b5567af6b6e4a12da5538cb",
    "fa_ir": "6629cd5cd1b365fedceeade32941198e5641ad66b99cdb5162b2d40a0d139518",
    "en_us": "a2167be84cd4ec19929419a172d3c463d856a7917032c17748b37df7e0f3c362",
    "ar_eg": "72684413149e788686c2ef653331fc2ca2a1b652e82fe8d15273db08de83c635",
}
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


def tokens(text, lang):
    if lang == "fa":
        return normalize(text)
    text = unicodedata.normalize("NFKC", text).casefold().replace("ـ", "")
    if lang == "ar":
        text = text.translate(str.maketrans("آأإٱىی", "اااايي"))
    chars = []
    for char in text:
        category = unicodedata.category(char)
        if category[0] == "L":
            chars.append(char)
        elif char.isdecimal():
            chars.append(str(unicodedata.decimal(char)))
        elif category[0] == "M" or category == "Cf" or char in "’'":
            continue
        else:
            chars.append(" ")
    return "".join(chars).split()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def digest(values):
    return sha(json.dumps(values, ensure_ascii=True, separators=(",", ":")).encode("ascii"))


class Reader:
    def __init__(self, chunks):
        self.chunks, self.rest, self.received = chunks, b"", 0

    def read(self, n):
        assert 0 <= n < 4 * 1024**2
        while len(self.rest) < n:
            block = next(self.chunks, None)
            if not block:
                break
            self.received += len(block)
            assert self.received < 50 * 1024**2
            self.rest += block
        out, self.rest = self.rest[:n], self.rest[n:]
        return out


def convert(raw):
    # These pinned FLEURS inputs are single-channel IEEE 754 float32 at 16 kHz.
    # Round ties to even explicitly so that SIMD backends see the same PCM.
    import struct
    assert raw[:4] == b"RIFF" and raw[8:16] == b"WAVEfmt "
    assert struct.unpack_from("<IHHIIHHH", raw, 16) == (18, 3, 1, 16000, 64000, 4, 32, 0)
    assert raw[38:42] == b"fact" and raw[50:54] == b"data"
    assert struct.unpack_from("<I", raw, 54)[0] == len(raw) - 58
    out = bytearray((len(raw) - 58) // 2)
    for i, (n,) in enumerate(struct.iter_unpack("<f", memoryview(raw)[58:])):
        sample = max(-32768, min(32767, round(n * 32768)))
        struct.pack_into("<h", out, i * 2, sample)
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setparams((1, 2, 16000, 0, "NONE", "NONE"))
        w.writeframes(out)
    data = buf.getvalue()
    assert out and pcm(data) == out
    return data


def fetch(function):
    for attempt in range(5):
        try:
            return function()
        except (httpx.HTTPError, tarfile.ReadError, EOFError) as err:
            print("Public sample fetch", type(err).__name__, attempt + 1, flush=True)
            if attempt == 4:
                break
            if isinstance(err, httpx.HTTPStatusError) and err.response.status_code == 429:
                delay = err.response.headers.get("retry-after", "")
                time.sleep(min(int(delay), 300) if delay.isdigit() else 70)
            else:
                time.sleep(2**attempt)
    raise RuntimeError("Public speech source temporarily unavailable")


def compare_decoder(data, raw):
    # Compare only the pre-test conversion, outside the installed application.
    with av.open(io.BytesIO(raw)) as media:
        resampler = av.AudioResampler(format="s16", layout="mono", rate=16000)
        frames = []
        for frame in media.decode(audio=0):
            frames.extend(resampler.resample(frame))
        frames.extend(resampler.resample(None))
        waveforms = np.concatenate([f.to_ndarray().reshape(-1) for f in frames]).astype(np.int32)
    reference = np.frombuffer(pcm(data), dtype="<i2").astype(np.int32)
    assert waveforms.shape == reference.shape
    delta = np.abs(waveforms - reference)
    return int(np.count_nonzero(delta)), int(delta.size), int(np.max(delta))


def multilingual(client, locale):
    differences = []
    assert locale in ("ar_eg", "fa_ir", "en_us")
    url = f"https://huggingface.co/datasets/google/fleurs/resolve/{FLEURS}/data/{locale}/"
    labels = client.get(url + "test.tsv").raise_for_status().text
    by_name = {}
    for line in labels.splitlines():
        fields = line.split("\t")
        assert len(fields) == 7 and re.fullmatch(r"\d+\.wav", fields[1])
        by_name[fields[1]] = fields
    limit = 24 // len({r[-1].strip().upper() for r in by_name.values()})
    counts, seen, review, rows = dict(MALE=0, FEMALE=0), set(), [], []
    with client.stream("GET", url + "audio/test.tar.gz", headers={"Accept-Encoding": "identity"}) as response:
        response.raise_for_status()
        reader = Reader(response.iter_bytes(256 * 1024))
        with tarfile.open(fileobj=reader, mode="r|gz") as archive:
            for item in archive:
                name = item.name.rsplit("/", 1)[-1]
                if not item.isfile() or name not in by_name:
                    continue
                prompt, _, _, label, _, _, gender = by_name[name]
                gender = gender.strip().upper()
                if prompt in seen or counts[gender] >= limit:
                    continue
                assert 0 < item.size < 10 * 1024**2
                raw = archive.extractfile(item).read()
                data = convert(raw)
                differences.append(compare_decoder(data, raw))
                review.append((name, sha(raw), sha(pcm(data)), label))
                rows.append((data, tokens(label, locale[:2])))
                counts[gender] += 1
                seen.add(prompt)
                if len(rows) == 24:
                    break
    print("Preflight PCM", av.__version__, locale, sum(r[0] for r in differences), "changed of",
          sum(r[1] for r in differences), "largest absolute difference", max(r[2] for r in differences), flush=True)
    assert len(rows) == 24 and digest(review) == PINS[locale], locale
    print("Verified", locale, "24 pinned recordings, PCM and reference labels", flush=True)
    return rows


def persian(client):
    url = f"https://huggingface.co/datasets/PartAI/PSRB/resolve/{PSRB}/"
    raw = fetch(lambda: client.get(url + "Labels.csv").raise_for_status().content)
    assert sha(raw) == "eedcf595a500fa5c928c650b15ae2cbf3b6d38393542a38519e38ef7d99f0ebd"
    refs = {r["audio_path"]: r for r in csv.DictReader(io.StringIO(raw.decode("utf-8-sig")))}
    assert len(refs) == 344 and len(set(NUMBERS)) == 96
    rows, review = [], []
    for n in NUMBERS:
        name = f"Files/audio_{n}.wav"
        data = fetch(lambda: client.get(url + name).raise_for_status().content)
        assert 44 < len(data) < 32 * 1024**2 and data[:4] == b"RIFF" and data[8:12] == b"WAVE"
        # This revision stores the reference text under audio_duration.
        review.append((n, sha(data)))
        rows.append((data, normalize(refs[name]["audio_duration"])))
    assert digest(review) == PINS["psrb"]
    assert sum(len(ref) for _, ref in rows) == 2163
    print("Verified 96 paired PSRB clips and reference labels", flush=True)
    return rows


def check_jobs(client, records, samples, corpus, model, package, live):
    lang = "fa" if corpus == "psrb" else corpus[:2]
    title = f"{corpus}/{package}/" + ("live" if live else "file")
    errors = []
    print("Begin", title, len(samples), flush=True)
    offset = 0
    while offset < len(samples):
        # Match the Windows run, including the first 24 single-file queues.
        width = 8 if corpus == "psrb" and offset >= 24 else 1
        items = samples[offset:offset+width]
        if live:
            ids = [submit_live(client, model, lang, items[0][0])]
        else:
            files = [("files", (f"نمونه {offset+i}.wav", data, "audio/wav"))
                     for i, (data, _) in enumerate(items)]
            reply = request(client, "POST", "/api/batches", data={"model": model, "language": lang}, files=files)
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
            assert job["detected_language"] == job["requested_language"] == lang
            assert job["requested_model"] == model
            media = request(client, "GET", uri + "/media").content
            if corpus == "psrb":
                assert media == original
            else:
                assert pcm(media) == pcm(original)
                assert abs(job["duration_seconds"] - len(pcm(original)) / 32000) < .005
            hyp = tokens(job["transcript"], lang)
            saved = bool(job.get("history_saved_at"))
            assert saved or (not live and not job["transcript"].strip())
            records[uid] = (saved, sha(media), sha(job["transcript"].encode("utf-8")))
            a, b = "".join(ref), "".join(hyp)
            assert ref and a
            recovered = any(seg.get("stream_recovered") for seg in job.get("segments", []))
            assert not recovered or (not live and hyp)
            errors.append([len(ref), len(a), edit_distance(ref, hyp), edit_distance(a, b),
                           int(not hyp), int(recovered)])
        offset += width
        if offset % 24 == 0:
            print("Checked", title, offset, "of", len(samples), flush=True)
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
        samples = {locale: fetch(lambda: multilingual(service, locale)) for locale in ("fa_ir", "en_us", "ar_eg")}
        samples["psrb"] = persian(service)
    result = {"source": SOURCE, "sha256": os.environ["VERIFIED"], "pins": PINS,
              "fields": ["words", "chars", "we", "ce", "empty", "recovered"], "tests": {}}
    target = base / "counts.json"
    assert not target.exists() and target.resolve() == target
    proc, client = start(command, env, profile)
    records = {}
    packages = [GOYA, PERSIAN, ARABIC, SHIVA] + ([RIZEH] if mac else []) + [RASA, GIVIA, V5, NAVA]
    try:
        for package in packages:
            prepare(client, package)
            model = {PERSIAN: GOYA, ARABIC: GOYA, RIZEH: SHIVA, V5: GIVIA}.get(package, package)
            if package in (GOYA, PERSIAN):
                request(client, "PUT", "/api/goya/base", json={"base": package})
            suites = [(key, mode) for key in {GOYA: ["fa_ir", "en_us"], PERSIAN: ["fa_ir"],
                                              ARABIC: ["ar_eg"]}.get(package, []) for mode in (False, True)]
            if package != ARABIC:
                suites.append(("psrb", False))
            for corpus, live in suites:
                title, scores = check_jobs(client, records, samples[corpus], corpus, model, package, live)
                assert title not in result["tests"]
                result["tests"][title] = scores
                target.write_text(json.dumps(result), encoding="utf-8")
        expected = 960 if mac else 864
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
