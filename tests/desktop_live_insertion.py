"""Run a synthetic Persian dictation into a blank, private QA editor on a hosted VM."""
import hashlib
import wave
import re
from pathlib import Path
import os
import json
import tempfile
import sys
import subprocess
import time
sys.path.insert(0,str(Path.cwd()/"tests"))
from windows_product_smoke import launch
from desktop_models import GOYA, SHIVA, prepare

assert os.environ["RUNNER_ENVIRONMENT"]=="github-hosted" and os.environ["GITHUB_ACTIONS"]=="true"
assert sys.platform=="win32" and not sys.flags.optimize
tmp=Path(os.environ["RUNNER_TEMP"]).resolve()
base=tmp/"desktop-editor-300"
app=base/"product"
assert app.is_dir() and app.resolve()==app
model=sys.argv[1]
assert model in (GOYA,SHIVA)
assert sys.argv[2] in ("steady","change")
change=sys.argv[2]=="change"
sample=tmp/"samples/fa.wav"
entries=dict((line.split()[1],line.split()[0]) for line in (sample.parent/"SHA256SUMS.txt").read_text().splitlines())
assert hashlib.sha256(sample.read_bytes()).hexdigest()==entries[sample.name]
with wave.open(str(sample),"rb") as wav:
    assert wav.getframerate()==16000 and wav.getsampwidth()==2 and wav.getnchannels()==1
    assert 4*16000 < wav.getnframes() < 30*16000
    duration=wav.getnframes()/16000
    raw=wav.readframes(wav.getnframes())
raw=(raw+bytes(32000*4))*2
duration=len(raw)/32000
profile=Path(tempfile.mkdtemp(prefix="tray-",dir=base))
(profile/"test-data-only").touch()
if change:(profile/"switch-field").touch()
(profile/"capture.raw").write_bytes(raw)
(profile/"direct-typing.json").write_text(json.dumps(dict(enabled=True,hotkey=False,tray=True,keys=[17,16,121],model=model)))
compiler=Path(os.environ["WINDIR"])/"Microsoft.NET/Framework64/v4.0.30319/csc.exe"
test=app/"LiveEditor.exe"
subprocess.run([str(compiler),"/nologo","/codepage:65001","/platform:x64","/reference:System.Windows.Forms.dll",
                "/reference:System.Drawing.dll",*[f"/reference:{app}/Microsoft.Web.WebView2.{key}.dll" for key in ["Core","WinForms"]],
                f"/out:{test}",str(Path.cwd()/"tests/WindowsLiveEditor.cs")],check=True)
client, response=launch(app,profile,app/"models")
try:
    def available():
        data=client.get("/api/system").raise_for_status().json()
        return next(r for r in data["models"] if r["key"]==model)["available"]
    if change:
        assert available(), "The previous fixture must leave the verified model in the installation"
        print("Reusing the installed model for the second disposable profile",flush=True)
    else:
        if not available():
            prepare(client,model)
        assert available()
    if model==GOYA:
        client.put("/api/goya/base",json={"base":model}).raise_for_status()
    client.put("/api/permissions",json={"microphone":"unknown","reviewed":True}).raise_for_status()
    subprocess.run([str(test),str(profile)],env={**os.environ,"WHISPER_PRODUCT_HOME":str(profile),
        "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS":"--use-fake-device-for-media-stream --autoplay-policy=no-user-gesture-required --disable-background-timer-throttling"},timeout=200,check=True)
    time.sleep(2)
    try:
        response=client.get("/api/system",timeout=3)
    except Exception:
        pass
    else:
        raise AssertionError("The process did not terminate.")
    results=[json.loads(f.read_text("utf8")) for f in (profile/"data/jobs").glob("*/job.json")]
    assert len(results)==1
    record=results[0]
    saved=record.get("transcript","")
    inserted=(profile/"qa-text").read_text("utf-8-sig")
    print("Capture",record["status"],record["requested_model"],"seconds",record["duration_seconds"],"source",duration,
          "saved",len(saved),"typed",len(inserted),"characters",flush=True)
    assert record["status"]=="completed" and record["requested_model"]==model and record["history_saved_at"]
    assert record.get("direct_application")=="LiveEditor"
    assert record["duration_seconds"] >= duration-0.2
    assert len(saved)>10 and re.search(r"[\u0621-\u064a\u067e-\u06cc]{2}", saved)
    first_ms=int((profile/"qa-first-ms").read_text("utf-8-sig"))
    print("Editor received the first confirmed text",first_ms,"ms after opening, before stop",flush=True)
    assert len(saved)>60 and len(record["segments"])>=2
    if change:
        assert (profile/"qa-changed").exists() and len(inserted)<len(saved) and saved.startswith(inserted)
        print("PASS",model,"retained prefix, second field empty, full result saved",flush=True)
    else:
        assert inserted==saved
        print("PASS",model,"all confirmed segments inserted with exact spacing",flush=True)
finally:
    try:
        for item in client.get('/api/jobs').json().get('jobs',[]):
            if item.get("live_recording"):
                client.post("/api/live/"+item["id"]+"/finish")
    except Exception: pass
    try: client.post("/api/exit",json={"confirmed":True})
    except Exception: pass
    client.close()
