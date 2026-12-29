const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const { chromium } = require("playwright-core");

async function verify() {
  const [launcher, profile, edge, audio] = process.argv.slice(2, 6).map((value) => path.resolve(value));
  const model = process.argv[6] || "shenava-koochik";
  execFileSync(launcher, ["--no-browser"], {
    env: { ...process.env, WHISPER_PRODUCT_HOME: profile }, stdio: "ignore",
  });
  const [address, token] = fs.readFileSync(path.join(profile, "endpoint"), "utf8").trim().split(/\r?\n/);
  const browser = await chromium.launch({ executablePath: edge, args: [
    "--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream", `--use-file-for-fake-audio-capture=${audio}`,
  ] });
  const context = await browser.newContext();
  const page = await context.newPage();
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.addInitScript(() => {
    window.chrome ??= {};
    window.chrome.webview = new EventTarget();
    window.chrome.webview.postMessage = () => {};
  });
  const updateActions = [];
  let updateState = "idle";
  await page.route("**/api/update", async (route) => {
    if (route.request().method() === "POST") {
      updateActions.push(route.request().postDataJSON().action);
      updateState = "checking";
    } else if (updateState === "checking") {
      updateState = "available";
    }
    await route.fulfill({ json: {
      state: updateState, current: "1.7.0", received: 0,
      ...(updateState === "available" ? { version: "1.7.1", notes: "فهرست تغییرات آزمایشی", size: 4096 } : {}),
    } });
  });
  try {
    await page.goto(`${address}/open?key=${token}`);
    if (await page.locator("#whats-new").isVisible()) await page.locator("#whats-new button[type=submit]").click();
    await page.locator("#permissions-dialog").waitFor();
    const granted = page.waitForResponse(r => r.request().method() === "PUT" && r.url().endsWith("/api/permissions"));
    await page.locator("#permissions-probe").click();
    assert.equal((await (await granted).json()).microphone, "granted");
    await page.locator("#permissions-done").click();
    await page.locator("#update-toast-open").click();
    assert.deepEqual(updateActions, ["check"]);
    await page.getByText("فهرست تغییرات آزمایشی", { exact: true }).waitFor();
    assert.equal(await page.locator("#update-install").isVisible(), true);
    await page.getByRole("button", { name: "بستن تنظیمات" }).click();

    await page.locator("#open-live").click();
    if (await page.locator("#live-model-next").count()) {
      await page.locator("#live-model").selectOption(model);
      await page.locator("#live-model-next").click();
    }
    await page.locator("#live-device").waitFor();
    assert.ok(await page.locator("#live-device option").count() >= 1);
    if (!await page.locator("#live-model-next").count() && await page.locator("#live-model-control").isVisible()) {
      await page.locator("#live-model").selectOption(model);
    }
    assert.equal(await page.locator("#live-model").inputValue(), model);
    await page.locator("#live-start").click();
    await page.locator("#live-meter.has-signal").waitFor();
    await page.locator("#live-text").waitFor({ timeout: 35000 });
    assert.ok((await page.locator("#live-text").textContent()).trim().length > 0);
    await page.locator("#live-card").screenshot({ path: path.join(profile, "live-capture.png"), animations: "disabled" });
    assert.equal(await page.locator("body").evaluate((body) => body.classList.contains("is-live-transcribing")), true);
    await page.locator("#live-pause").click();
    await page.getByText("میکروفون در حالت توقف موقت است.").waitFor();
    assert.equal(await page.locator("body").evaluate((body) => body.classList.contains("is-live-transcribing")), false);
    await page.getByRole("button", { name: "ادامهٔ ضبط", exact: true }).click();
    await page.locator("#live-meter.has-signal").waitFor();
    await page.locator("#live-finish").click();
    await page.locator("#result-name-dialog").waitFor({ timeout: 35000 });
    await page.locator("#result-name-default").click();
    await page.locator("#workspaces #result-card").waitFor();

    const history = await (await page.request.get(`${address}/api/history`)).json();
    assert.equal(history.length, 1);
    const saved = await (await page.request.get(`${address}/api/jobs/${history[0].id}`)).json();
    assert.equal(saved.requested_model, model);
    assert.ok(saved.transcript.trim().length > 0);
    const recording = await page.request.get(`${address}/api/jobs/${history[0].id}/media`);
    const wav = await recording.body();
    assert.equal(wav.toString("ascii", 0, 4), "RIFF");
    assert.ok(wav.length > 32000);

    await page.locator("#open-conversion").click();
    await page.locator("#open-live").click();
    if (await page.locator("#live-model-next").count()) {
      await page.locator("#live-model").selectOption(model);
      await page.locator("#live-model-next").click();
    }
    await page.locator("#live-device").waitFor();
    await page.locator("#live-start").click();
    await page.locator("#live-cancel").click();
    await page.getByRole("button", { name: "لغو ضبط", exact: true }).click();
    await page.getByText("ضبط لغو شد.").waitFor();
    assert.equal((await (await page.request.get(`${address}/api/history`)).json()).length, 1);
    assert.deepEqual(errors, []);
    console.log("Startup update notice, microphone picker, real live text and meter, pause/resume, WAV history, and cancellation passed.");
  } catch (error) {
    console.error({ updateActions, updateState, errors, status: await page.locator("#update-status").textContent() });
    throw error;
  } finally {
    await context.request.post(`${address}/api/exit`, { data: { confirmed: true } }).catch(() => {});
    await browser.close();
  }
}

verify().catch((error) => { console.error(error); process.exitCode = 1; });
