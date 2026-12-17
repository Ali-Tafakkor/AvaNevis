"""Verify an installed Unix desktop Pilot in an isolated profile."""

import argparse
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
import zipfile
from io import BytesIO
from pathlib import Path

import httpx
from playwright.sync_api import sync_playwright


GOOYA = "tinyasr-en-fa"
SHIVA = "shenava-koochik"
DIARIZATION = "nemotron-diarization"


def wait_for(check, seconds=45):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if result := check():
            return result
        time.sleep(0.25)
    raise AssertionError("Operation timed out")


def request(client, method, path, **options):
    response = client.request(method, path, **options)
    if not response.is_success:
        raise AssertionError((method, path, response.status_code, response.text))
    return response


def prepare(client, model, source):
    request(client, "POST", "/api/setup", params={"key": model, "source": source})

    def installed():
        setup = request(client, "GET", "/api/setup").json()
        assert setup["state"] != "error", setup
        return setup["state"] == "ready"

    wait_for(installed, seconds=360)
    print(f"Installed and validated model {model}.", flush=True)


def check_file(client, sample):
    with sample.open("rb") as audio:
        batch = request(client, "POST", "/api/batches", data={"model": GOOYA, "language": "fa", "diarization": "1"},
                        files=[("files", ("آزمون.wav", audio, "audio/wav"))]).json()
    job_url = f"/api/jobs/{batch['jobs'][0]['id']}"

    def converted():
        job = request(client, "GET", job_url).json()
        assert job["status"] not in {"cancelled", "failed", "interrupted"}, job
        speaker_status = (job.get("diarization") or {}).get("status")
        assert speaker_status not in {"failed", "cancelled", "interrupted"}, job
        return job if job["status"] == "completed" and speaker_status == "completed" else None

    job = wait_for(converted, seconds=100)
    assert job["transcript"].strip() and job["inference_device"] == "cpu"
    assert job["inference_backend"] == "native"
    request(client, "PUT", f"/api/history/{job['id']}/title", json={"title": "آزمون"})
    conversation = request(client, "GET", job_url + "/diarization").json()["conversation"]
    assert conversation["rows"] and any(row["text"].strip() for row in conversation["rows"])
    for kind in ("pdf", "md", "docx"):
        variants = [request(client, "GET", job_url + f"/download/{kind}", params={"view": view}).content
                    for view in ("plain", "conversation")]
        assert variants[0] != variants[1]
        for content in variants:
            if kind == "pdf":
                assert content.startswith(b"%PDF")
            elif kind == "md":
                assert content.decode("utf-8").strip()
            else:
                with zipfile.ZipFile(BytesIO(content)) as docx:
                    assert docx.testzip() is None and "word/document.xml" in docx.namelist()
    print("Native Gooya, speaker attribution, history and six distinct exports passed.", flush=True)
    return batch["id"], job["id"]


def check_browser(address, token, sample, client, batch, job, *, mac_app=False):
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(args=[
            "--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream",
            f"--use-file-for-fake-audio-capture={sample}",
        ])
        try:
            page = browser.new_page(permissions=["clipboard-read", "clipboard-write"])
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(f"{address}/open?key={token}")
            assert page.locator("#update-settings").get_attribute("data-platform") == ("macos" if mac_app else "linux")
            assert page.locator("#work-modes").count() == 0
            page.goto(f"{address}/?batch={batch}&job={job}")
            page.locator("#view-conversation").click()
            page.locator("#speaker-rows").wait_for()
            page.locator("#copy-button").click()
            page.get_by_text("متن کپی شد.", exact=True).wait_for()
            copied = page.evaluate("navigator.clipboard.readText()")
            assert copied and all(": " in line for line in copied.splitlines())
            assert page.locator("#plain-downloads").is_visible() and page.locator("#conversation-downloads").is_visible()
            assert page.locator("#delete-batch").evaluate("button => button.classList.contains('glass')")
            assert page.locator("#diarization-package .model-origin a[href^='https://huggingface.co/']").count() == 2
            page.locator("#update-toast-close").evaluate("button => button.click()")
            page.locator("#new-job").click()
            page.locator("#open-live").click()
            assert page.locator("#live-model").input_value() == ""
            assert page.locator("#live-device-controls").is_hidden()

            for model in (GOOYA, SHIVA):
                page.locator("#live-model").select_option(model)
                page.locator("#live-model-next").click()
                page.locator("#live-device").wait_for()
                with page.expect_response(lambda response: response.url.endswith("/api/live") and
                                          response.request.method == "POST") as start:
                    page.locator("#live-start").click()
                assert start.value.json()["buffered_start"] is True
                page.locator("#live-recording").wait_for()
                page.locator("#live-text").wait_for(timeout=35000)
                assert page.locator("#live-text").inner_text().strip()
                if model == GOOYA:
                    page.locator("#live-pause").click()
                    page.get_by_text("میکروفون در حالت توقف موقت است.").wait_for()
                    page.locator("#live-pause").click()
                page.locator("#live-finish").click()
                page.get_by_text("صدا و متن در تاریخچه ذخیره شدند.").wait_for(timeout=35000)
                history = request(client, "GET", "/api/history").json()
                assert history[0]["requested_model"] == model
                recording = request(client, "GET", f"/api/jobs/{history[0]['id']}/media").content
                assert recording.startswith(b"RIFF") and len(recording) > 32000
            assert not errors, errors
        finally:
            browser.close()
    print("Browser clipboard, package updater, live Gooya and Shiva, pause/resume and recorded WAV passed.", flush=True)


