/* Isolated pilot UI check with a synthetic browser microphone. */
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const { chromium } = require("playwright-core");

(async () => {
  const [launcher, profile, edge, audio] = process.argv.slice(2).map(p => path.resolve(p));
  assert.ok(!fs.existsSync(profile), "UI test requires a fresh profile");
  fs.mkdirSync(profile, { recursive: true });
  execFileSync(launcher, ["--no-browser"], {env: {...process.env, WHISPER_PRODUCT_HOME: profile}, stdio: "ignore"});
  const [address, token] = fs.readFileSync(path.join(profile, "endpoint"), "utf8").trim().split(/\r?\n/);
  const browser = await chromium.launch({executablePath: edge, args: ["--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream"]});
  const page = await browser.newPage({viewport: {width: 1100, height: 760}});
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.addInitScript(() => { window.chrome ??= {}; window.chrome.webview = new EventTarget(); window.chrome.webview.postMessage = () => {}; });
  try {
    await page.goto(`${address}/open?key=${token}`);
    if (await page.locator("#whats-new").isVisible()) await page.locator("#whats-new button[type=submit]").click();
    await page.locator("#permissions-dialog").waitFor();
    const granted = page.waitForResponse(r => r.request().method() === "PUT" && r.url().endsWith("/api/permissions"));
    await page.locator("#permissions-probe").click();
    assert.equal((await (await granted).json()).microphone, "granted");
    await page.locator("#permissions-done").click();
    await page.locator("#permissions-dialog").waitFor({state: "hidden"});
    const position = await Promise.all(["#open-history", "#open-direct-typing", "#open-conversion"].map(id => page.locator(id).boundingBox()));
    assert.ok(position[0].x > position[1].x && position[1].x > position[2].x, "history must be rightmost");
    await page.locator("#open-history").click();
    assert.equal(await page.locator("#history-page").isVisible(), true);
    assert.equal(await page.locator("#conversion-content").isVisible(), false);
    await page.locator("#open-direct-typing").click();
    assert.equal(await page.locator("#direct-typing").isVisible(), true);
    await page.locator("#open-conversion").click();
    assert.equal(await page.locator("#conversion-content").isVisible(), true);
    await page.locator("[data-open-models]").first().click();
    const goyaCard = page.locator(".model-option").filter({has: page.locator("#goya-base")});
    const cards = await page.locator(".model-option > summary strong").allTextContents();
    const goyaIndex = cards.findIndex(t => t.includes("گویا"));
    assert.ok(goyaIndex >= 0 && cards[goyaIndex+1] === "نوا", cards);
    if (!await page.locator("#goya-base").isVisible()) await goyaCard.locator(":scope > summary").click();
    const switched = page.waitForResponse(r => r.request().method() === "PUT" && r.url().endsWith("/api/goya/base"));
    await page.locator("#goya-base").selectOption("tinyasr-fa");
    assert.ok((await switched).ok());
    assert.equal((await (await page.request.get(address + "/api/goya/base")).json()).base, "tinyasr-fa");
    await page.waitForFunction(() => document.querySelector('#model option[value="tinyasr-en-fa"]').dataset.goyaBase === 'tinyasr-fa');
    // Change the base from a second client while the first one still shows the Persian profile.
    const baseState = await (await page.request.get(address + "/api/goya/base")).json();
    if (baseState.ready["tinyasr-en-fa"]) {
      const hardware = address + "/api/hardware/goya";
      const choice = async () => (await (await page.request.get(hardware)).json()).beam.choice;
      const persianChoice = await choice();
      await page.locator('[data-settings-section="performance"]').click();
      const profile = page.waitForResponse(r => r.url() === hardware && r.request().method() === "GET");
      await page.locator("#goya-performance > summary").click();
      assert.equal((await (await profile).json()).base, "tinyasr-fa");
      await page.waitForFunction(() => !document.getElementById("goya-beam").disabled);
      assert.equal((await page.request.put(address + "/api/goya/base", {data: {base: "tinyasr-en-fa"}})).status(), 200);
      const commonChoice = await choice();
      const setBeam = beam => page.request.put(hardware, {data: {beam, expected_base: "tinyasr-en-fa"}});
      const retryBeam = persianChoice ? 0 : 1;
      const resetBeam = commonChoice === retryBeam ? persianChoice : commonChoice;
      if (commonChoice !== resetBeam) assert.ok((await setBeam(resetBeam)).ok());
      const stale = page.waitForResponse(r => r.url() === hardware && r.request().method() === "PUT");
      const beam = page.locator("#goya-beam");
      await beam.selectOption(String(retryBeam));
      assert.equal((await stale).status(), 409);
      await page.waitForFunction(() => document.getElementById("goya-base").value === "tinyasr-en-fa"
        && !document.getElementById("goya-beam").disabled && document.getElementById("goya-status").textContent.includes("ذخیره نشد"));
      assert.equal(await choice(), resetBeam);
      assert.equal(await beam.inputValue(), String(resetBeam));
      // Repeating the rejected index must emit a fresh edit, including in Safari.
      const retry = page.waitForResponse(r => r.url() === hardware && r.request().method() === "PUT");
      await beam.selectOption(String(retryBeam));
      assert.equal((await retry).status(), 200);
      await page.waitForFunction(() => !document.getElementById("goya-beam").disabled);
      assert.equal(await choice(), retryBeam);
      assert.equal(await beam.inputValue(), String(retryBeam));
      if (retryBeam !== commonChoice) assert.ok((await setBeam(commonChoice)).ok());
      await page.locator('[data-settings-section="models"]').click();
      await page.locator("#goya-base").selectOption("tinyasr-fa");
      await page.waitForFunction(() => document.querySelector('#model option[value="tinyasr-en-fa"]').dataset.goyaBase === "tinyasr-fa"
        && !document.getElementById("goya-beam").disabled);
      assert.equal(await choice(), persianChoice);
      console.log("A stale tab could not replace the other Gooya profile.");
    }
    await page.locator("#models .sidebar-close").click();
    // Submit through the form so the workspace actually opens and polls the new queue.
    await page.locator("#model").selectOption("tinyasr-en-fa");
    await page.locator("#file-input").setInputFiles({name: "ui-fixture.wav", mimeType: "audio/wav", buffer: fs.readFileSync(audio)});
    const submitted = page.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/api/batches"));
    await page.locator("#submit-button").click();
    const reply = await submitted;
    assert.ok(reply.ok(), await reply.text());
    const job = (await reply.json()).jobs[0].id;
    // Wait for the user-visible result, then verify the exact completed job.
    // An async waitForFunction predicate can return a truthy Promise before the job finishes.
    const naming = page.locator("#result-name-dialog");
    await naming.waitFor({timeout: 60000});
    assert.equal(await naming.getAttribute("data-job-id"), job);
    const finished = await (await page.request.get(address + "/api/jobs/" + job)).json();
    assert.equal(finished.status, "completed");
    assert.equal(finished.inference_package, "tinyasr-fa");
    assert.ok(finished.history_saved_at && finished.transcript.trim().length);
    await page.locator("#result-name-default").click();
    await page.locator("#result-name-dialog").waitFor({state: "hidden"});
    await page.locator("#open-history").click();
    await page.locator("#history-page").waitFor();
    await page.locator("#history-list .history-title").first().waitFor();
    await page.locator("#history-filter").selectOption("live");
    assert.equal(await page.locator("#history-list > li:visible").count(), 0);
    await page.locator("#history-filter").selectOption("file");
    assert.equal(await page.locator("#history-list > li:visible").count(), 1);
    await page.locator("#history-filter").selectOption("all");
    await page.locator("#history-search").fill("not found");
    assert.equal(await page.locator("#history-list > li:visible").count(), 0);
    await page.locator("#history-search").fill("");
    await page.locator("#history-list .history-title").first().click();
    await page.locator("#result-card").waitFor();
    await page.reload();
    assert.equal(await page.locator("#permissions-dialog").isVisible(), false);
    // Only simulate the remote failure states. Never contact an intake or install an update.
    let updateState = "downloading";
    const seen = [];
    await page.route("**/api/update", route => {
      const action = route.request().postDataJSON()?.action;
      if (action) seen.push(action);
      if (action === "pause") updateState = "paused";
      if (action === "download") updateState = "error";
      return route.fulfill({ json: { state: updateState, current: "2.0.3", version: "2.0.4",
        size: 1024, received: 512, message: "offline" } });
    });
    await page.route("**/api/setup", route => route.fulfill({json: {
      key: "nava-ct2", state: "error", source: "online", received: 50, total: 100,
      progress: 50, message: "offline", retryable: true }}));
    await page.route("**/api/reports/**", route => {
      const url = new URL(route.request().url());
      if (url.pathname.endsWith("/manual")) return route.fulfill({json: {
        report: {code: "manual_report", at: "2026-99-99T11:11:11+00:00", errors: []},
        online: false, unavailable: "offline", message: "preview", revision: 1, id: "stub" }});
      if (route.request().method() === "POST") seen.push("unexpected-send");
      return route.fulfill({json: {items:[], count:0}});
    });
    await page.reload();
    await page.locator("[data-open-models]").first().click();
    await page.locator("#setup-resume").waitFor();
    await page.locator("#setup-report").click();
    await page.locator("#fault-report").waitFor();
    assert.equal(await page.locator("#fault-time").textContent(), "تاریخ نامشخص");
    assert.equal(await page.locator("#fault-send").isVisible(), false);
    await page.locator("#fault-later").click();
    await page.locator("#update-settings > summary").click();
    await page.locator("#update-pause").click();
    await page.locator("#update-install").waitFor();
    assert.equal(await page.locator("#update-install").innerText(), "ادامهٔ دانلود");
    await page.locator("#update-install").click();
    await page.locator("#update-report").click();
    await page.locator("#fault-report").waitFor();
    assert.deepEqual(seen, ["pause", "download"]);
    console.log("Model and updater recovery UI, offline report preview and explicit consent passed.");
    assert.deepEqual(errors, []);
    console.log("WIZARD, rightmost history navigation, search, model order, model switching, and result reopening passed.");
  } catch (error) {
    console.error("UI state:", await page.locator("#history-status").textContent().catch(() => "unavailable"), errors);
    throw error;
  } finally {
    await page.request.post(`${address}/api/exit`, {data: {confirmed:true}}).catch(() => {});
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
