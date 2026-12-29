// From the repository root with playwright-core available:
// node tests/desktop_design_qa.cjs --platform windows --out tmp/design-qa
// --exe <unpacked Pilot> or --url <isolated QA server> replaces the source server.
// The URL option must point to a disposable server: preferences and permissions are saved.
const assert = require("node:assert/strict");
const { spawn, execFileSync } = require("node:child_process");
const { randomUUID } = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const { once } = require("node:events");
const { parseArgs } = require("node:util");
const { chromium } = require("playwright-core");

const { values: args } = parseArgs({ options: Object.fromEntries(
  ["platform", "exe", "url", "out", "width", "height", "python", "browser"].map(k => [k, {type:"string"}])
) });
const out = path.resolve(args.out || "tmp/design-qa");
const desktop = { width: Number(args.width || 1366), height: Number(args.height || 850) };
const narrow = { width: 390, height: 800 };
const platform = args.platform || ({win32:"windows", darwin:"macos", linux:"linux"})[process.platform];
assert.ok(["windows", "linux", "macos"].includes(platform));
assert.ok(!args.url || !args.exe);
fs.mkdirSync(out, { recursive: true });

// Switch Jinja platform branches for QA. This is not a native macOS/Linux runtime test.
const source = `
import app, os, sys
from waitress import create_server
p = sys.argv[1]
from pathlib import Path
profile = Path(os.environ["WHISPER_PRODUCT_HOME"])
assert profile.name.startswith("profile-")
fixture = profile / "models" / "tinyasr-ar"
fixture.mkdir(parents=True, exist_ok=False)
(fixture / "ar.tzf.gz").write_bytes(b"incomplete")
app.model_setup.paths["tinyasr-ar"] = fixture
app.WINDOWS_PRODUCT, app.MACOS_PRODUCT, app.LINUX_PRODUCT = p == "windows", p == "macos", p == "linux"
app.RIZEH_PRODUCT = p in ("windows", "macos")
if app.RIZEH_PRODUCT:
    app.model_setup.paths[app.SHENAVA_RIZEH_PACKAGE] = app.MODELS_DIR / app.SHENAVA_RIZEH_PACKAGE
else:
    app.model_setup.paths.pop(app.SHENAVA_RIZEH_PACKAGE, None)
server = create_server(app.app, host="127.0.0.1", port=0, threads=8)
app.local_address = "http://127.0.0.1:" + str(server.effective_port)
print(app.local_address, flush=True)
server.run()
`;

async function server() {
  if (args.url) return { url: new URL(args.url) };
  const profile = fs.mkdtempSync(path.join(out, "profile-"));
  const env = {...process.env, WHISPER_PRODUCT_HOME: profile, AVANEVIS_PILOT:"1"};
  let base, token, child;
  if (args.exe) {
    execFileSync(path.resolve(args.exe), ["--no-browser"], {env, stdio:"ignore", timeout:45000, windowsHide:true});
    [base, token] = fs.readFileSync(path.join(profile, "endpoint"), "utf8").trim().split(/\r?\n/);
  } else {
    token = randomUUID();
    const python = args.python || (process.platform === "win32" ? ".runtime/python.exe" : "python3");
    child = spawn(python, ["-B", "-c", source, platform], {
      env: {...env, WHISPER_LAUNCH_TOKEN:token}, stdio:["ignore","pipe","inherit"], windowsHide:true,
    });
    const signal = AbortSignal.timeout(20000);
    try {
      base = await Promise.race([
        once(child.stdout, "data", {signal}).then(([data]) => data.toString().trim()),
        once(child, "exit", {signal}).then(() => { throw Error("Source server exited before startup"); }),
      ]);
    } catch (error) { child.kill(); throw error; }
  }
  return { url:new URL("/open?key=" + encodeURIComponent(token), base), child };
}