def main(sample, mac_app=None):
    with tempfile.TemporaryDirectory(prefix="avanevis-desktop-smoke-") as work, socket.socket() as busy:
        busy.bind(("127.0.0.1", 0))
        busy.listen()
        env = dict(os.environ, XDG_DATA_HOME=work, AVANEVIS_RESTART_PORT=str(busy.getsockname()[1]))
        profile = Path(work) / "avanevis-pilot"
        command = ([str(mac_app / "Contents" / "MacOS" / "AvaNevis"), "--no-browser", "--profile", str(profile)]
                   if mac_app else ["avanevis-pilot", "--no-browser"])
        start = (["/usr/bin/open", "-n", "-W", "-g", "-a", str(mac_app), "--args", *command[1:]]
                 if mac_app else command)
        endpoint = profile / "endpoint"
        with subprocess.Popen(start, env=env) as launcher:
            try:
                address, token = wait_for(lambda: endpoint.read_text().splitlines() if endpoint.is_file() else None)
                assert re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", address)
                assert not address.endswith(":" + env["AVANEVIS_RESTART_PORT"])
                assert profile.stat().st_mode & 0o777 == 0o700
                assert endpoint.stat().st_mode & 0o777 == 0o600

                with httpx.Client(base_url=address, trust_env=False, follow_redirects=True, timeout=30) as client:
                    assert client.get("/api/system").status_code == 403
                    assert client.get("/open", params={"key": "wrong"}).status_code == 403
                    request(client, "GET", "/open", params={"key": token})
                    assert client.get("/api/system", headers={"Host": "invalid.local"}).status_code == 403
                    assert client.post("/api/live", headers={"Origin": "https://invalid.local"}).status_code == 403
                    assert client.get("/api/update").status_code == 200
                    subprocess.run(command, env=env, check=True, timeout=10)
                    assert endpoint.read_text().splitlines() == [address, token]
                    prepare(client, GOOYA, "online")
                    prepare(client, SHIVA, "github")
                    prepare(client, DIARIZATION, "github")
                    batch, job = check_file(client, sample)
                    if mac_app:
                        prepare(client, "shenava-rizeh-v1.6", "online")
                    result = request(client, "POST", "/api/reports/manual").json()
                    assert result["report"]["schema"] == 3 and result["online"], result
                    assert result["report"]["ram_mib"] > 0 and result["report"]["available_mib"] >= 0
                    if mac_app:
                        assert result["report"]["details"]["machine"]["cpu_name"]
                        conversion = result["report"]["details"]["conversions"][0]
                        assert conversion["model"] == GOOYA and conversion["device"] == "cpu"
                        assert conversion["attempts"][0]["peak_working_set_mib"] > 0
                    saved = request(client, "GET", f"/api/reports/{result['id']}/download",
                                    params={"revision": result["revision"]})
                    assert saved.json() == result["report"] and "attachment" in saved.headers["content-disposition"]
                    assert client.get("/api/update/download").status_code == 409
                    check_browser(address, token, sample, client, batch, job, mac_app=bool(mac_app))
                    request(client, "POST", "/api/exit")
                assert launcher.wait(timeout=15) == 0
                assert not endpoint.exists()
            finally:
                if endpoint.exists() and launcher.poll() is None:
                    try:
                        address, token = endpoint.read_text().splitlines()
                        with httpx.Client(base_url=address, trust_env=False, timeout=3) as client:
                            client.get("/open", params={"key": token})
                            client.post("/api/exit", json={"confirmed": True})
                        launcher.wait(timeout=8)
                    except (OSError, ValueError, httpx.HTTPError, subprocess.TimeoutExpired):
                        launcher.terminate()
                if (profile / "logs/startup.log").is_file() and sys.exc_info()[0]:
                    message = (profile / "logs/startup.log").read_text(encoding="utf-8", errors="replace")
                    print(message[-6000:], file=sys.stderr)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sample", type=Path)
    parser.add_argument("--mac-app", type=Path)
    options = parser.parse_args()
    main(options.sample.resolve(), options.mac_app.resolve() if options.mac_app else None)
