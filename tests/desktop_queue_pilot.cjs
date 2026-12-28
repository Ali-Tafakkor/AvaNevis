// Isolated end-to-end check of closing a running queue and saving both named results.
const fs=require("node:fs"),path=require("node:path"),assert=require("node:assert/strict");
const {execFileSync}=require("node:child_process");
const {chromium}=require("playwright-core");
(async()=>{
 const exe=path.resolve(process.argv[2]), sample=fs.readFileSync(process.argv[3]);
 const root=path.resolve("tmp/pilot210");fs.mkdirSync(root,{recursive:true});
 const profile=fs.mkdtempSync(path.join(root,"real-queue-"));
 execFileSync(exe,["--no-browser"],{env:{...process.env, WHISPER_PRODUCT_HOME:profile},stdio:"ignore",windowsHide:true,timeout:45000});
 const [base,key]=fs.readFileSync(path.join(profile,"endpoint"),"utf8").trim().split(/\r?\n/);
 assert.equal(new URL(base).hostname,"127.0.0.1");
 const browser=await chromium.launch({executablePath:"C:/Program Files/Google/Chrome/Application/chrome.exe"});
 const page=await browser.newPage({viewport:{width:1210,height:815},colorScheme:"light"});
 const errors=[],loc=q=>page.locator(q),click=q=>loc(q).first().click();
 page.on("pageerror",e=>errors.push(e.message));
 page.setDefaultTimeout(18000);
 await page.route("**/*",route=>{
   const r=route.request(), url=new URL(r.url());
   if(url.origin!==base)return route.abort();
   if(url.pathname==="/api/update")return route.fulfill({json:{state:"current"}});
   if(r.method()==="DELETE"||url.pathname.endsWith("/cancel")){errors.push("unexpected deletion");return route.abort()}
   return route.continue()
 });
 try {
   await page.goto(base+"/open?key="+encodeURIComponent(key));
   if(await loc("#whats-new").isVisible())await click("#whats-new button[type=submit]");
   await click("#permissions-later");
   await loc("#model").selectOption("tinyasr-en-fa");
   await loc("#file-input").setInputFiles(["a.wav","b.wav"].map(name=>({name,mimeType:"audio/wav",buffer:sample})));
   const submit=page.waitForResponse(r=>r.request().method()==="POST"&&r.url().endsWith("/api/batches"));
   await click("#submit-button");
   const start=await submit;assert.equal(start.status(),202);
   const batch=await start.json();assert.equal(batch.jobs.length,2);
   await loc("#workspaces #progress-card").waitFor();
   await click("#workspace-tabs .close-tab");
   await loc("#drop-zone").waitFor();
   await click("#open-history");
   await click("#batch-archive > summary");
   await click("#archive-"+batch.id+" button");
   const titles=["گفت‌وگوی نخست","گفت‌وگوی دوم"];
   for(const [idx,title] of titles.entries()) {
     await page.waitForFunction(id=>document.querySelector("#result-name-dialog[open]")?.dataset.jobId===id,batch.jobs[idx].id,{timeout:100000});
     await loc("#result-name-input").fill(title);
     await click("#result-name-form button[type=submit]");
   }
   await loc("#result-name-dialog").waitFor({state:"hidden"});
   await loc("#batch-files .queue-status").nth(1).click();
   await page.waitForFunction(t=>document.querySelector("#result-title").innerText===t,titles[1]);
   assert.ok((await loc("#transcript").inputValue()).trim().length);
   assert.ok(await loc("#result-audio").isVisible());
   await page.screenshot({path:path.join(profile,"result.png")});
   await click("#workspace-tabs .close-tab");await loc("#drop-zone").waitFor();
   const saved=await (await page.request.get(base+"/api/history")).json();
   assert.deepEqual(saved.map(r=>r.title).sort(),titles.slice().sort());
   for(const job of saved)assert.ok((await page.request.get(base+"/api/jobs/"+job.id+"/media")).ok());
   assert.deepEqual(errors,[]);
   console.log("PASS actual two-file Goya queue, close while running, reopen, title both files and verify audio + transcript",profile);
 }catch(e){
   await page.screenshot({path:path.join(profile,"error.png")});console.error(profile,errors);throw e
 }finally{
   await page.request.post(base+"/api/exit",{data:{confirmed:true}}).catch(()=>{});
   await browser.close();
 }
})().catch(e=>{console.error(e);process.exitCode=1});
