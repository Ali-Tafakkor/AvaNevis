"""Installed application checks for all desktop speech packages and live paths.

Use a disposable installation and profile. Supply only generated WAVs or samples
collected for testing, in mono signed 16-bit PCM at 16 kHz. Nothing is reported.
"""
import argparse
from io import BytesIO
from pathlib import Path
import re
import sys
import time
import wave
import zipfile

GOYA = "tinyasr-en-fa"
PERSIAN = "tinyasr-fa"
ARABIC = "tinyasr-ar"
SHIVA = "shenava-koochik"
RIZEH = "shenava-rizeh-v1.6"
GIVIA = "givia-persian-turbo"
V5 = "givia-v5"
NAVA = "nava-ct2"
RASA = "lombalo"
SUITES = ("gooya", "persian", "arabic", "shiva", "rizeh", "rasa", "givia", "v5", "nava")
PACKAGES = dict(zip(SUITES, (GOYA, PERSIAN, ARABIC, SHIVA, RIZEH, RASA, GIVIA, V5, NAVA), strict=True))
ACTIVE = {"queued", "loading_model", "transcribing"}


def wait_for(check, seconds=180):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if result := check():
            return result
        time.sleep(.15)
    raise RuntimeError("Timed out waiting for installed product")


def request(client, method, uri, **kwargs):
    r = client.request(method, uri, **kwargs)
    if not r.is_success:
        raise AssertionError((method, uri, r.status_code))
    return r


def prepare(client, key):
    source = "online" if key in (GOYA, PERSIAN, ARABIC, RASA) else "github"
    started = time.monotonic()
    request(client, "POST", "/api/setup", params={"key": key, "source": source})

    def installed():
        status = request(client, "GET", "/api/setup").json()
        return status if status["state"] != "working" else None

    for attempt in range(3):
        state = wait_for(installed, 1200)
        if state["state"] == "ready":
            print(key, "installed and load-tested in", round(time.monotonic() - started, 2), "s", flush=True)
            return
        if not state.get("retryable") or attempt == 2:
            raise AssertionError((key, state["state"], state["message"]))
        time.sleep(3 * (attempt + 1))
        request(client, "POST", "/api/setup/control", params={"key": key, "action": "resume"})


def pcm(data):
    with wave.open(BytesIO(data), "rb") as frames:
        assert (frames.getnchannels(), frames.getsampwidth(), frames.getframerate()) == (1, 2, 16000)
        return frames.readframes(frames.getnframes())


def submit_live(client, model, language, data):
    audio = pcm(data)
    selection = {"model": model, "language": language}
    start = request(client, "POST", "/api/live", json=selection).json()
    route = "/api/live/" + start["id"]
    headers = {"Content-Type": "application/octet-stream"}
    assert client.post("/api/live", json=selection).status_code == 409
    assert client.put(route + "/chunks/0", content=b"x", headers=headers).status_code == 400
    assert client.put(route + "/chunks/2", content=b"xx", headers=headers).status_code == 409
    width = round(32000 * start["packet_seconds"])
    for index, offset in enumerate(range(0, len(audio), width)):
        packet = audio[offset:offset+width]
        def put():
            r = client.put(route + f"/chunks/{index}", content=packet, headers=headers)
            if r.status_code in (409, 429):
                status = request(client, "GET", route).json()
                assert status["status"] in ACTIVE, status["status"]
                return False
            assert r.status_code == 204, r.status_code
            return True
        wait_for(put, 90)
        if not index:
            assert put()  # A repeated first packet must not duplicate recorded speech.
    state = request(client, "GET", route).json()
    assert abs(state["recorded_seconds"] - len(audio) / 32000) < .001
    request(client, "POST", route + "/finish")
    request(client, "POST", route + "/finish")
    return start["id"]


