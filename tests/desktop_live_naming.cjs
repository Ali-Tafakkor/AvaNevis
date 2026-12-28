// Real local worker and fake Chromium microphone. Never opens a personal profile.
// Run at the repo root with playwright-core available. Arguments: unpacked QA
// Pilot {app} folder containing the verified Goya assets, then a synthetic WAV.
// Add --packaged after the WAV to exercise the extracted executable itself.
"use strict";
const assert = require("node:assert/strict");
const { spawn, execFileSync } = require("node:child_process");
const { randomUUID } = require("node:crypto");
const { once } = require("node:events");
const fs = require("node:fs");
const path = require("node:path");
const { chromium } = require("playwright-core");

const root = path.resolve(__dirname, "..");
const assets = path.resolve(process.argv[2] || "tmp/pilot210/pkg/{app}");
const audio = path.resolve(process.argv[3] || "tmp/diar-study/sample101.wav");
const base = path.join(root, "tmp/pilot210/liveqa");
fs.mkdirSync(base, {recursive:true});
const out = fs.mkdtempSync(path.join(base, "run-"));
const source = path.join(out, "source");
const profile = path.join(out, "profile");
const version = JSON.parse(fs.readFileSync(path.join(root,"release_notes.json"), "utf8").replace(/^\uFEFF/, "")).version;

function stage() {
  assert(fs.existsSync(audio));
  assert(fs.existsSync(path.join(assets, "models/tinyasr-en-fa")));
  fs.mkdirSync(profile);
  fs.mkdirSync(source);
  const files = fs.readdirSync(root).filter(x=>x.endsWith(".py"));
  for (const item of [...files, ".runtime","static","templates","release_notes.json","support/diagnostics-schema.json",
    "meeting_lab/fusion.py","meeting_lab/nemotron.py","meeting_lab/voices.py"]) {
    fs.cpSync(path.join(root,item),path.join(source,item),{recursive:true});
  }
  const site = path.join(root, ".venv/Lib/site-packages");
  fs.writeFileSync(path.join(source,".runtime/python313._pth"),["python313.zip",".","..",site,""].join("\n"));
  for (const item of ["tinyasr-runtime","models/tinyasr-en-fa","models/tinyasr-fa"]) {
    if (fs.existsSync(path.join(assets,item)))
      fs.cpSync(path.join(assets,item),path.join(source,item),{recursive:true});
  }
}

const serverCode = `
from waitress import create_server
import app
from pathlib import Path
assert Path(app.__file__).resolve().parent == Path.cwd()
assert app.WINDOWS_PRODUCT
server=create_server(app.app,host="127.0.0.1",port=0,threads=8)
app.local_address="http://127.0.0.1:" + str(server.effective_port)
print(app.local_address,flush=True)
server.run()
`;

