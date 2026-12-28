// Isolated test of the unpacked Pilot. Only generated or public test audio.
const assert=require("node:assert/strict");
const fs=require("node:fs");
const path=require("node:path");
const {execFileSync}=require("node:child_process");
const {chromium}=require("playwright-core");

(async () => {
  const folder=path.resolve(process.argv[2]);
  const audio=path.resolve("tmp/diar-study/sample101.wav");
  const program=path.join(folder,"{app}","AvaNevis.exe");
  const profile=path.join(folder,"qa");
  const id=fs.readFileSync(path.join(folder,"job-id.txt"),"utf8").trim();
  execFileSync(program,["--no-browser"],{env:{...process.env,WHISPER_PRODUCT_HOME:profile},stdio:"ignore"});
  const [address,token]=fs.readFileSync(path.join(profile,"endpoint"),"utf8").trim().split(/\r?\n/);
  const browser=await chromium.launch({executablePath:"C:/Program Files/Google/Chrome/Application/chrome.exe",
    args:["--use-fake-ui-for-media-stream","--use-fake-device-for-media-stream","--use-file-for-fake-audio-capture="+audio]});
  const page=await browser.newPage({viewport:{width:1100,height:760}});
  const errors=[];
  const url="/api/jobs/"+id+"/diarization";
  page.on("pageerror",e=>errors.push(e.message));
  await page.addInitScript(()=>{
    window.chrome??={}; window.chrome.webview=new EventTarget();
    window.bridge=[];
    window.chrome.webview.postMessage=data=>bridge.push(data);
    window.requestQuit=()=>chrome.webview.dispatchEvent(new MessageEvent("message",{data:{action:"desktop-exit"}}));
  });
  const click=s=>page.locator(s).first().click();
  try {
    await page.goto(address+"/open?key="+token);
    for (const j of await (await page.request.get(address+"/api/history")).json())
      if (j.status === "completed") await page.request.put(address+"/api/history/"+j.id+"/title",{data:{title:""}});
    await page.reload();
    await page.waitForFunction(()=>window.bridge.includes("desktop-ready"));
    await page.waitForTimeout(850);
    await page.evaluate(()=>document.querySelectorAll('dialog[open]').forEach(d=>d.close()));
    await page.evaluate(()=>window.requestQuit());
    await page.locator("#desktop-exit").waitFor();
    await page.locator("#desktop-exit").screenshot({path:path.join(folder,"exit.png")});
    await click("#desktop-hide");
    await page.waitForFunction(()=>window.bridge.includes("background-avanevis"));
    await click("#exit-product");
    await click("#desktop-stay");
    assert(!await page.locator("#desktop-exit").isVisible());
    await page.evaluate(async id=>{
      const job=await (await fetch('/api/jobs/'+id)).json();
      showResult(job,true);
    },id);
    await click("#view-conversation");
    const rowCount=await page.locator(".speaker-row").count();
    await page.locator(".speaker-row").first().waitFor();
    const read=async()=> (await page.request.get(address+url)).json();
    const original=await read();
    await click("#speaker-manage");
    await page.locator("#speaker-library").waitFor();
    const cards=page.locator("#speaker-cards input");
    assert(await cards.count()>=3);
    await cards.nth(0).check(); await cards.nth(1).check(); await cards.nth(2).check();
    await page.locator("#speaker-library").screenshot({path:path.join(folder,"speakers.png")});
    await click("#speaker-cards .text-button");
    await page.waitForFunction(()=>[...document.querySelectorAll("video,audio")].some(el=>!el.paused));
    await click("#speaker-combine");
    await page.locator("#speaker-library").waitFor({state:"hidden"});
    assert.equal((await read()).conversation.merges.length,original.conversation.merges.length+2);
    await click("#speaker-undo");
    await page.locator("#speaker-redo").waitFor();
    assert.equal((await read()).conversation.merges.length,original.conversation.merges.length);
    await click("#speaker-redo");
    await page.locator("#speaker-redo").waitFor({state:"hidden"});
    await click("#speaker-undo");
    await page.locator("#speaker-redo").waitFor();
    await click("#speaker-manage");
    await page.fill("#speaker-add-name","مهمان آزمایشی");
    await click("#speaker-add-form button");
    await page.locator("#speaker-library").waitFor({state:"hidden"});
    const beforeSplit=await page.locator(".speaker-row").count();
    await click(".speaker-row-actions button");
    await page.locator("#speaker-cut").waitFor();
    await click("#speaker-split-apply");
    await page.waitForFunction(n=>document.querySelectorAll(".speaker-row").length===n+1,beforeSplit);
    const marks=page.locator(".speaker-row-actions input");
    await marks.nth(0).check(); await marks.nth(1).check();
    await page.selectOption("#speaker-assignment",{label:"مهمان آزمایشی"});
    await click("#speaker-assign");
    await page.locator("#speaker-selection").waitFor({state:"hidden"});
    const updated=await read();
    const name=updated.conversation.speakers.find(p=>p.name==="مهمان آزمایشی");
    assert(updated.conversation.rows.slice(0,2).every(row=>row.speaker===name.id));
    assert.equal(updated.transcript,original.transcript);
    console.log("Exit choice, preview audio, bulk merge, undo/redo, add, split, multi-row edit pass.");
    await page.setViewportSize({width:375,height:735});
    await click("#speaker-manage");
    await page.locator("#speaker-library").waitFor();
    assert(await page.locator("#speaker-library").evaluate(el=>el.scrollWidth<=el.clientWidth+1));
    await click("#speaker-library-close");
    await page.setViewportSize({width:1100,height:760});
    await click("#open-conversion");
    await click("#open-live");
    if(await page.locator("#live-model-next").count()){
      await page.selectOption("#live-model","tinyasr-en-fa"); await click("#live-model-next");
    }
    await page.locator("#live-device").waitFor();
    await click("#live-start");
    await page.locator("#live-meter.has-signal").waitFor();
    await page.waitForTimeout(2700);
    await page.evaluate(()=>requestQuit());
    await page.locator("#desktop-mic-warning").waitFor();
    await click("#desktop-quit");
    await page.waitForFunction(()=>bridge.includes("close-avanevis"),null,{timeout:98000});
    assert.ok(!await page.evaluate(()=>window.avaLive.active));
    assert.deepEqual(errors,[]);
    const jobs=path.join(profile,"data/jobs");
    const saved=fs.readdirSync(jobs).map(i=>path.join(jobs,i,'job.json')).filter(f=>fs.existsSync(f)).map(f=>JSON.parse(fs.readFileSync(f,'utf8')));
    assert.ok(saved.some(job=>job.live_recording && job.status==='completed' && job.history_saved_at && job.duration_seconds>0));
    console.log("Synthetic mic finalization and persistence before desktop close pass.");
  } catch(e) {
    console.error("Errors",errors,await page.evaluate(()=>[...document.querySelectorAll('dialog[open], #conversation-feedback, #live-status, #desktop-exit-status')].map(el=>[el.id,el.hidden,el.innerText.slice(-150)])));
    await page.screenshot({path:path.join(folder,"failed.png")});
    throw e;
  } finally {
    await page.evaluate(async()=>{await window.avaLive?.finishForExit();}).catch(()=>{});
    await page.request.post(address+"/api/exit",{data:{confirmed:true}}).catch(()=>{});
    await browser.close();
  }
})().catch(e=>{console.error(e);process.exitCode=1;});