const jobs = ["گفت‌وگو دربارهٔ طراحی محصول", "گزارش جلسهٔ هفتگی تیم", "یادداشت صوتی"].map((title, i) => ({
  id:"qa-file-" + i, status:"completed", history_title:title, title, original_name:["مصاحبه.wav","Weekly-planning.mp3","گفتار.m4a"][i],
  history_saved_at:i === 1 ? "invalid date" : "2026-12-2" + (8-i) + "T08:30:00Z", duration_seconds:150 + i, transcription_seconds:7,
  model_label:"گویا", requested_model:"tinyasr-en-fa", detected_language:"fa", live_recording:i === 2,
  transcript:"امروز می‌خواهیم دربارهٔ تجربهٔ استفاده از نرم‌افزار صحبت کنیم.\n\nبهتر است از مهم‌ترین کاری شروع کنیم که کاربر هر روز انجام می‌دهد.",
}));

async function fixtures(page, origin) {
  await page.route("**/*", route => {
    const url = new URL(route.request().url()), uri = url.pathname;
    if (url.origin !== origin) return route.abort();
    const respond = json => route.fulfill({ json });
    if (uri === "/api/update") return respond({state:"current", message:"برنامه به‌روز است."});
    if (uri.startsWith("/api/reports/")) return respond({items:[],count:0});
    if (uri === "/api/history") return respond(url.searchParams.get("mode") === "direct"
      ? jobs.map((row, i) => ({...row, direct_application:"ویرایشگر " + i})) : jobs);
    if (uri.startsWith("/api/jobs/")) return respond(jobs.find(j => uri === "/api/jobs/" + j.id) || {});
    if (uri === "/api/workspace") return route.fulfill({status:204});
    if (!args.exe && !args.url && uri === "/api/setup/backup") return route.continue();
    if (!["GET", "HEAD"].includes(route.request().method()) && !["/api/permissions", "/api/theme"].includes(uri))
      return route.abort();
    return route.continue();
  });
  if (platform === "windows") await page.addInitScript(() => {
    window.chrome ??= {};
    const bridge = window.chrome.webview = new EventTarget();
    bridge.postMessage = message => {
      if (["direct-ready", "direct-settings"].includes(message.action))
        bridge.dispatchEvent(new MessageEvent("message", { data:{
          action:"direct-settings", enabled:false, tray:true, hotkey:true, keys:[17,16,121], model:"tinyasr-en-fa",
        } }));
    };
  });
}