def verify_case(client, model, data, language, live, package, *, silence=False):
    started = time.monotonic()
    if live:
        key = submit_live(client, model, language, data)
    else:
        body = {"model": model, "language": language}
        reply = request(client, "POST", "/api/batches", data=body, files={"files": ("نمونه.wav", data, "audio/wav")})
        key = reply.json()["jobs"][0]["id"]
    route = "/api/jobs/" + key

    def finished():
        job = request(client, "GET", route).json()
        return job if job["status"] not in ACTIVE else None

    job = wait_for(finished)
    elapsed = time.monotonic() - started
    text = job.get("transcript", "").strip()
    print(package, language, "live" if live else "file", job["status"], job["model_label"],
          job.get("inference_backend"), job.get("inference_device"), len(text), "characters",
          job.get("duration_seconds"), "s audio,", round(elapsed, 2), "s elapsed", flush=True)
    assert job["status"] == "completed", (job["status"], job.get("error"))
    assert job["duration_seconds"] > 0
    assert job["detected_language"] == language and job["requested_model"] == model
    assert job["inference_package"] == package
    recovered = any(part.get("stream_recovered") for part in job["segments"])
    if recovered:
        assert not live and not silence and text
        print("Recovered missing file speech using final streaming words", language, flush=True)
    if silence:
        assert not text and not recovered
        # A silent result should keep reproducible audio. Live recordings
        # remain in history even without text. Files enter it on first edit.
        assert bool(job["history_saved_at"]) == live
        assert any(row["id"] == key for row in request(client, "GET", "/api/history").json()) == live
        edit = {"text": "ویرایش دستی پس از تشخیص ندادن گفتار", "revision": job.get("edit_revision", 0)}
        saved = request(client, "PUT", route + "/transcript", json=edit).json()
        assert saved["history_saved_at"]
        assert request(client, "GET", route).json()["transcript"] == edit["text"]
    else:
        assert job["history_saved_at"]
        assert re.search(r"[a-zA-Z]{2}" if language == "en" else r"[\u0621-\u064a\u067e-\u06cc]{2}", text)
    if model == GOYA:
        assert job["goya_package"] == package
    if model == GIVIA:
        assert ("v5" in job["model_label"]) == (package == V5)
    if live:
        assert job["inference_device"] == "cpu"
        recorded = request(client, "GET", route + "/media").content
        assert pcm(recorded) == pcm(data)
    else:
        assert request(client, "GET", route + "/media").content == data
    title = f"آزمون {language} {package} " + ("زنده" if live else "فایل")
    if silence:
        title += " سکوت"
    request(client, "PUT", f"/api/history/{key}/title", json={"title": title})
    for extension in ("md", "docx", "pdf"):
        result = request(client, "GET", f"{route}/download/{extension}")
        assert "attachment" in result.headers["content-disposition"]
        if extension == "md":
            assert result.content.decode().strip()
        elif extension == "pdf":
            assert result.content.startswith(b"%PDF-") and b"%%EOF" in result.content[-100:]
        else:
            with zipfile.ZipFile(BytesIO(result.content)) as doc:
                assert doc.testzip() is None and "word/document.xml" in doc.namelist()
    return key, title


def check_models(client, samples, suites, *, download=()):
    history = {}
    for case in suites:
        package = PACKAGES[case]
        if case in download:
            prepare(client, package)
        model = {PERSIAN: GOYA, ARABIC: GOYA, RIZEH: SHIVA, V5: GIVIA}.get(package, package)
        if package in (GOYA, PERSIAN):
            request(client, "PUT", "/api/goya/base", json={"base": package})
        info = request(client, "GET", "/api/system").json()
        catalog = {item["key"]: item for item in info["models"]}
        assert catalog[model]["available"], package
        if model in (GIVIA, SHIVA):
            assert bool(catalog[model].get("package_ready")) == (package in (V5, RIZEH))
        for language in ("fa", "en") if package == GOYA else ("ar",) if package == ARABIC else ("fa",):
            data = (samples / f"{language}.wav").read_bytes()
            for live in (False, True) if model in (GOYA, SHIVA) else (False,):
                key, title = verify_case(client, model, data, language, live, package)
                assert key not in history
                history[key] = title
                challenge = samples / f"{language}-espeak.wav"
                if language in ("en", "ar") and challenge.is_file():
                    key, title = verify_case(client, model, challenge.read_bytes(), language, live, package)
                    assert key not in history
                    history[key] = title
                if package == GOYA and language == "fa":
                    buffer = BytesIO()
                    with wave.open(buffer, "wb") as silent:
                        silent.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
                        silent.writeframes(bytes(64000))
                    key, title = verify_case(client, model, buffer.getvalue(), language, live, package, silence=True)
                    assert key not in history
                    history[key] = title
    rows = request(client, "GET", "/api/history").json()
    assert {row["id"]: row["title"] for row in rows if row["id"] in history} == history
    print(len(history), "independent model results retained with names and three export types each.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--program", type=Path, required=True)
    parser.add_argument("--profile", type=Path, required=True)
    parser.add_argument("--samples", type=Path, required=True)
    parser.add_argument("--cases", nargs="+", choices=SUITES, default=SUITES)
    parser.add_argument("--download", nargs="+", choices=SUITES, default=())
    args = parser.parse_args()
    args.profile.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from windows_product_smoke import launch, stop
    program = args.program.resolve()
    client, _ = launch(program, args.profile.resolve(), program / "models")
    try:
        check_models(client, args.samples.resolve(), args.cases, download=args.download)
    finally:
        try:
            stop(client)
        except Exception:
            client.post("/api/exit", json={"confirmed": True})
            client.close()
            raise