async function main(){
  let child,origin,token,browser,page;
  const errors=[];
  try {
    if(process.argv.includes("--packaged")){
      fs.mkdirSync(profile);
      execFileSync(path.join(assets,"AvaNevis.exe"),["--no-browser"],{
        env:{...process.env,WHISPER_PRODUCT_HOME:profile},stdio:"ignore",timeout:45000,windowsHide:true
      });
      [origin,token]=fs.readFileSync(path.join(profile,"endpoint"),"utf8").trim().split(/\r?\n/);
    } else {
      stage();
      token=randomUUID();
      child=spawn(path.join(source,".runtime/python.exe"),["-B","-u","-c",serverCode],{
        cwd:source, windowsHide:true, stdio:["ignore","pipe","inherit"],
        env:{...process.env, WHISPER_PRODUCT_HOME:profile, AVANEVIS_PILOT:"1", WHISPER_LAUNCH_TOKEN:token,
          WHISPER_PRODUCT_VERSION:version, WHISPER_REPORT_URL:""}
      });
      const signal=AbortSignal.timeout(20000);
      origin=await Promise.race([
        once(child.stdout,"data",{signal}).then(([d])=>d.toString().trim()),
        once(child,"exit",{signal}).then(()=>{throw Error("Server failed to start");})
      ]);
    }
    assert.match(origin,/^http:\/\/127\.0\.0\.1:\d+$/);
    browser=await chromium.launch({
      executablePath:process.env.WHISPER_QA_CHROME || "C:/Program Files/Google/Chrome/Application/chrome.exe",
      args:["--use-fake-ui-for-media-stream","--use-fake-device-for-media-stream","--use-file-for-fake-audio-capture="+audio]
    });
    page=await browser.newPage({viewport:{width:1250,height:835},acceptDownloads:true});
    page.on("pageerror",err=>errors.push(err.message));
    await page.route("**/*",route=>{
      const url=new URL(route.request().url());
      if(url.origin!==origin) return route.abort();
      if(url.pathname==="/api/update")return route.fulfill({json:{state:"current",current:version}});
      return route.continue();
    });
    await page.addInitScript(()=>{
      window.chrome??={};
      const bridge=window.chrome.webview=new EventTarget();
      bridge.postMessage=()=>{};
      window.finished=[];
      window.addEventListener("ava-live-result",event=>window.finished.push(event.detail));
    });
    const loc=sel=>page.locator(sel).first();
    const click=sel=>loc(sel).click();
    const shot=name=>page.screenshot({path:path.join(out,name+".png")});
    page.setDefaultTimeout(14000);
    await page.goto(origin+"/open?key="+token);
    if(await loc("#whats-new").isVisible())await click("#whats-new button[type=submit]");
    await click("#permissions-later");
    const capture=async()=>{
      await click("#open-live");
      await loc("#live-model").selectOption("tinyasr-en-fa");
      await click("#live-model-next");
      await loc("#live-device").waitFor();
      await click("#live-start");
      await loc("#live-meter.has-signal").waitFor({timeout:45000});
      await page.waitForTimeout(3600);
      await click("#live-finish");
      await loc("#result-name-dialog").waitFor({timeout:60000});
      await loc("#workspace-panel").waitFor();
      assert.equal(await loc("#live-card").isVisible(),false);
      assert.match(await loc("#result-name-title").innerText(),/ضبط/);
    };
    await capture();
    const title="آزمون صدای زنده";
    await loc("#result-name-input").fill(title);
    await shot("naming");
    await click("#result-name-form button[type=submit]");
    await loc("#result-name-dialog").waitFor({state:"hidden"});
    await page.waitForFunction(title=>document.querySelector("#result-title").textContent===title,title);
    const jobs=await (await page.request.get(origin+"/api/history")).json();
    assert.equal(jobs.length,1);
    assert.equal(jobs[0].title,title);
    const key=jobs[0].id;
    assert.equal((await page.evaluate(()=>finished[0].id)),key);
    const doc=await (await page.request.get(origin+"/api/jobs/"+key)).json();
    assert.equal(doc.history_title_pending,false);
    assert.equal(doc.live_recording,true);
    assert.equal(doc.media_available,true);
    assert(doc.transcript.trim().length>0);
    assert.equal(await loc("#transcript").inputValue(),doc.transcript);
    await page.waitForFunction(title=>document.querySelector("#workspace-tabs [role=tab]").innerText.includes(title),title);
    await shot("reader");
    for (const [selector,ext] of [["#media-download","wav"],["#download-md","md"]]) {
      const [dl]=await Promise.all([page.waitForEvent("download"),click(selector)]);
      assert.equal(dl.suggestedFilename(),title+"."+ext);
      const dest=path.join(out,"saved."+ext);
      await dl.saveAs(dest);
      const data=fs.readFileSync(dest);
      assert(data.length>0);
      if(ext==="wav")assert.equal(data.subarray(0,4).toString(),"RIFF");
      if(ext==="md")assert(data.toString().includes(doc.transcript.trim().split(" ")[0]));
    }
    console.log("PASS live naming, matching WAV and Markdown downloads, result, history and tab",version);
    await click("#workspace-tabs .close-tab");
    await loc("#open-live").waitFor();
    await capture();
    await click("#result-name-default");
    await loc("#result-name-dialog").waitFor({state:"hidden"});
    const again=await (await page.request.get(origin+"/api/history")).json();
    assert.equal(again.length,2);
    assert.equal(again[0].title,again[0].original_name);
    assert.equal(await page.evaluate(()=>finished.length),2);
    await page.reload();
    await loc("#open-history").waitFor();
    await click("#open-history");
    await page.locator("#history-list .history-title").filter({hasText:title}).click();
    await page.waitForFunction(title=>document.querySelector("#result-title").textContent===title,title);
    assert.equal(await loc("#result-name-dialog").isVisible(),false);
    assert.deepEqual(errors,[]);
    console.log("PASS second recording, explicit default, reopening by title, no repeat prompt");
  } catch(e) {
    console.error(out, errors, await page?.evaluate(()=>[...document.querySelectorAll("dialog[open],#result-title,#live-status,#workspace-error,#workspace-tabs")].map(el=>[el.id,el.hidden,el.innerText.slice(0,150)])).catch(()=>[]));
    await page?.screenshot({path:path.join(out,"failure.png")}).catch(()=>{});
    throw e;
  } finally {
    await page?.evaluate(()=>window.avaLive?.finishForExit()).catch(()=>{});
    if (!child && page) await page.request.post(origin+"/api/exit",{data:{confirmed:true}}).catch(()=>{});
    await browser?.close();
    child?.kill();
  }
}
main().catch(e=>{console.error(e);process.exitCode=1;});
