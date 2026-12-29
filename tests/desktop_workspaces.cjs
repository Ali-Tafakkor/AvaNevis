// From project root, with playwright-core available:
// node tests/desktop_workspaces.cjs --platform windows [--exe <unpacked Pilot>]
// The real local server reads and writes a disposable history. Only the inference
// queue and unrelated remote services are simulated. No real microphone or user files.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync, spawn } = require("node:child_process");
const { randomUUID } = require("node:crypto");
const { once } = require("node:events");
const { parseArgs } = require("node:util");
const { chromium } = require("playwright-core");

const {values: args} = parseArgs({options: Object.fromEntries(
  ["platform","exe","out","python","browser"].map(name => [name,{type:"string"}])
)});
const platform = args.platform || ({win32:"windows", darwin:"macos", linux:"linux"})[process.platform];
assert.ok(["windows","macos","linux"].includes(platform));
const out = path.resolve(args.out || "tmp/pilot210/tabqa/" + platform);
fs.mkdirSync(out, {recursive:true});
const profile = fs.mkdtempSync(path.join(out,"profile-"));
const id = n => n.toString(16).padStart(32,"0");
const folder = job => path.join(profile,"data/jobs",job.id);
const jobs = [
  ["نشست طراحی محصول", "گام بعد، مرور نسخه آزمایشی است."],
  ["ضبط زنده، مرور هفتگی تیم", "این متن با میکروفون ضبط شده است. بله بله بله بله بله"],
  ["گفت‌وگو با همکاران درباره برنامه‌های آینده و مرور تصمیم‌های هفته گذشته " + "A".repeat(25), "زمان تحویل 👋\n" + "دوباره، ".repeat(9) + "دوباره بررسی می‌کنیم."],
  ["یادداشت اول", "جلسه امروز ساعت نه آغاز شد.", id(100), 0],
  ["یادداشت دوم", "جلسه دوم حدود نیم ساعت طول کشید.", id(100), 1],
  ["گزارش سوم", "صف جدید و مستقل.", id(101), 0],
  ["ضبط سکوت", ""],
].map(([title, transcript, batch_id, batch_index], i) => ({
  id:id(i+1), batch_id, batch_index, status:"completed", stage:"تکمیل شد", progress:100,
  requested_model:"tinyasr-en-fa", requested_language:"fa", detected_language:"fa",
  history_title:title, original_name:"voice-" + i + ".wav", history_title_pending:false,
  created_at:new Date(Date.UTC(2026,11,28-i)).toISOString(),
  history_saved_at:new Date(Date.UTC(2026,11,28-i)).toISOString(), live_recording:i===1 || i===6,
  transcript, duration_seconds:10, processed_seconds:10, eta_seconds:0, preview:transcript,
  error:null, segments:[{text:transcript,start:0,end:10}], transcription_seconds:2
}));
jobs[0].segments[0].stream_recovered = true;

function seed() {
  // 10 seconds of mono PCM silence. Each result gets its own media endpoint.
  const wave = Buffer.alloc(44+16000*10);
  wave.write("RIFF"); wave.writeUInt32LE(wave.length-8,4); wave.write("WAVEfmt ",8);
  wave.writeUInt32LE(16,16); wave.writeUInt16LE(1,20); wave.writeUInt16LE(1,22);
  wave.writeUInt32LE(8000,24); wave.writeUInt32LE(16000,28); wave.writeUInt16LE(2,32);
  wave.writeUInt16LE(16,34); wave.write("data",36); wave.writeUInt32LE(wave.length-44,40);
  for (const job of jobs) {
    fs.mkdirSync(folder(job), {recursive:true});
    fs.writeFileSync(path.join(folder(job),"job.json"),JSON.stringify(job));
    fs.writeFileSync(path.join(folder(job),"input.wav"),wave);
  }
  return wave;
}

// Switching template flags exercises the shared GUI, not the native macOS/Linux launcher.
const source = [
  "import app,sys",
  "from waitress import create_server",
  "p=sys.argv[1]",
  "app.WINDOWS_PRODUCT,app.MACOS_PRODUCT,app.LINUX_PRODUCT=p=='windows',p=='macos',p=='linux'",
  "server=create_server(app.app,host='127.0.0.1',port=0,threads=8)",
  "app.local_address='http://127.0.0.1:'+str(server.effective_port)",
  "print(app.local_address,flush=True)",
  "server.run()"
].join("\n");

