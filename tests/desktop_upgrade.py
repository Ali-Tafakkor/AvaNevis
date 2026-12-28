"""Preserve an actual prior-version job, model, media and preferences across a desktop upgrade.

Run 'before' with the previous public program, install the candidate, then run 'after'
and 'reopen' with the same disposable work folder. Windows tests use an isolated
installation. Never point this script at a user's installed copy.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time

import httpx

GOYA = "tinyasr-en-fa"
EDITED = "نسخهٔ ویرایش‌شده. Test 42.\nاین متن پس از ارتقا باید در دسترس بماند."
TITLE = "صدای آزمایشی پیش از ارتقا"
VERSION = json.loads((Path(__file__).resolve().parents[1] / "release_notes.json").read_text("utf-8-sig"))["version"]


def wait(check, timeout=100):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if result := check():
            return result
        time.sleep(0.25)
    raise AssertionError("Timed out waiting for desktop upgrade check")


def run(args):
    work = args.work.resolve()
    program = args.program.resolve() if args.program else None
    windows = sys.platform == "win32"
    profile = work / "داده تست" / "avanevis-pilot"
    endpoint = profile / "endpoint"
    marker = work / "qa-upgrade.json"
    if args.phase == "before":
        work.mkdir(parents=True, exist_ok=False)
    else:
        assert marker.is_file() and profile.is_dir()
    # Windows 2.0.0 leaves its endpoint on disk after the engine has stopped.
    # Let the new launcher handle it as on a real upgrade and require a new session.
    stale = None
    if windows and args.phase == "after" and endpoint.is_file():
        stale = endpoint.read_text("ascii").splitlines()
    else:
        assert not endpoint.exists()
    env = dict(os.environ, XDG_DATA_HOME=str(profile.parent), WHISPER_PRODUCT_HOME=str(profile))
    if windows:
        assert program and program.is_relative_to(work.parent) and program != work.parent
        command = [str(program / "AvaNevis.exe"), "--no-browser"]
        models = program / "models"
    elif sys.platform == "darwin":
        if args.mac_image:
            assert args.phase in ("before", "after") and program == work.parent / "AvaNevis Pilot.app"
            sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "packaging"))
            from macos.build import copy_test_app
            copy_test_app(args.mac_image.resolve(strict=True), program)
        command = [str(program / "Contents/MacOS/AvaNevis"), "--no-browser", "--profile", str(profile)]
        models = profile / "models"
    else:
        command = ["avanevis-pilot", "--no-browser"]
        models = profile / "models"
    process = subprocess.Popen(command, env=env)
    client = None
    try:
        def ready():
            if endpoint.exists():
                data = endpoint.read_text("ascii").splitlines()
                if len(data) == 2 and data != stale:
                    return data
            if process.poll() is not None and (not windows or process.returncode):
                raise AssertionError(f"Launcher exited before ready ({process.returncode})")
        address, token = wait(ready, timeout=60)
        assert address.startswith("http://127.0.0.1:") and address.rsplit(":", 1)[-1].isdecimal()
        client = httpx.Client(base_url=address, timeout=60, follow_redirects=True, trust_env=False)

        def req(method, route, **kwargs):
            result = client.request(method, route, **kwargs)
            if not result.is_success:
                raise AssertionError((method, route, result.status_code))
            return result

        page = req("GET", "/open", params={"key": token})
        system = req("GET", "/api/system").json()
        asset = models / GOYA / "en-fa.tzf.gz"

        def weight():
            with asset.open("rb") as stream:
                return hashlib.file_digest(stream, "sha256").hexdigest()

        if args.phase == "before":
            assert system["version"] == ("2.0.0" if windows else "2.0.1")
            if not asset.exists():
                req("POST", "/api/setup", params={"key": GOYA, "source": "online"})

                def loaded():
                    state = req("GET", "/api/setup").json()
                    assert state["state"] != "error", state["message"]
                    return state["state"] == "ready"
                wait(loaded, 360)
            assert weight() == "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411"
            req("PUT", "/api/hardware/threads", json={"threads": 1})
            with args.sample.open("rb") as audio:
                batch = req("POST", "/api/batches", data={"model": GOYA, "language": "fa"},
                            files={"files": ("سخنرانی.wav", audio, "audio/wav")}).json()
            job_id = batch["jobs"][0]["id"]
            route = "/api/jobs/" + job_id

            def converted():
                item = req("GET", route).json()
                assert item["status"] not in {"failed", "cancelled", "interrupted"}, item["status"]
                return item if item["status"] == "completed" else None
            job = wait(converted, 180)
            assert job["transcript"].strip()
            req("PUT", f"/api/history/{job_id}/title", json={"title": TITLE})
            req("PUT", route + "/transcript", json={"text": EDITED, "revision": job.get("edit_revision", 0)})
            marker.write_text(json.dumps({"id": job_id, "batch": batch["id"], "hash": weight(),
                                          "mtime": asset.stat().st_mtime_ns}), encoding="ascii")
        else:
            assert system["version"] == VERSION and system["cpu_threads"] == 1
            old = json.loads(marker.read_text("ascii"))
            assert weight() == old["hash"] and asset.stat().st_mtime_ns == old["mtime"]
            job_id = old["id"]
            route = "/api/jobs/" + job_id
            assert req("GET", route).json()["transcript"] == EDITED
            assert req("GET", "/api/history").json()[0]["title"] == TITLE
            assert req("GET", route + "/media").content == args.sample.read_bytes()
            assert req("GET", "/api/batches/" + old["batch"]).json()["jobs"][0]["id"] == job_id
            assert req("GET", route + "/download/md").content.decode().strip() == EDITED.replace("\n","\n\n")
            assert ('id="whats-new"' in page.text) == (args.phase == "after")
            if args.phase == "after":
                req("POST", "/api/update", json={"action": "acknowledge-changes", "version": VERSION})
                req("POST", "/api/theme", json={"theme": "dark"})
                req("PUT", "/api/permissions", json={"microphone": "unknown", "reviewed": True})
            else:
                assert json.loads((profile / "appearance.json").read_text("utf-8"))["theme"] == "dark"
                assert req("GET", "/api/permissions").json()["version"] == VERSION
        print("Upgrade", args.phase, system["version"], "OK", flush=True)
    finally:
        if client:
            try:
                client.post("/api/exit", json={"confirmed": True}).raise_for_status()
            finally:
                client.close()
        if process.poll() is None:
            try:
                process.wait(timeout=20)
            except subprocess.TimeoutExpired:
                process.terminate()
                raise
        assert process.returncode == 0
        if windows and args.phase == "before" and client:
            def engine_stopped():
                with socket.socket() as sock:
                    sock.settimeout(1)
                    return sock.connect_ex(("127.0.0.1", int(address.rsplit(":", 1)[-1]))) != 0
            wait(engine_stopped, 20)
        else:
            wait(lambda: not endpoint.exists(), 20)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("before", "after", "reopen"))
    parser.add_argument("--program", type=Path)
    parser.add_argument("--mac-image", type=Path, help="Copy and verify a DMG in the disposable test directory")
    parser.add_argument("--sample", type=Path, required=True)
    parser.add_argument("--work", type=Path, required=True)
    run(parser.parse_args())
