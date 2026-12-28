"""Exercise the unpacked Windows Pilot only. Run from the repository root."""
from pathlib import Path
import shutil
import os
import sys
import subprocess
import time

ROOT = Path.cwd()
sys.path.insert(0, str(ROOT/'tests'))
from windows_product_smoke import launch, stop, until


def prepare(folder):
    work = Path(folder).resolve()
    assert work.is_relative_to(ROOT/"tmp") and not work.exists()
    work.mkdir()
    import json
    version = json.loads((ROOT/"release_notes.json").read_text(encoding="utf-8"))["version"]
    setup = ROOT/f"dist/pilot-{version}/AvaNevis-{version}-Windows-x64-Pilot-Setup.exe"
    with (work/"extract.log").open("w") as log:
        subprocess.run([str(ROOT/"tmp/incident-180/unpacker/innounp.exe"), "-x", "-y", str(setup)],
                       stdout=log, stderr=subprocess.STDOUT, cwd=work, check=True)
    app = work/"{app}"
    models = app/"models"
    source = ROOT/"tmp/avanevis-203-final-qa/extracted/{app}/models"
    shutil.copytree(source, models)
    d = models/"nemotron-diarization"
    lab = ROOT/"meeting_lab/local"
    shutil.copytree(lab/"nemo", d/"nemo")
    shutil.copy2(lab/"embedding.onnx", d)
    check = """
from pathlib import Path
from threading import Event
import runtime_support as runtime
from model_setup import DIARIZATION_PACKAGE,DIARIZATION_RECEIPT
d=Path('models').resolve()/DIARIZATION_PACKAGE
result=list(runtime.worker_events(dict(model=DIARIZATION_PACKAGE, model_path=str(d), action='verify', threads=2),Event()))
assert result[-1]['kind']=='done'
(d/DIARIZATION_RECEIPT).touch()
print('Verified both packaged speaker engines.')
"""
    subprocess.run([str(app/'runtime/python.exe'),'-B','-c',check], cwd=app,check=True,
                   env={**os.environ,"WHISPER_PRODUCT_HOME":str(work/"verify")})
    return app


def run(work):
    app=work/"{app}"
    profile=work/"qa"
    profile.mkdir(exist_ok=True)
    (profile/"performance.json").write_text('{"compute":"cpu"}')
    client, response = launch(app,profile,app/"models")
    try:
        assert client.get("/api/system").json()["diarization_ready"]
        assert 'id="desktop-exit"' in response.text
        for limit in (0,1,2):
            with (ROOT/"tmp/diar-study/sample101.wav").open("rb") as data:
                res=client.post("/api/jobs", data={"model":"tinyasr-en-fa","language":"fa","diarization":"1",
                                                  "speaker_limit":str(limit)}, files={"file":("speaker-test.wav",data,"audio/wav")})
            assert res.status_code==202, res.text[:300]
            url="/api/jobs/"+res.json()["id"]
            def done():
                job=client.get(url).json()
                phase=(job.get("diarization") or {}).get("status")
                if job["status"] in {"failed","cancelled","interrupted"} or phase in {"failed","cancelled","interrupted"}:
                    raise AssertionError([job["status"],phase,job.get("error"),job.get("diarization")])
                return job if phase=="completed" else None
            job=until(done,timeout=260)
            baseline=client.get(url+"/diarization").json()
            conv=baseline["conversation"]
            assert conv["rows"] and job.get("history_saved_at") and job["transcript"].strip()
            n=len({row["speaker"] for row in conv["rows"] if row["speaker"]})
            assert not limit or n<=limit
            assert (conv["engine"]=="single")==bool(limit==1)
            for fmt in ("md","pdf","docx"):
                res=client.get(url+"/download/"+fmt+"?view=conversation")
                assert res.status_code==200, (fmt,res.status_code)
            print("pass",conv["engine"],"limit",limit,"speakers",n,"rows",len(conv["rows"]),flush=True)
            if not limit:
                (work/"job-id.txt").write_text(job["id"])
            if limit==1:
                assert n==1
    finally:
        stop(client)


if __name__=="__main__":
    work=Path(sys.argv[1]).resolve()
    if not work.exists():prepare(work)
    if len(sys.argv)<3:run(work)
