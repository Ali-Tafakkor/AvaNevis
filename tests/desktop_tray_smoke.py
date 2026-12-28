"""Test only an unpacked Pilot build in a new workspace-local profile."""
from pathlib import Path
import os
import json
import tempfile
import sys
import subprocess
import time
sys.path.insert(0,str(Path.cwd()/"tests"))
from windows_product_smoke import launch

base=Path(sys.argv[1]).resolve()
assert base.is_relative_to(Path.cwd()/"tmp")
app=base/"{app}"
profile=Path(tempfile.mkdtemp(prefix="tray-",dir=base))
(profile/"test-data-only").touch()
(profile/"direct-typing.json").write_text(json.dumps(dict(enabled=True,hotkey=True,tray=False,keys=[17,16,121],model="tinyasr-en-fa")))
compiler=Path(os.environ["WINDIR"])/"Microsoft.NET/Framework64/v4.0.30319/csc.exe"
test=app/"TraySmoke.exe"
subprocess.run([str(compiler),"/nologo","/codepage:65001","/platform:x64","/reference:System.Windows.Forms.dll",
                "/reference:System.Drawing.dll",*[f"/reference:{app}/Microsoft.Web.WebView2.{key}.dll" for key in ["Core","WinForms"]],
                f"/out:{test}",str(Path.cwd()/"tests/DesktopTraySmoke.cs")],check=True)
client, response=launch(app,profile,app/"models")
try:
    client.put("/api/permissions",json={"microphone":"unknown","reviewed":True}).raise_for_status()
    subprocess.run([str(test),str(profile)],env={**os.environ,"WHISPER_PRODUCT_HOME":str(profile),
        "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS":"--use-fake-device-for-media-stream"},timeout=130,check=True)
    time.sleep(2)
    try:
        response=client.get("/api/system",timeout=3)
    except Exception:
        pass
    else:
        raise AssertionError("The process did not terminate.")
    results=[json.loads(f.read_text("utf8")) for f in (profile/"data/jobs").glob("*/job.json")]
    assert any(r.get("direct_application")=="PilotQA" and r.get("history_saved_at") and r.get("duration_seconds",0)>0 for r in results), [(r.get("status"),r.get("error"),r.get("duration_seconds")) for r in results]
    print("Capture persisted in Pilot history, engine offline.",flush=True)
finally:
    try:
        for item in client.get('/api/jobs').json().get('jobs',[]):
            if item.get("live_recording"):
                client.post("/api/live/"+item["id"]+"/finish")
    except Exception: pass
    try: client.post("/api/exit",json={"confirmed":True})
    except Exception: pass
    client.close()