async function review(page, url) {
  const errors = [], warnings = new Set();
  const find = id => page.locator(id).first();
  const click = id => find(id).click();
  const settings = () => click("[data-open-models]:visible");
  const closeSettings = () => click("#models .sidebar-close");
  const section = name => '[data-settings-section="' + name + '"]';
  const choice = value => '[data-theme-choice="' + value + '"]';
  const theme = (mode, actual) => find('html[data-theme-mode="' + mode + '"][data-theme="' + actual + '"]').waitFor({state:"attached"});
  page.setDefaultTimeout(6500);
  page.on("pageerror", e => errors.push(e.message));
  page.on("console", event => {
    if (event.type() === "error" && /content security policy/i.test(event.text())) errors.push("CSP blocked a required resource");
  });
  async function checkModelSurfaces(mode) {
    // Sample the actual selected theme in Chromium. Guard separators and text
    // against every shared solid surface, including expanded nested groups.
    const contrasts = await page.evaluate(() => {
      const style = getComputedStyle(document.documentElement);
      function luminance(key) {
        const hex = style.getPropertyValue("--" + key).trim();
        if (!/^#[a-f0-9]{3}([a-f0-9]{3})?$/i.test(hex)) throw Error("Unexpected theme color " + key);
        const rgb = hex.length === 4 ? hex.slice(1).replace(/./g,"$&$&") : hex.slice(1);
        const [r,g,b] = rgb.match(/../g).map(value => parseInt(value,16) / 255)
          .map(c => c <= .04045 ? c / 12.92 : ((c+.055)/1.055)**2.4);
        return .2126*r + .7152*g + .0722*b;
      }
      const results = [];
      for (const surface of ["panel","soft","raised","field","well","tint","detail","detail-header"]) {
        for (const color of ["line","rim","text","muted","accent"]) {
          const a = luminance(surface), b = luminance(color);
          results.push({surface,color,ratio:(Math.max(a,b)+.05)/(Math.min(a,b)+.05)});
        }
      }
      return results;
    });
    for (const {surface,color,ratio} of contrasts) {
      const minimum = ["line","rim"].includes(color) ? 3 : 4.5;
      assert.ok(ratio >= minimum, mode + " " + color + " on " + surface + " scored " + ratio);
    }
    const card = find("#settings-models .model-option");
    const summary = card.locator(":scope > summary");
    if (!await card.evaluate(el => el.open)) await summary.click();
    const languages = card.locator(".settings-fold").first();
    if (await languages.evaluate(el => el.open)) await languages.locator("summary").click();
    await find("#settings-models").evaluate(el => { el.scrollTop=0; });
    const [base, heading, content, field] = await page.evaluate(() => [
      "#models", ".model-option[open] > summary", ".model-option[open]", "#goya-base"
    ].map(s => getComputedStyle(document.querySelector(s)).backgroundColor));
    assert.notEqual(base,content);
    assert.notEqual(heading,content);
    assert.notEqual(field,content);
    assert.notEqual(content, "rgba(0, 0, 0, 0)");
    const rizeh = page.locator('#settings-models [data-model="shenava-rizeh-v1.6"]');
    assert.equal(await rizeh.count(), platform === "linux" ? 0 : 1);
    if (platform !== "linux") {
      assert.equal(await rizeh.locator('[data-source="github"]').count(), 1);
      assert.equal(await rizeh.locator('[data-source="online"]').count(), 0);
      assert.equal(await rizeh.locator("a").getAttribute("href"),
        "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Rizeh-v1.6-TinyASR.zip");
    }
    assert.equal(await page.locator("#settings-models .storage-path + a").count(),0);
    assert.equal(await page.getByText("بسته‌های مدل در گیت‌هاب",{exact:true}).count(),0);
    await capture("models-open-" + mode);
    await languages.locator("summary").click();
    const arabic = page.locator('#settings-models [data-model="tinyasr-ar"]');
    assert.equal(await arabic.locator('[data-source="online"]').textContent(), "دانلود عربی");
    if (await arabic.getAttribute("data-ready") === "false") {
      assert.equal(await arabic.locator('[data-source="upload"]').count(), 1);
      assert.equal(await arabic.locator('input[accept=".zip"]').count(), 1);
    }
    await capture("models-language-" + mode);
  }
  async function checkBackup() {
    const key = platform === "linux" ? "shenava-koochik" : "shenava-rizeh-v1.6";
    const group = page.locator('[data-model="' + key + '"]');
    const card = page.locator(".model-option").filter({has:group});
    if (!await card.evaluate(el => el.open)) await card.locator(":scope > summary").click();
    const primary = group.locator('[data-source="github"]');
    assert.equal(await group.locator('[data-source="online"]').count(), 0);
    if (await primary.isDisabled()) {
      assert.equal(await group.getAttribute("data-ready"), "true");
      assert.ok(await group.locator("a.model-source").isVisible());
      return;
    }
    await primary.scrollIntoViewIfNeeded();
    assert.ok(await primary.isVisible());
    await capture("models-shenava");
    const setup = uri => uri.origin === url.origin && uri.pathname === "/api/setup";
    const sources = [];
    let response = {state:"idle"};
    await page.route(setup, route => {
      const request = route.request(), params = new URL(request.url()).searchParams;
      const post = request.method() === "POST";
      if (post) {
        sources.push([params.get("key"),params.get("source")]);
        response = {key,source:params.get("source"),state:"error",diagnostic_phase:"transfer",
          message:"دریافت ناموفق بود.",retryable:false,progress:0,total:100,received:0};
      }
      return route.fulfill({status:post?202:200,json:response});
    });
    try {
      assert.equal(await find("#setup-alternate").isVisible(),false);
      await primary.click();
      await find("#setup-alternate").waitFor();
      assert.deepEqual(sources,[[key,"github"]]);
      await Promise.all([page.waitForResponse(r=>r.request().method()==="GET" && r.url().endsWith("/api/setup")),
        click("#setup-alternate")]);
      assert.deepEqual(sources,[[key,"github"],[key,"online"]]);
      await find("#setup-alternate").waitFor({state:"hidden"});
      await click("#setup-dismiss");
    } finally { await page.unroute(setup); }
  }
  async function checkRepair() {
    if (args.url || args.exe) return;
    const arabic = page.locator('#settings-models [data-model="tinyasr-ar"]');
    const backup = arabic.locator("[data-backup]");
    const upload = arabic.locator('[data-source="upload"]');
    assert.ok(await upload.isDisabled());
    await backup.click();
    await click('#confirm-dialog [value="cancel"]');
    assert.ok(await upload.isDisabled());
    await backup.click();
    const [reply] = await Promise.all([
      page.waitForResponse(r=>r.url().endsWith("/api/setup/backup")),
      click("#confirm-submit")
    ]);
    assert.equal(reply.status(),200);
    await backup.waitFor({state:"detached"});
    assert.ok(await upload.isEnabled());
    assert.match(await arabic.locator("[data-repair-message] bdi").textContent(),/^tinyasr-ar[.]backup-[a-f0-9]{12}$/);
    await capture("models-repair");
  }
  page.on("response", r => { if (r.status() >= 400) errors.push(r.status() + " " + new URL(r.url()).pathname); });

  async function capture(name) {
    const filename = path.join(out, name + ".png");
    await page.evaluate(() => document.fonts.ready);
    await page.screenshot({path:filename, animations:"disabled", caret:"hide"});
    const report = await page.evaluate(() => {
      const failures = [], clips = [];
      const focus = [...document.querySelectorAll("dialog[open]")].at(-1) || document.documentElement;
      if (focus.scrollWidth > focus.clientWidth + 2) failures.push("root scroll width " + focus.scrollWidth + "/" + focus.clientWidth);
      const scan = "section,nav,form,header,fieldset,h1,h2,h3,p,label,button,summary,small,select,input,textarea,.queue-row";
      for (const el of focus.querySelectorAll(scan)) {
        const rect = el.getBoundingClientRect();
        if (rect.width < 5 || rect.height < 5 || getComputedStyle(el).visibility === "hidden") continue;
        if (el.checkVisibility && !el.checkVisibility({contentVisibilityAuto:true})) continue;
        const closed = el.parentElement?.closest("details:not([open])");
        if (closed && !closed.querySelector(":scope > summary")?.contains(el)) continue;
        const label = el.id || el.className || el.tagName + " " + el.innerText?.trim().slice(0, 24);
        const overflow = el.scrollWidth - el.clientWidth;
        if (overflow > 3 && !el.matches("input,textarea,select") && getComputedStyle(el).textOverflow !== "ellipsis")
          clips.push(label + " +" + overflow);
        if (rect.left < -2 || rect.right > innerWidth + 2) {
          let parent = el.parentElement;
          while (parent && parent !== focus && !["auto","scroll"].includes(getComputedStyle(parent).overflowX)) parent = parent.parentElement;
          if (!parent || parent === focus) failures.push(label + " outside viewport");
        }
      }
      return {failures, clips};
    });
    for (const failure of report.failures) errors.push(name + ": " + failure);
    if (report.clips.length) warnings.add(name + " check text fit: " + report.clips.join(", "));
  }

  async function onboard() {
    if (await find("#whats-new").isVisible()) {
      await capture("whats-new");
      await click("#whats-new button[type=submit]");
    }
    if (await find("#permissions-dialog").getAttribute("data-reviewed") !==
        await find("#permissions-dialog").getAttribute("data-version")) {
      await find("#permissions-dialog").waitFor();
      await capture("permissions");
      await click("#permissions-later");
      await find("#permissions-dialog").waitFor({state:"hidden"});
    }
  }

  async function setTheme(mode, actual) {
    const saved = page.waitForResponse(r => r.url().endsWith("/api/theme") && r.request().method() === "POST");
    await click(choice(mode));
    assert.ok((await saved).ok(), "theme did not persist");
    await theme(mode, actual);
    assert.equal(await find(choice(mode)).getAttribute("aria-pressed"), "true");
  }

  async function navigate(size) {
    await click("#open-history");
    await find("#history-list .history-title").waitFor();
    assert.equal(await page.locator("#history-list > li").count(), jobs.length);
    assert.equal(await page.locator("#history-list > li").filter({hasText:"تاریخ نامشخص"}).count(), 1);
    if (platform === "windows") {
      await find("#direct-history-list > li").waitFor({state:"attached"});
      assert.equal(await page.locator("#direct-history-list > li").count(), jobs.length);
      assert.equal(await page.locator("#direct-history-list > li").filter({hasText:"تاریخ نامشخص"}).count(), 1);
    }
    await capture(size + "-history");
    await find("#history-search").fill("محصول");
    const count = () => page.locator("#history-list > li:visible").count();
    assert.equal(await count(), 1);
    await find("#history-search").fill("");
    await find("#history-filter").selectOption("live");
    assert.equal(await count(), 1);
    await find("#history-filter").selectOption("all");
    assert.equal(await count(), jobs.length);
    if (platform === "windows") {
      await click("#open-direct-typing");
      await find("#direct-typing").waitFor();
      await capture(size + "-direct");
      await click("#direct-change-key");
      await find("#direct-shortcut-dialog").waitFor();
      await capture(size + "-shortcut");
      await click("#direct-shortcut-cancel");
    }
    await click("#open-conversion");
    await find("#conversion-content").waitFor();
    const accept = await find("#file-input").getAttribute("accept");
    assert.equal(new Set(accept.split(",")).size, 16);
    // Drop an unrecognized file and an empty one next to a valid uppercase extension.
    // Simulate the size boundary without allocating a ten-gigabyte Blob.
    const prevented = await page.evaluate(() => {
      const transfer = new DataTransfer();
      transfer.items.add(new File(["x"], "notes.txt"));
      transfer.items.add(new File([], "خالی.wav"));
      transfer.items.add(new File(["x"], "معتبر.OGA"));
      const drop = target => !target.dispatchEvent(new DragEvent("drop", {
        bubbles:true, cancelable:true, dataTransfer:transfer,
      }));
      return [drop(document.body), drop(document.querySelector("#drop-zone"))];
    });
    assert.deepEqual(prevented, [true, true]);
    assert.deepEqual(await page.locator("#selected-files strong").allTextContents(), ["معتبر.OGA"]);
    assert.match(await find("#upload-error").innerText(), /notes\.txt.*خالی/);
    await page.evaluate(() => {
      const big = new File(["x"], "بزرگ.mkv");
      Object.defineProperty(big, "size", {value:10*1024**3});
      const transfer = new DataTransfer();
      transfer.items.add(big);
      document.querySelector("#drop-zone").dispatchEvent(new DragEvent("drop", {
        bubbles:true, cancelable:true, dataTransfer:transfer,
      }));
    });
    assert.match(await find("#upload-error").innerText(), /۱۰ گیگابایت/);
    assert.equal(await find("#submit-button").isDisabled(), true);
    await click("#clear-selection");
    assert.equal(await find("#upload-error").isVisible(), false);
    const picker = page.waitForEvent("filechooser");
    await click("#drop-zone");
    const files = ["جلسهٔ طراحی.wav", "Weekly-" + "review-".repeat(12) + ".wav"];
    await (await picker).setFiles(files.map(name => ({ name, mimeType:"audio/wav", buffer:Buffer.alloc(64) })));
    await find("#selection").waitFor();
    await click("#selected-files > li:nth-child(2) button");
    assert.deepEqual(await page.locator("#selected-files strong").allTextContents(), [...files].reverse());
    await capture(size + "-queue");
    await click("#clear-selection");
    await find("#selection").waitFor({state:"hidden"});
    if (await find("#open-live").isEnabled()) {
      await click("#open-live");
      await find("#live-card").waitFor();
      await capture(size + "-live");
      await click("#live-close");
      await find("#live-card").waitFor({state:"hidden"});
    }
    await click("#open-history");
    await click("#history-list .history-title");
    await find("#result-card").waitFor();
    assert.equal(await find("#transcript").inputValue(), jobs[0].transcript);
    await capture(size + "-result");
    await click("#workspace-tabs .close-tab");
    await find("#open-workspaces").waitFor({state:"hidden"});
    await find("#drop-zone").waitFor();
    assert.equal(await find("#result-card").isVisible(), false);
    await click("#open-history");
    await page.keyboard.press("Control+f");
    assert.equal(await find("#history-search").evaluate(el=>el === document.activeElement),true);
    await find("#history-search").fill("جستجوی بدون نتیجه");
    await find("#history-card .filter-empty").waitFor();
    await find("#history-search").fill("");
    await click("#open-conversion");
  }

  try {
    await fixtures(page, url.origin);
    await page.goto(url.href);
    await onboard();
    const ids = await page.locator("[id]").evaluateAll(els => els.map(e => e.id));
    assert.equal(ids.length, new Set(ids).size, "duplicate element IDs");
    const tabs = await page.locator("#work-modes button:visible").evaluateAll(els => els
      .sort((a,b) => b.getBoundingClientRect().x - a.getBoundingClientRect().x).map(el => el.id));
    assert.deepEqual(tabs, ["open-history", ...(platform === "windows" ? ["open-direct-typing"] : []), "open-conversion"]);
    await capture("home-light");
    assert.match(await page.evaluate(()=>getComputedStyle(document.body,"::before").backgroundImage),/eslimi-light\.webp/);
    await theme("auto", "light");
    await page.emulateMedia({ colorScheme:"dark" });
    await theme("auto", "dark");
    await capture("home-dark");
    assert.match(await page.evaluate(()=>getComputedStyle(document.body,"::before").backgroundImage),/eslimi-dark\.webp/);
    await page.emulateMedia({reducedMotion:"no-preference"});
    await find('.background-wave[data-motion="active"]').waitFor();
    await page.emulateMedia({reducedMotion:"reduce"});
    await find('.background-wave[data-motion="reduced"]').waitFor();
    await page.keyboard.press("Control+Comma");
    await find("#models").waitFor();
    await page.keyboard.press("Control+f");
    assert.equal(await find("#settings-search").evaluate(el=>el === document.activeElement),true);
    await find("#settings-search").fill("ميكروفون");
    await find("#settings-results button").waitFor();
    await page.keyboard.press("Escape");
    assert.equal(await find("#models").isVisible(),true);
    await closeSettings();
    assert.ok(!fs.readFileSync(path.join(out, "home-dark.png")).equals(fs.readFileSync(path.join(out, "home-light.png"))),
      "The color scheme changed, but both views are identical");
    await click("#open-help");
    await capture("desktop-help");
    await page.keyboard.press("Escape");
    await settings();
    const sections = await page.locator("[data-settings-section]").evaluateAll(els => els.map(el => el.dataset.settingsSection));
    for (const key of ["models","appearance","performance","permissions","support"]) assert.ok(sections.includes(key), key);
    for (const key of sections) {
      await click(section(key));
      assert.equal(await find(section(key)).getAttribute("aria-current"), "page", key);
      await capture("settings-" + key);
      if (key === "models") await checkModelSurfaces("dark");
    }
    await find("#settings-search").fill("تیره");
    await find("#settings-results button").waitFor();
    await capture("settings-search");
    await find("#settings-search").press("Enter");
    await find(choice("auto")).waitFor();
    await setTheme("light", "light");
    await capture("settings-light");
    await click(section("models"));
    await checkModelSurfaces("light");
    await checkRepair();
    await checkBackup();
    await click(section("appearance"));
    await Promise.all([page.waitForResponse(r=>r.url().endsWith("/api/theme") && r.status()===503),
      page.route("**/api/theme",route=>route.fulfill({status:503,json:{error:"offline"}}),{times:1}).then(()=>click(choice("dark"))) ]);
    await theme("light","light");
    await page.waitForFunction(()=>document.querySelector("#theme-status").textContent.length > 0);
    assert.deepEqual(errors.splice(errors.indexOf("503 /api/theme"),1),["503 /api/theme"]);
    await page.reload();
    await onboard();
    await theme("light", "light");
    await page.emulateMedia({ colorScheme:"light" });
    await settings();
    await click(section("appearance"));
    await setTheme("dark", "dark");
    await closeSettings();
    await page.reload();
    await onboard();
    await theme("dark", "dark");
    await navigate("desktop");
    await page.goto(url.origin);
    await onboard();
    await page.setViewportSize(narrow);
    await page.evaluate(() => window.scrollTo(0,0));
    await capture("small-dark");
    await settings();
    await click(section("appearance"));
    await setTheme("auto", "light");
    await capture("small-appearance");
    await click(section("models"));
    await capture("small-models");
    await closeSettings();
    await page.reload();
    await onboard();
    await theme("auto", "light");
    await capture("small-light");
    await click("#open-help");
    await capture("small-help");
    await page.keyboard.press("Escape");
    await navigate("small");
    // A verified update survives restart. Offer it without downloading,
    // installing, opening a disk image or closing the app automatically.
    if (sections.includes("update")) {
      const actions = [];
      await page.route("**/api/update", route => {
        if (route.request().method() === "POST") actions.push(route.request().postDataJSON().action);
        return route.fulfill({ json: { state:"ready", current:"3.0.0", version:"3.0.1", received:100, size:100 } });
      });
      await page.goto(url.origin);
      await onboard();
      await find("#update-toast-open").waitFor();
      assert.match(await find("#update-toast-open").textContent(), /3\.0\.1.*آماده/);
      await click("#update-toast-open");
      await find("#settings-update").waitFor();
      await find("#update-install").waitFor();
      assert.match(await find("#update-current").textContent(), /3\.0\.0/);
      assert.match(await find("#update-status").textContent(), /3\.0\.1.*آماده/);
      assert.match(await find("#update-install").textContent(), {
        windows: /نصب و بازکردن/, macos: /DMG/, linux: /DEB/
      }[platform]);
      assert.equal(await find("#confirm-dialog").isVisible(), false);
      if (platform === "windows") {
        await click("#update-install");
        await find("#confirm-dialog").waitFor();
        await page.keyboard.press("Escape");
        await find("#confirm-dialog").waitFor({state:"hidden"});
      }
      assert.deepEqual(actions, []);
      await capture("small-ready-update");
      await closeSettings();
    }
    assert.deepEqual(errors, []);
    console.log("PASS", platform, "theme, settings, queue, history, navigation and viewports", out);
  } catch (error) {
    await page.screenshot({path:path.join(out,"failed.png")}).catch(()=>{});
    console.error("Page errors", errors);
    throw error;
  } finally {
    if (warnings.size) console.warn([...warnings].join("\n"));
  }
}

(async () => {
  const instance = await server();
  let browser, page;
  try {
    assert.ok(["127.0.0.1", "localhost"].includes(instance.url.hostname), "QA requires a loopback URL");
    browser = await chromium.launch({
      executablePath: args.browser || (process.platform === "win32" ? "C:/Program Files/Google/Chrome/Application/chrome.exe" : undefined),
      args:["--use-fake-ui-for-media-stream","--use-fake-device-for-media-stream"],
    });
    page = await browser.newPage({viewport:desktop, colorScheme:"light", reducedMotion:"reduce", serviceWorkers:"block"});
    await review(page, instance.url);
  } finally {
    instance.child?.kill();
    if (page && args.exe) await page.request.post(instance.url.origin + "/api/exit", {data:{confirmed:true}}).catch(()=>{});
    await browser?.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
