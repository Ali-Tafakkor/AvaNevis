"""Exercise the previous Windows updater on a new GitHub-hosted desktop.

Run only on this QA branch, using the test installation under RUNNER_TEMP.
The two channels use different machines. No product files are changed by the test.
"""
import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

import httpx
from desktop_upgrade import TITLE, EDITED, VERSION, GOYA, wait, run


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def authenticate(endpoint):
    address, token = endpoint
    assert re.fullmatch(r"http://127\.0\.0\.1:[1-9][0-9]{0,4}", address)
    client = httpx.Client(base_url=address, timeout=60, follow_redirects=True, trust_env=False)
    try:
        # Never put the launch URL in the test log.
        assert client.get("/open", params={"key": token}).is_success
    except Exception:
        client.close()
        raise AssertionError("Could not open the isolated product session") from None
    return client


def update(client, action=None):
    if action:
        assert action in {"download", "install", "check"}
        response = client.post("/api/update", json={"action": action, "confirmed": True})
        assert response.is_success, (action, response.status_code)
    else:
        response = client.get("/api/update").raise_for_status()
    return response.json()


def exercise(channel, digest, size):
    assert __debug__ and sys.platform == "win32" and VERSION == "3.0.0"
    assert os.environ["RUNNER_ENVIRONMENT"] == "github-hosted"
    assert os.environ["GITHUB_ACTIONS"] == "true" and os.environ["RUNNER_OS"] == "Windows"
    assert os.environ["GITHUB_REPOSITORY"] == "Ali-Tafakkor/AvaNevis"
    assert os.environ["GITHUB_REF"] == "refs/heads/qa/desktop-release-3.0.0-windows-2"
    assert channel in ("stable", "pilot") and re.fullmatch("[0-9a-f]{64}", digest)
    root = Path(os.environ["RUNNER_TEMP"]).resolve()
    app = root / ("آوانویس " + channel)
    launcher = app / "AvaNevis.exe"
    sample = root / "samples/fa.wav"
    work = root / "upgrade"
    profile = work / "داده تست/avanevis-pilot"
    assert root.is_absolute() and launcher.resolve(strict=True) == launcher
    assert sample.resolve(strict=True) == sample and not work.exists()
    # Make the old version process, name and edit a real synthetic audio file.
    run(argparse.Namespace(phase="before", program=app, sample=sample, work=work,
                           delivery=None, delivery_sha=None, mac_image=None))
    old = json.loads((work / "qa-upgrade.json").read_text("ascii"))
    endpoint = profile / "endpoint"
    marker = profile / "desktop-pid"
    folder = profile / "updates"
    setup = folder / "setup.exe"
    assert not setup.exists() and not marker.exists()
    stale = endpoint.read_text("ascii").splitlines() if endpoint.exists() else None
    old_runner = sha(app / "AvaNevis-Update.exe")

    def ready(previous):
        try:
            values = endpoint.read_text("ascii").splitlines()
            pid = int(marker.read_text("ascii"))
        except (OSError, ValueError):
            return None
        if pid > 0 and len(values) == 2 and values != previous:
            return values, pid

    desktop = subprocess.Popen([str(launcher)], cwd=app, stdin=subprocess.DEVNULL,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               env=dict(os.environ, WHISPER_PRODUCT_HOME=str(profile)))
    initial, old_pid = wait(lambda: ready(stale), 100)
    assert old_pid == desktop.pid
    with closing(authenticate(initial)) as client:
        assert client.get("/api/system").raise_for_status().json()["version"] == "2.0.0"
        wait(lambda: (profile / "webview").is_dir(), 60)

        def settled():
            state = update(client)
            return state if state["state"] not in {"checking", "downloading"} else None

        # The old UI starts an automatic check when its WebView loads.
        time.sleep(4)
        for attempt in range(3):
            state = wait(settled, 400)
            if state["state"] != "available":
                if attempt:
                    time.sleep(attempt * 5)
                update(client, "check")
                state = wait(settled, 90)
            print("Public Windows check", channel, state["current"], state["state"], flush=True)
            if state["state"] in {"current", "error"}:
                continue
            assert state["current"] == "2.0.0" and state["version"] == VERSION and state["size"] == size
            assert state["state"] == "available"
            update(client, "download")
            state = wait(settled, 600)
            if state["state"] == "ready":
                break
        assert state["state"] == "ready"
        assert setup.resolve(strict=True) == setup and setup.stat().st_size == size and sha(setup) == digest
        assert desktop.poll() is None and int(marker.read_text("ascii")) == old_pid
        print("Verified installer downloaded by 2.0.0", channel, size, digest, flush=True)
        assert update(client, "install")["state"] == "installing"

    # No second launch from the test. The original UpdateRunner must do everything.
    assert desktop.wait(timeout=60) == 0
    current, new_pid = wait(lambda: ready(initial), 360)
    assert new_pid != old_pid and not (folder / "apply.pid").exists() and not setup.exists()
    assert sha(folder / "AvaNevis-Update.exe") == old_runner
    with closing(authenticate(current)) as client:
        def get(url):
            return client.get(url).raise_for_status().json()

        system = get("/api/system")
        assert system["version"] == VERSION and system["cpu_threads"] == 1
        status = update(client)
        assert status["current"] == VERSION and status["result"] == "به‌روزرسانی نصب شد."
        asset = app / "models" / GOYA / "en-fa.tzf.gz"
        assert sha(asset) == old["hash"] and asset.stat().st_mtime_ns == old["mtime"]
        route = "/api/jobs/" + old["id"]
        assert get(route)["transcript"] == EDITED and get("/api/history")[0]["title"] == TITLE
        assert get("/api/batches/" + old["batch"])["jobs"][0]["id"] == old["id"]
        assert client.get(route + "/media").raise_for_status().content == sample.read_bytes()
        assert client.get(route + "/download/md").raise_for_status().content.decode().strip() == EDITED.replace("\n", "\n\n")
        print("Automatic relaunch verified", channel, VERSION, "with weights, edits, title, threads, queue, media and Markdown.", flush=True)
        assert client.post("/api/exit", json={"confirmed": True}).is_success
    wait(lambda: not endpoint.exists(), 30)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run desktop QA with assertions enabled")
    exercise(sys.argv[1], sys.argv[2], int(sys.argv[3]))
