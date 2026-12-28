"""Exercise offline installation, damaged packages and backup on an unpacked Windows test build.

Use a new disposable --program extracted under tmp (with no models), and supply
the verified model folders under --weights. Never select an installed user copy.
"""
import argparse
from io import BytesIO
from pathlib import Path
import shutil
import sys
import warnings
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT), str(ROOT / "tests")]
from desktop_models import ARABIC, GOYA, PERSIAN, RASA, request, wait_for, verify_case
from model_setup import CATALOG, verify_asset
from windows_product_smoke import launch, stop


def archive(folder, key, defect=""):
    if defect == "corrupt":
        return b"not an archive"
    stream = BytesIO()
    with zipfile.ZipFile(stream, "w") as bundle:
        for index, (name, (size, digest)) in enumerate(CATALOG[key]["files"].items()):
            source = folder / key / name
            assert verify_asset(key, source, size, digest), (key, name)
            if index == 0 and defect == "missing":
                continue
            if index == 0 and defect == "size":
                bundle.writestr(name, b"")
                continue
            if index == 0 and defect == "checksum":
                original = source.read_bytes()
                bundle.writestr(name, bytes([original[0] ^ 1]) + original[1:])
                continue
            if index == 0 and defect == "duplicate":
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    bundle.writestr(name, b"duplicate")
                    bundle.write(source, name)
                continue
            bundle.write(source, name)
        bundle.writestr("not-in-catalog.txt", "never copied")
    return stream.getvalue()


def run(work, program, weights, samples):
    if (not program.is_relative_to(ROOT / "tmp") or not work.is_relative_to(ROOT / "tmp")
            or not (program / "AvaNevis.exe").is_file() or (program / "models").exists()):
        raise RuntimeError("Need a clean temporary Windows package and a fresh work directory")
    work.mkdir(parents=True, exist_ok=False)
    profile = work / "پروفایل"
    profile.mkdir()
    packages = work / "بسته‌ها"
    packages.mkdir()
    models = program / "models"
    partial = models / ARABIC
    partial.mkdir(parents=True)
    (partial / "ar.tzf.gz").write_bytes(b"partial")
    (partial / "note").write_bytes(b"keep")
    (packages / CATALOG[PERSIAN]["archive"]).write_bytes(archive(weights, PERSIAN))
    shutil.copytree(weights / RASA, profile / "models" / RASA)
    client, page = launch(program, profile, packages)
    try:
        assert "data-backup" in page.text and "نصب از بستهٔ کنار نصب‌کننده" in page.text

        def install(key, source, defect=""):
            kwargs = {}
            if source == "upload":
                kwargs["files"] = {"archive": ("مدل.zip", archive(weights, key, defect), "application/zip")}
            r = request(client, "POST", "/api/setup", params={"source": source, "key": key}, **kwargs)
            assert r.status_code == 202

            def done():
                state = request(client, "GET", "/api/setup").json()
                assert state["key"] == key
                return state if state["state"] != "working" else None
            state = wait_for(done)
            assert state["state"] == ("error" if defect else "ready"), (defect, state["state"], state["message"])
            assert (models / key).exists() == (not defect)
            assert not (models / key / "not-in-catalog.txt").exists()
            print(key, source, defect or "valid", state["state"], flush=True)

        install(PERSIAN, "nearby")
        selection = request(client, "GET", "/api/goya/base").json()
        assert selection["base"] == PERSIAN and selection["ready"] == {PERSIAN: True, GOYA: False}
        first, _ = verify_case(client, GOYA, (samples / "fa.wav").read_bytes(), "fa", False, PERSIAN)
        install(RASA, "legacy")
        assert (profile / "models" / RASA / "en-fa.tzf").is_file()
        assert client.post("/api/setup/backup", json={"key": PERSIAN, "confirmed": True}).status_code == 409
        assert client.post("/api/setup/backup", json={"key": ARABIC, "confirmed": False}).status_code == 400
        assert (partial / "ar.tzf.gz").read_bytes() == b"partial"
        name = request(client, "POST", "/api/setup/backup", json={"key": ARABIC, "confirmed": True}).json()["backup"]
        backup = models / name
        assert not partial.exists()
        for defect in ("corrupt", "missing", "duplicate", "size", "checksum"):
            install(ARABIC, "upload", defect)
            assert (backup / "ar.tzf.gz").read_bytes() == b"partial"
            assert (backup / "note").read_bytes() == b"keep"
        install(ARABIC, "upload")
        second, _ = verify_case(client, GOYA, (samples / "ar.wav").read_bytes(), "ar", False, ARABIC)
    finally:
        stop(client)
    client, page = launch(program, profile, packages)
    try:
        assert "data-backup" not in page.text
        system = request(client, "GET", "/api/system").json()
        goya = next(item for item in system["models"] if item["key"] == GOYA)
        assert goya["languages"] == {"fa": True, "ar": True, "en": False}
        assert goya["base"] == PERSIAN and system["default_model"] == GOYA
        assert {item["id"] for item in request(client, "GET", "/api/history").json()} == {first, second}
        assert (backup / "ar.tzf.gz").read_bytes() == b"partial" and (backup / "note").read_bytes() == b"keep"
        print("Offline recovery, legacy copy, language selection, media and history survived restart.", flush=True)
    finally:
        stop(client)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ("program", "work", "weights", "samples"):
        parser.add_argument("--" + argument, type=Path, required=True)
    run(**{name: path.resolve() for name, path in vars(parser.parse_args()).items()})
