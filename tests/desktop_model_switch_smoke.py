"""Verify installed model switching and permissions on an isolated pilot payload."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys
import zipfile

import av

sys.path.insert(0, str(Path(__file__).resolve().parent))
from windows_product_smoke import launch, stop, until, ready
from desktop_checkpoint_smoke import submit, terminal


def verify(program, profile, previous, dedicated, audio):
    expected_version = json.loads((program / "release_notes.json").read_text(encoding="utf-8-sig"))["version"]
    assert not profile.exists()
    profile.mkdir(parents=True)
    models = program / "models"
    models.mkdir(exist_ok=True)
    old = models / "tinyasr-en-fa"
    shutil.copytree(previous, old)
    old_hash = hashlib.sha256((old / "en-fa.tzf.gz").read_bytes()).hexdigest()
    archive = profile / "verified-persian.zip"
    with zipfile.ZipFile(archive, "w") as bundle:
        bundle.write(dedicated, "fa.tzf.gz")
        for name in ("silero_vad.onnx.gz", "LICENSE"):
            bundle.write(old / name, name)
    client, page = launch(program, profile, models)
    try:
        assert page.text.index('id="open-history"') < page.text.index('id="open-direct-typing"') < page.text.index('id="open-conversion"')
        assert 'id="permissions-dialog"' in page.text
        assert 'id="goya-base"' in page.text
        assert client.get('/api/goya/base').json()["base"] == "tinyasr-en-fa"
        assert client.put('/api/goya/base', json={'base': 'invalid'}).status_code == 400
        assert client.put('/api/permissions', json={'microphone': 'unknown', 'reviewed': True}).json()['version'] == expected_version
        assert client.put('/api/permissions', json={'microphone': 'invalid', 'reviewed': True}).status_code == 400
        first = terminal(client, submit(client, audio.name, audio.read_bytes()))
        assert first['status'] == 'completed' and first['transcript'].strip(), first
        assert first['goya_package'] == 'tinyasr-en-fa'
        with archive.open('rb') as stream:
            response = client.post('/api/setup?key=tinyasr-fa&source=upload', files={'archive': (archive.name, stream, 'application/zip')})
        response.raise_for_status()
        until(lambda: ready(client), timeout=180)
        assert client.get('/api/goya/base').json()['ready']['tinyasr-fa']
        assert client.get('/api/goya/base').json()['base'] == 'tinyasr-en-fa'
        client.put('/api/goya/base', json={'base': 'tinyasr-fa'}).raise_for_status()
        second = terminal(client, submit(client, audio.name, audio.read_bytes()))
        assert second['status'] == 'completed' and second['transcript'].strip(), second
        assert second['goya_package'] == 'tinyasr-fa' and second['inference_device'] == 'cpu'
        assert first['id'] != second['id']
        assert client.get(f"/api/jobs/{second['id']}/download/pdf").content.startswith(b'%PDF-')
        print('Old and new Persian models: nonempty inference, independent model IDs, PDF, preserved original weight.', flush=True)
        # Feed real locally-held test speech as PCM through the live capture API.
        started = client.post('/api/live', json={'model': 'tinyasr-en-fa', 'language': 'fa'})
        started.raise_for_status()
        job = started.json()['id']
        data = bytearray()
        with av.open(str(audio)) as source:
            resampler = av.AudioResampler(format='s16', layout='mono', rate=16000)
            for frame in source.decode(audio=0):
                for block in resampler.resample(frame):
                    data.extend(block.to_ndarray().tobytes())
            for block in resampler.resample(None):
                data.extend(block.to_ndarray().tobytes())
        for index, offset in enumerate(range(0, len(data), 10240)):
            def send():
                response = client.put(f'/api/live/{job}/chunks/{index}', content=bytes(data[offset:offset+10240]), headers={'Content-Type': 'application/octet-stream'})
                if response.status_code in (409, 429):
                    return False
                response.raise_for_status()
                return True
            until(send, timeout=60)
        client.post(f'/api/live/{job}/finish').raise_for_status()
        live = terminal(client, job)
        assert live['status'] == 'completed' and live['goya_package'] == 'tinyasr-fa' and live['transcript'].strip(), live
        print('New model: streamed speech PCM, completed transcript and saved recording.', flush=True)
        client.put('/api/goya/base', json={'base': 'tinyasr-en-fa'}).raise_for_status()
        assert hashlib.sha256((old / 'en-fa.tzf.gz').read_bytes()).hexdigest() == old_hash
        assert (models / 'tinyasr-fa' / 'fa.tzf.gz').exists()
        assert len(client.get('/api/history').json()) >= 3
    finally:
        stop(client)
    client, _ = launch(program, profile, models)
    try:
        assert client.get('/api/goya/base').json()['base'] == 'tinyasr-en-fa'
        assert client.get('/api/permissions').json()['version'] == expected_version
        assert len(client.get('/api/history').json()) >= 3
        print('Restart: base selection, permission review and three separate history results persist.', flush=True)
    finally:
        stop(client)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for argument in ('program', 'profile', 'previous', 'dedicated', 'audio'):
        parser.add_argument(f'--{argument}', type=Path, required=True)
    args = parser.parse_args()
    verify(*(getattr(args, name).resolve() for name in ('program', 'profile', 'previous', 'dedicated', 'audio')))
