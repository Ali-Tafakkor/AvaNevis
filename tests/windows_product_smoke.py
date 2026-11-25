"""Exercise an installed build using an isolated product data folder."""
from __future__ import annotations

import argparse
import os
import shutil
import socket
import subprocess
import time
from contextlib import ExitStack
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]


def until(operation, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = operation()
        if result:
            return result
        time.sleep(0.5)
    raise AssertionError("Timed out waiting for the installed product.")


def install(setup, program, report):
    subprocess.run([str(setup), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/NOICONS",
                    "/TASKS=", f"/DIR={program}", f"/LOG={report}"], check=True)


def launch(program, profile, model_folder, expect_fallback=False):
    environment = dict(os.environ, WHISPER_PRODUCT_HOME=str(profile),
                       WHISPER_OFFLINE_FOLDER=str(model_folder))
    launcher = program / "AvaNevis.exe"
    if not launcher.is_file():
        launcher = program / "WhisperLocal.exe"
    subprocess.run([str(launcher), "--no-browser"], env=environment, check=True)
    address, token = (profile / "endpoint").read_text().splitlines()
    if expect_fallback:
        assert address != "http://127.0.0.1:7861", address
    client = httpx.Client(base_url=address, follow_redirects=True, trust_env=False, timeout=60)
    assert client.get("/api/system").status_code == 403
    response = client.get("/open", params={"key": token})
    response.raise_for_status()
    return client, response


def ready(client):
    info = client.get("/api/setup").json()
    if info["state"] == "error":
        raise AssertionError(info)
    return info["state"] == "ready"


def stop(client):
    client.post("/api/exit").raise_for_status()
    def offline():
        try:
            client.get("/")
        except httpx.NetworkError:
            return True
        return False
    until(offline, timeout=12)
    client.close()


def verify(args):
    program = args.work / "برنامهٔ آزمایشی"
    profile = args.work / "دادهٔ آزمایشی"
    model_folder = args.models or args.setup.parent
    args.work.mkdir(parents=True)
    install(args.setup, program, args.work / "install.log")
    client, first = launch(program, profile, model_folder, args.occupied_port)
    assert first.url.path in {"/", "/setup"}
    assert "نصب از بستهٔ کنار نصب‌کننده" in first.text
    assert client.post("/api/setup", headers={"Origin": "https://test.invalid"}).status_code == 403
    source = "nearby"
    if args.legacy_model:
        stop(client)
        shutil.copytree(args.legacy_model, profile / "models" / "nava-ct2")
        client, first = launch(program, profile, model_folder, args.occupied_port)
        assert "کپی مدل از نسخهٔ قبلی" in first.text
        source = "legacy"
    client.post("/api/setup", params={"key": "nava-ct2", "source": source}).raise_for_status()
    until(lambda: ready(client))
    assert client.get("/").url.path == "/"
    system = client.get("/api/system").json()
    assert system["default_model"] == "nava-ct2"
    print("Fresh install and verified offline Nava model preparation passed.", flush=True)

    clips = sorted((ROOT / "tmp" / "persian-asr-benchmark" / "audio").glob("*.wav"))[:2]
    assert len(clips) == 2
    with ExitStack() as stack:
        files = [("files", (clip.name, stack.enter_context(clip.open("rb")), "audio/wav")) for clip in clips]
        response = client.post("/api/batches", files=files, data={"model": "nava-ct2"})
    response.raise_for_status()
    batch_id = response.json()["id"]

    def completed():
        members = client.get(f"/api/batches/{batch_id}").json()["jobs"]
        assert not any(job["status"] in {"failed", "cancelled"} for job in members), members
        return members if all(job["status"] == "completed" for job in members) else None

    results = until(completed, timeout=240)
    assert [item["original_name"] for item in results] == [clip.name for clip in clips]
    job_ids = [job["id"] for job in results]
    transcripts = [client.get(f"/api/jobs/{job_id}").json()["transcript"] for job_id in job_ids]
    assert all(transcripts) and len(set(transcripts)) == 2
    for job_id in job_ids:
        assert client.get(f"/api/jobs/{job_id}/download/pdf").content.startswith(b"%PDF-")
        assert client.get(f"/api/jobs/{job_id}/download/md").status_code == 200
        if "history_saved_at" in client.get(f"/api/jobs/{job_id}").json():
            assert client.put(f"/api/history/{job_id}").status_code == 204
    installed_model = program / "models" / "nava-ct2" / "model.bin"
    profile_model = profile / "models" / "nava-ct2" / "model.bin"
    old_model = installed_model if installed_model.is_file() else profile_model
    if args.setup.name.startswith("AvaNevis"):
        assert installed_model.is_file()
        assert profile_model.exists() == bool(args.legacy_model)
        picked = job_ids[-1]
        client.put("/api/workspace", json={"batch": batch_id, "job": picked}).raise_for_status()
        address, token = (profile / "endpoint").read_text().splitlines()
        reopened = client.get(address + "/open", params={"key": token})
        assert reopened.url.params["job"] == picked
        assert reopened.url.params["batch"] == batch_id
        media = client.get(f"/api/jobs/{picked}/media", headers={"Range": "bytes=0-15"})
        assert media.status_code == 206 and media.content == clips[1].read_bytes()[:16]
    before = old_model.stat().st_mtime_ns
    print("Two sequential Persian transcriptions and independent PDF/Markdown exports passed.", flush=True)

    stop(client)
    install(args.upgrade or args.setup, program, args.work / "upgrade.log")
    client, home = launch(program, profile, model_folder, args.occupied_port)
    if args.upgrade and args.upgrade.name.startswith("AvaNevis") and old_model == profile_model:
        assert home.url.path in {"/", "/setup"} and "کپی مدل از نسخهٔ قبلی" in home.text
        client.post("/api/setup", params={"key": "nava-ct2", "source": "legacy"}).raise_for_status()
        until(lambda: ready(client))
        assert installed_model.is_file()
        print("Copying the previous model into the chosen install directory passed.", flush=True)
    assert client.get("/").url.path == "/" and not client.get("/").url.params
    if args.upgrade:
        expected = args.upgrade.name.split("-")[1]
        assert client.get("/api/system").json()["version"] == expected
    assert old_model.stat().st_mtime_ns == before
    history = client.get("/api/history").json()
    assert {result["id"] for result in history} == set(job_ids)
    client.delete(f"/api/jobs/{job_ids[0]}").raise_for_status()
    assert client.get(f"/api/jobs/{job_ids[0]}/media").status_code == 404
    assert [job["id"] for job in client.get("/api/history").json()] == job_ids[1:]
    stop(client)
    print("Reinstall/upgrade preserved model and transcripts. Deleting a saved result passed.", flush=True)
    uninstaller = next(program.glob("unins*.exe"))
    subprocess.run([str(uninstaller), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART",
                    f"/LOG={args.work / 'uninstall.log'}"], check=True)
    assert not (program / "WhisperLocal.exe").exists() and not (program / "AvaNevis.exe").exists()
    assert old_model.is_file()
    assert (profile / "data" / "jobs" / job_ids[1] / "job.json").is_file()
    print("Uninstall removed the pilot program and preserved the profile.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("setup", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("--upgrade", type=Path)
    parser.add_argument("--models", type=Path)
    parser.add_argument("--legacy-model", type=Path)
    parser.add_argument("--occupied-port", action="store_true")
    args = parser.parse_args()
    for name in ("setup", "work", "upgrade", "models", "legacy_model"):
        value = getattr(args, name)
        if value:
            setattr(args, name, value.resolve())
    with socket.socket() as occupied:
        if args.occupied_port:
            occupied.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                occupied.bind(("127.0.0.1", 7861))
                occupied.listen()
            except OSError:
                with socket.create_connection(("127.0.0.1", 7861), timeout=3):
                    pass
        verify(args)