async function launch() {
  const env = {...process.env, WHISPER_PRODUCT_HOME:profile, AVANEVIS_PILOT:"1"};
  if (args.exe) {
    execFileSync(path.resolve(args.exe), ["--no-browser"], {env, stdio:"ignore", timeout:45000, windowsHide:true});
    const [base,token] = fs.readFileSync(path.join(profile,"endpoint"),"utf8").trim().split(/\r?\n/);
    return {base,token};
  }
  const token = randomUUID();
  const child = spawn(args.python || (process.platform==="win32"?".runtime/python.exe":"python3"),
    ["-B","-c",source,platform], {env:{...env,WHISPER_LAUNCH_TOKEN:token},stdio:["ignore","pipe","inherit"],windowsHide:true});
  const signal = AbortSignal.timeout(20000);
  try {
    const base = await Promise.race([
      once(child.stdout,"data",{signal}).then(([data])=>data.toString().trim()),
      once(child,"exit",{signal}).then(()=>{throw Error("Server failed to start");}),
    ]);
    return {base,token,child};
  } catch (error) { child.kill(); throw error; }
}

async function exercise(page, base, token, wave) {
  const issues = [];
  let queue = 0, processing = false;
  page.setDefaultTimeout(9000);
  page.on("pageerror",error=>issues.push(error.message));
  page.on("response",response=>{
    if (response.status()>=400) issues.push(response.status()+" "+new URL(response.url()).pathname);
  });
  await page.route("**/*",async route=>{
    const request = route.request(), url = new URL(request.url()), api = url.pathname;
    if (url.origin !== base) return route.abort();
    if (request.method()==="DELETE" || api.endsWith("/cancel")) {
      issues.push("Unexpected destructive request "+api);
      return route.fulfill({status:403});
    }
    if (api.startsWith("/api/reports/")) return route.fulfill({json:{items:[],count:0}});
    if (api==="/api/update") return route.fulfill({json:{state:"current"}});
    if (api==="/api/system") {
      const result = await (await route.fetch()).json();
      // The upload action must also be testable on a machine without model weights.
      const model = result.models.find(m=>m.key==="tinyasr-en-fa");
      Object.assign(model,{available:true,languages:{fa:true}});
      result.default_model=model.key;
      return route.fulfill({json:result});
    }
    if (api==="/api/batches" && request.method()==="POST") {
      const batch = id(100+queue++);
      const members = jobs.filter(j=>j.batch_id===batch);
      processing = queue===1;
      return route.fulfill({status:202,json:{id:batch,jobs:members.map(pending)}});
    }
    if (processing && api==="/api/batches/"+id(100)) {
      return route.fulfill({json:{id:id(100),jobs:jobs.slice(3,5).map(pending)}});
    }
    return route.continue();
  });
  function pending(job) {
    return processing ? {...job,status:"queued",stage:"در صف پردازش",progress:0,preview:"",history_saved_at:null} : job;
  }

  const get = selector=>page.locator(selector);
  const tabs = get("#workspace-tabs .document-tab");
  const selected = get('#workspace-tabs [role="tab"][aria-selected="true"]');
  const media = get("#result-audio");
  const click = selector=>get(selector).click();
  async function capture(name) {
    await page.evaluate(()=>document.fonts.ready);
    await page.screenshot({path:path.join(out,name+".png"),animations:"disabled",caret:"hide"});
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+2), name+" has horizontal page overflow");
    if (await selected.isVisible()) {
      const visible = await selected.evaluate(el => {
        const box = el.closest(".document-tab").getBoundingClientRect();
        const row = el.closest("#workspace-tabs").getBoundingClientRect();
        return box.left >= row.left - 2 && box.right <= row.right + 2;
      });
      if (!visible) issues.push(name+" has clipped active tab");
    }
  }
  async function verifyResult(job, text=job.transcript) {
    await get("#workspaces").waitFor();
    await get("#result-card").waitFor();
    await page.waitForFunction(jobId=>document.querySelector("#result-audio")?.src.endsWith("/"+jobId+"/media"),job.id);
    assert.equal(await get("#transcript").inputValue(),text);
    assert.equal(await get("#result-title").textContent(),job.history_title);
    assert.equal(await get("#drop-zone").isVisible(),false);
    assert.equal(await selected.count(),1);
    assert.ok((await get("#download-pdf").getAttribute("href")).includes(job.id));
    await media.waitFor();
  }
  async function history(job,text) {
    await click("#open-history");
    await get("#history-list .history-title").filter({hasText:job.history_title}).click();
    await verifyResult(job,text);
  }
  async function submit(rows) {
    await click("#open-conversion");
    await get("#drop-zone").waitFor();
    await get("#file-input").setInputFiles(rows.map(j=>({name:j.original_name,mimeType:"audio/wav",buffer:wave})));
    await click("#submit-button");
    await get("#batch-card").waitFor();
  }
  async function home() {
    await get("#drop-zone").waitFor();
    assert.equal(await get("#result-card").isVisible(),false);
    assert.equal(await get("#batch-card").isVisible(),false);
    assert.equal(await get("#workspaces").isVisible(),false);
  }
  const closeActive = () => tabs.filter({has:get('[role="tab"][aria-selected="true"]')}).locator(".close-tab").click();
  const switchTab = name => tabs.filter({hasText:name}).locator('[role="tab"]').click();

  await page.goto(base+"/open?key="+encodeURIComponent(token));
  if (await get("#whats-new").isVisible()) await click("#whats-new button[type=submit]");
  if (await get("#permissions-dialog").isVisible()) await click("#permissions-later");
  await home();
  assert.equal(await tabs.count(),0);
  await history(jobs[6]);
  assert.ok((await get("#result-warning").textContent()).includes("صدای ضبط‌شده در تاریخچه"));
  assert.equal(await get("#copy-button").isDisabled(),true);
  assert.equal(await get("#plain-downloads").isVisible(),false);
  await get("#transcript").fill("متن دستی");
  assert.equal(await get("#result-warning").isVisible(),false);
  assert.equal(await get("#copy-button").isEnabled(),true);
  assert.equal(await get("#plain-downloads").isVisible(),true);
  await closeActive();
  await home();
  await history(jobs[6],"متن دستی");
  await closeActive();
  await home();
  await history(jobs[0]);
  assert.ok((await get("#result-warning").textContent()).includes("بازیابی متن"));
  assert.equal(await tabs.count(),1);
  await media.evaluate(el=>{el.muted=true;return el.play();});
  assert.equal(await media.evaluate(el=>el.paused),false);
  await click("#open-conversion");
  await home();
  assert.equal(await media.evaluate(el=>el.paused),true);
  assert.equal(await tabs.count(),1);
  await click("#open-workspaces");
  await verifyResult(jobs[0]);
  await history(jobs[0]);
  assert.equal(await tabs.count(),1,"duplicate history tab");
  await media.evaluate(el=>{el.currentTime=4;});
  const atBookmark = () => page.waitForFunction(()=>{
    const el = document.getElementById("result-audio");
    return el.readyState>=1 && el.paused && !el.seeking && Math.abs(el.currentTime-4)<0.05;
  });
  await atBookmark();
  const revised = "این اصلاح هنگام تعویض زبانه ذخیره می‌شود.";
  const saved = page.waitForResponse(r=>r.url().endsWith("/"+jobs[0].id+"/transcript") && r.request().method()==="PUT");
  await get("#transcript").fill(revised);
  await history(jobs[1]);
  assert.equal(await get("#result-warning").isVisible(),false);
  assert.equal(await get("#select-repetition").isVisible(),false);
  assert.ok((await saved).ok());
  assert.equal(await tabs.count(),2);
  assert.equal(await media.evaluate(el=>el.paused),true);
  await selected.press("ArrowRight");
  assert.equal(await tabs.nth(0).locator("[role=tab]:focus").count(),1);
  await verifyResult(jobs[1]);
  await page.keyboard.press("Enter");
  await verifyResult(jobs[0],revised);
  await atBookmark();
  await capture("history-tabs");
  await history(jobs[2]);
  assert.equal(await tabs.count(),3);
  await page.setViewportSize({width:390,height:800});
  await page.emulateMedia({colorScheme:"dark"});
  await capture("narrow-long-title");
  await click("#select-repetition");
  const range = await get("#transcript").evaluate(el=>el.value.slice(el.selectionStart,el.selectionEnd));
  assert.equal(range, "دوباره، ".repeat(9) + "دوباره");
  assert.equal(await get("#transcript").inputValue(),jobs[2].transcript);
  const finalEdit = "این متن حتی پس از بستن زبانه باقی می‌ماند.";
  const closedSaved = page.waitForResponse(r=>r.url().endsWith("/"+jobs[2].id+"/transcript") && r.request().method()==="PUT");
  await get("#transcript").fill(finalEdit);
  assert.equal(await get("#select-repetition").isVisible(),false);
  await closeActive();
  assert.ok((await closedSaved).ok());
  await page.waitForFunction(()=>document.querySelectorAll(".document-tab").length===2);
  await history(jobs[2],finalEdit);
  await page.setViewportSize({width:1260,height:820});
  await submit(jobs.slice(3,5));
  await get("#progress-card").waitFor();
  assert.equal(await tabs.count(),4);
  await capture("queued");
  await switchTab(jobs[1].history_title);
  await verifyResult(jobs[1]);
  processing=false;
  await tabs.nth(3).locator('[role="tab"]').click();
  await verifyResult(jobs[3]);
  await get("#batch-files .queue-status").nth(1).click();
  await verifyResult(jobs[4]);
  await submit(jobs.slice(5,6));
  await verifyResult(jobs[5]);
  assert.equal(await tabs.count(),5);
  await capture("two-queues");
  await page.reload();
  await verifyResult(jobs[5]);
  await tabs.nth(0).getByText(jobs[0].history_title,{exact:true}).waitFor();
  await tabs.nth(3).getByText(jobs[3].history_title,{exact:true}).waitFor();
  assert.equal(await tabs.count(),5);
  assert.ok(await page.evaluate(()=>history.state.open.every(item=>Object.keys(item).every(k=>["batch","job"].includes(k)))));
  await tabs.nth(3).locator('[role="tab"]').click();
  await verifyResult(jobs[4]);
  assert.equal(await get("#batch-files .queue-status").count(),2);
  await page.setViewportSize({width:390,height:800});
  await capture("narrow-queue");
  await tabs.nth(1).locator(".close-tab").click();
  await page.waitForFunction(()=>document.querySelectorAll(".document-tab").length===4);
  await verifyResult(jobs[4]);
  for (let count=4;count>0;--count) {
    await closeActive();
    await page.waitForFunction(n=>document.querySelectorAll(".document-tab").length===n,count-1);
  }
  await home();
  await get("#open-workspaces").waitFor({state:"hidden"});
  await capture("closed");
  await click("#open-history");
  await page.waitForFunction(n=>document.querySelectorAll("#history-list .history-title").length===n,jobs.length);
  if (!await get("#batch-archive").evaluate(el=>el.open)) await click("#batch-archive > summary");
  await click("#archive-"+id(100)+" button");
  await verifyResult(jobs[3]);
  assert.equal(await get("#batch-files .queue-status").count(),2);
  await history(jobs[4]);
  assert.equal(await tabs.count(),1,"duplicate tab for member of open queue");
  const cleared = page.waitForResponse(r=>r.url().endsWith("/api/workspace") &&
    r.request().method()==="PUT" && r.request().postDataJSON().batch===null &&
    r.request().postDataJSON().job===null);
  await selected.press("Delete");
  await home();
  assert.ok((await cleared).ok());
  await page.reload();
  await home();
  assert.equal(await tabs.count(),0);
  for (const [i,text] of [[0,revised],[2,finalEdit]]) {
    const data = await (await page.request.get(base+"/api/jobs/"+jobs[i].id)).json();
    assert.equal(data.transcript,text);
    assert.ok(data.media_available);
  }
  for (const job of jobs) {
    assert.ok(fs.existsSync(path.join(folder(job),"input.wav")));
    assert.ok(fs.existsSync(path.join(folder(job),"job.json")));
  }
  assert.equal(queue,2);
  assert.deepEqual(issues,[]);
  console.log("PASS",platform,"isolated history, media, edits, concurrent tabs, queue selection, non-destructive close and responsive layout",out);
}

(async()=>{
  const wave = seed();
  const {base,token,child}=await launch();
  let browser,page;
  try {
    assert.ok(["localhost","127.0.0.1"].includes(new URL(base).hostname));
    browser=await chromium.launch({executablePath:args.browser || (process.platform==="win32" ? "C:/Program Files/Google/Chrome/Application/chrome.exe" : undefined)});
    page=await browser.newPage({viewport:{width:1250,height:800},colorScheme:"light",reducedMotion:"reduce",serviceWorkers:"block"});
    await exercise(page,base,token,wave);
  } catch (error) {
    await page?.screenshot({path:path.join(out,"failed.png")}).catch(()=>{});
    throw error;
  } finally {
    child?.kill();
    if (args.exe && page) await page.request.post(base+"/api/exit",{data:{confirmed:true}}).catch(()=>{});
    await browser?.close();
  }
})().catch(error=>{console.error(error);process.exitCode=1;});
