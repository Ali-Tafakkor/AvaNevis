// Test only a disposable unpacked Windows installation. Arguments are the test
// launcher, new profile, offline Nava and Givia v3 ZIP folder, Edge executable
// and optionally a directory containing two non-private Persian WAV files.
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const { chromium } = require("playwright-core");

async function verify() {
  const [launcher, profile, models, edge] = process.argv.slice(2, 6).map((value) => path.resolve(value));
  // Use only an unpacked test installation and an empty disposable profile.
  const input = process.argv[6] || process.env.WHISPER_QA_AUDIO_DIR || path.join(__dirname, "..", "tmp", "persian-asr-benchmark", "audio");
  const audio = path.resolve(input);
  const names = fs.readdirSync(audio).filter(name => name.toLowerCase().endsWith(".wav")).sort().slice(0, 2);
  assert.equal(names.length, 2, "supply two non-private test WAV files");
  assert.ok(!fs.existsSync(profile), "profile must be new");
  assert.ok(!fs.existsSync(path.join(path.dirname(launcher), "models")), "need a fresh, unpacked test build");
  for (const archive of ["Nava-CT2-Windows.zip", "Givia-Persian-Turbo-CT2-Windows.zip"])
    assert.ok(fs.existsSync(path.join(models, archive)), archive);
  fs.mkdirSync(profile, { recursive: true });
  const font = process.env.WHISPER_QA_FONT;
  if (font) {
    const fonts = path.join(profile, "fonts");
    fs.mkdirSync(fonts, { recursive: true });
    fs.copyFileSync(font, path.join(fonts, "iransans.woff2"));
  }
  execFileSync(launcher, ["--no-browser"], {
    env: { ...process.env, WHISPER_PRODUCT_HOME: profile, WHISPER_OFFLINE_FOLDER: models },
    stdio: "ignore",
  });
  const [address, token] = fs.readFileSync(path.join(profile, "endpoint"), "utf8").trim().split(/\r?\n/);
  assert.match(address, /^http:\/\/127\.0\.0\.1:\d+$/);
  const browser = await chromium.launch({ executablePath: edge });
  const context = await browser.newContext({ colorScheme: "dark", viewport: { width: 1280, height: 880 } });
  const page = await context.newPage();
  await page.addInitScript(() => {
    window.chrome ??= {};
    window.chrome.webview = new EventTarget();
    window.chrome.webview.postMessage = message => { window.lastNativeMessage = message; };
  });
  page.setDefaultTimeout(20000);
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));

  try {
    await page.goto(`${address}/open?key=${token}`);
    assert.equal(new URL(page.url()).pathname, "/");
    if (await page.locator("#whats-new").isVisible()) await page.locator("#whats-new button[type=submit]").click();
    await page.locator("#permissions-later").click();
    await page.locator("#permissions-dialog").waitFor({ state: "hidden" });
    const previousSetup = await page.request.get(address + "/setup", { maxRedirects: 0 });
    assert.equal(previousSetup.headers().location, "/#models");
    assert.equal(await page.locator("#install-model-prompt").isVisible(), true);
    assert.ok(await page.locator("#open-live").isDisabled());
    assert.ok(await page.locator("#live-model-hint").isVisible());
    assert.equal(await page.locator("header #exit-product").isVisible(), true);
    assert.equal(await page.locator("#copy-diagnostics").count(), 0);
    const system = await (await page.request.get(address + "/api/system")).json();
    assert.equal(await page.locator(".brand-version").textContent(), system.version);
    assert.equal(await page.locator("html").getAttribute("data-theme"), "dark");
    assert.match(await page.evaluate(() => getComputedStyle(document.body, "::before").backgroundImage), /eslimi-dark\.webp/);
    await page.getByRole("button", { name: "راهنما", exact: true }).click();
    await page.getByRole("dialog", { name: "راهنمای آوانویس" }).waitFor();
    await page.keyboard.press("Escape");
    await page.getByRole("dialog", { name: "راهنمای آوانویس" }).waitFor({ state: "hidden" });
    const modelButton = page.getByRole("button", { name: "تنظیمات", exact: true });
    const drawer = page.getByRole("dialog", { name: "تنظیمات" });
    await drawer.waitFor({ state: "hidden" });
    if (font) {
      const response = await page.request.get(address + "/fonts/iransans.woff2");
      assert.deepEqual(await response.body(), fs.readFileSync(font));
      const loaded = await page.evaluate(async () => {
        const faces = await document.fonts.load('400 16px "AvaNevis IranSans"', "آوانویس");
        return faces.some((face) => face.status === "loaded");
      });
      assert.ok(loaded);
    }
    await page.screenshot({ path: path.join(profile, "first-run.png"), fullPage: true });
    await modelButton.click();
    await drawer.waitFor();
    const rizeh = drawer.locator('[data-model="shenava-rizeh-v1.6"]');
    const shenava = drawer.locator(".model-option").filter({ has: page.locator('[data-model="shenava-rizeh-v1.6"]') });
    await shenava.locator(":scope > summary").click();
    assert.equal(await rizeh.locator('[data-source="online"]').count(), 0);
    assert.equal(await rizeh.locator('[data-source="github"]').isVisible(), true);
    await shenava.locator(":scope > summary").click();
    const hardware = drawer.locator("summary").filter({ hasText: "تنظیمات سخت‌افزار" });
    await hardware.click();
    assert.equal((await page.locator("#models").textContent()).includes("AVX2"), false);
    const threads = drawer.locator("#cpu-threads");
    await threads.selectOption("1");
    await drawer.locator("#cpu-thread-status").getByText(/ذخیره شد/).waitFor();
    assert.equal((await (await page.request.get(address + "/api/system")).json()).cpu_threads, 1);
    await page.reload();
    await modelButton.click();
    await hardware.click();
    assert.equal(await threads.inputValue(), "1");
    await threads.selectOption("0");
    await drawer.locator("#cpu-thread-status").getByText(/ذخیره شد/).waitFor();
    await drawer.locator('[data-settings-section="models"]').click();
    await page.waitForFunction(() => document.querySelector("#models").getBoundingClientRect().left > 0);
    await page.screenshot({ path: path.join(profile, "drawer.png"), animations: "disabled" });
    const drawerBox = await drawer.boundingBox();
    await page.mouse.click(Math.max(1, drawerBox.x / 2), 1);
    await drawer.waitFor({ state: "hidden" });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
    await modelButton.click();
    await drawer.waitFor();
    await page.waitForFunction(() => document.querySelector("#models").getBoundingClientRect().left > 0);
    await page.screenshot({ path: path.join(profile, "mobile.png"), animations: "disabled" });
    await page.getByRole("button", { name: "بستن تنظیمات" }).click();
    await drawer.waitFor({ state: "hidden" });
    await page.setViewportSize({ width: 1280, height: 880 });
    const setupApi = (url) => url.pathname === "/api/setup" || url.pathname === "/api/setup/control";
    let simulatedDownload = null;
    await page.route(setupApi, async (route) => {
      const request = route.request();
      if (request.method() === "POST") {
        const action = new URL(request.url()).searchParams.get("action");
        const state = action === "pause" ? "paused" : action === "cancel" ? "cancelled" : "working";
        simulatedDownload = { key: "nava-ct2", source: "github", state, action: null,
          progress: 25, received: 400000000, total: 1600000000, message: "آزمون دریافت مدل" };
      }
      if (simulatedDownload) {
        const starting = request.method() === "POST" && new URL(request.url()).pathname === "/api/setup";
        await route.fulfill({ status: starting ? 202 : 200, json: simulatedDownload });
      }
      else await route.continue();
    });
    await modelButton.click();
    const nava = drawer.locator('.model-option').filter({ has: page.locator('[data-model="nava-ct2"]') });
    if (!await nava.evaluate(el => el.open)) await nava.locator(":scope > summary").click();
    await page.locator('[data-model="nava-ct2"] [data-source="github"]').click();
    await page.locator("#setup-pause").waitFor();
    assert.match(await page.locator("#setup-percent").textContent(), /۲۵/);
    assert.match(await page.locator("#setup-bytes").textContent(), /۰٫۴ از ۱٫۶/);
    await page.locator("#setup-pause").click();
    await page.locator("#setup-resume").click();
    await page.locator("#setup-pause").waitFor();
    await page.locator("#setup-cancel").click();
    await page.locator("#confirm-submit").click();
    await page.locator("#setup-cancel").waitFor({ state: "hidden" });
    await page.unroute(setupApi);
    await page.route(setupApi, async (route) => {
      const post = route.request().method() === "POST";
      await route.fulfill({ status: post ? 202 : 200, json: {
        key: "nava-ct2", source: "github", state: "error", retryable: false, action: null, diagnostic_phase: "transfer",
        progress: 0, received: 0, total: 0, message: "بستهٔ سازگار موجود نیست.",
      } });
    });
    const download = page.locator('[data-model="nava-ct2"] [data-source="github"]');
    await download.click();
    await page.locator("#setup-dismiss").click();
    await page.locator("#setup-status").waitFor({ state: "hidden" });
    await page.getByRole("button", { name: "بستن تنظیمات" }).click();
    await modelButton.click();
    assert.equal(await page.locator("#setup-status").isVisible(), false);
    await download.click();
    await page.locator("#setup-dismiss").waitFor();
    await page.locator("#setup-dismiss").click();
    await page.unroute(setupApi);

    // Never submit real diagnostic data or suggestions. The preview, later,
    // revision, local download and saved paths still go to the installed app.
    const reportActions = [];
    await page.route(/\/api\/reports\/[a-f0-9]{32}$/, async route => {
      if (route.request().method() !== "POST") return route.continue();
      const action = route.request().postDataJSON();
      reportActions.push(action);
      if (action.action === "send") return route.fulfill({ status: 204 });
      await route.continue();
    });
    await drawer.locator("#support-settings > summary").click();
    await drawer.locator("#open-manual-report").click();
    const reportDialog = page.getByRole("dialog", { name: "گزارش فنی آوانویس" });
    await reportDialog.locator("summary").click();
    const preview = await reportDialog.locator("#fault-preview").textContent();
    assert.equal(JSON.parse(preview).code, "manual_report");
    assert.ok(!preview.includes(token));
    assert.deepEqual(reportActions.filter(a => a.action !== "offered"), []);
    await reportDialog.locator("#fault-later").click();
    await drawer.locator("#open-fault-report").click();
    const inbox = page.locator("#report-inbox");
    await inbox.locator("li button").filter({ hasText: "گزارش فنی" }).first().click();
    await reportDialog.locator("#fault-time").waitFor();
    assert.equal(await reportDialog.locator("#fault-preview").textContent(), preview);
    const [reportDownload] = await Promise.all([page.waitForEvent("download"), reportDialog.locator("#fault-file").click()]);
    assert.equal(await reportDownload.failure(), null);
    assert.deepEqual(JSON.parse(fs.readFileSync(await reportDownload.path(), "utf8")), JSON.parse(preview));
    await reportDialog.locator("#fault-saved").click();
    await reportDialog.getByText("فایل گزارش ذخیره شد.").waitFor();
    await reportDialog.getByRole("button", { name: "بستن", exact: true }).click();
    await inbox.waitFor();
    await inbox.getByText("گزارشی در انتظار نیست.").waitFor();
    await page.keyboard.press("Escape");
    assert.equal(reportActions.at(-1).action, "saved");
    assert.equal(reportActions.at(-1).confirmed, true);
    assert.ok(reportActions.at(-1).revision > 0);
    await drawer.locator("#open-manual-report").click();
    await reportDialog.locator("#fault-send").click();
    await reportDialog.getByText("گزارش فنی با موفقیت ارسال شد.").waitFor();
    assert.equal(await reportDialog.locator("#fault-preview").isVisible(), false);
    await reportDialog.getByRole("button", { name: "بستن", exact: true }).click();
    assert.equal(reportActions.at(-1).action, "send");
    assert.equal(reportActions.at(-1).confirmed, true);
    assert.ok(reportActions.at(-1).revision > 0);

    const suggestions = [];
    await page.route("**/api/reports/feedback", async (route) => {
      suggestions.push(route.request().postDataJSON());
      if (suggestions.length === 1) return route.fulfill({ status: 502, json: { error: "قطع ارتباط آزمایشی" } });
      await route.fulfill({ status: 204 });
    });
    await drawer.locator("#open-feedback").click();
    const feedbackDialog = page.locator("#feedback-dialog");
    await feedbackDialog.locator("textarea").fill("پیشنهاد آزمایشی");
    await feedbackDialog.locator("#feedback-send").click();
    await feedbackDialog.getByText("قطع ارتباط آزمایشی").waitFor();
    assert.equal(await feedbackDialog.locator("textarea").inputValue(), "پیشنهاد آزمایشی");
    await feedbackDialog.locator("#feedback-send").click();
    await feedbackDialog.getByText("نظر یا پیشنهاد شما با موفقیت ارسال شد.").waitFor();
    assert.equal(await feedbackDialog.locator("textarea").isVisible(), false);
    assert.deepEqual(suggestions[0], suggestions[1]);
    assert.equal(suggestions[1].confirmed, true);
    await feedbackDialog.waitFor({ state: "hidden", timeout: 6500 });
    await drawer.waitFor();

    const updateActions = [];
    let updateState = "available";
    await page.route("**/api/update", async (route) => {
      if (route.request().method() === "POST") {
        const action = route.request().postDataJSON();
        updateActions.push(action);
        updateState = action.action === "download" ? "downloading" : "installing";
      } else if (updateState === "downloading") {
        updateState = "ready";
      }
      await route.fulfill({ json: { state: updateState, current: system.version, version: "9.9.0", received: 10, size: 10 } });
    });
    await drawer.locator("#update-settings summary").click();
    await drawer.getByRole("button", { name: "دریافت نسخهٔ جدید", exact: true }).click();
    const confirm = page.locator("#confirm-dialog");
    await confirm.getByText(/تا بازشدن خودکار نسخهٔ جدید صبر کنید/).waitFor();
    assert.deepEqual(updateActions, [{ action: "download", confirmed: true }]);
    await confirm.getByRole("button", { name: "انصراف", exact: true }).click();
    assert.notEqual(await page.evaluate(() => window.lastNativeMessage), "close-avanevis");
    await drawer.getByRole("button", { name: "نصب و بازکردن دوبارهٔ آوانویس", exact: true }).click();
    await confirm.getByRole("button", { name: "شروع نصب", exact: true }).click();
    await page.waitForFunction(() => window.lastNativeMessage === "close-avanevis");
    assert.deepEqual(updateActions, [{ action: "download", confirmed: true }, { action: "install", confirmed: true }]);
    await page.unroute("**/api/update");
    await page.reload();

    const [picker] = await Promise.all([page.waitForEvent("filechooser"), page.locator("#drop-zone").click()]);
    assert.equal(picker.isMultiple(), true);
    await picker.setFiles(names.map((name) => path.join(audio, name)));
    assert.equal(await page.locator("#submit-button").isDisabled(), true);
    await modelButton.click();
    if (!await nava.evaluate(el => el.open)) await nava.locator(":scope > summary").click();
    await page.locator('[data-model="nava-ct2"] [data-source="nearby"]').click();
    await page.waitForFunction(() => !document.querySelector("#submit-button").disabled, null, { timeout: 120000 });
    assert.equal(page.url(), address + "/");
    assert.equal(await page.locator("#model").inputValue(), "nava-ct2");
    await page.locator("#setup-status").waitFor({ state: "hidden" });
    await page.getByRole("button", { name: "بستن تنظیمات" }).click();
    await drawer.waitFor({ state: "hidden" });
    await page.screenshot({ path: path.join(profile, "main.png"), fullPage: true });
    await page.locator("#submit-button").click();
    await page.waitForURL(/\?batch=[a-f0-9]{32}$/);
    const batch = page.url();
    await page.close();
    const reopened = await context.newPage();
    reopened.on("pageerror", error => errors.push(error.message));
    reopened.setDefaultTimeout(15000);
    await reopened.goto(`${address}/open?key=${token}`);
    assert.equal(reopened.url(), batch);
    for (let i = 0; i < 2; i++) {
      const dialog = reopened.locator("#result-name-dialog");
      await dialog.waitFor({ timeout: 180000 });
      const confirmed = reopened.waitForResponse(r => r.url().endsWith("/title") && r.request().method() === "PUT");
      await dialog.locator("#result-name-default").click();
      assert.ok((await confirmed).ok());
    }
    const secondResult = reopened.locator("#batch-files li").filter({ hasText: names[1] })
      .getByText("مشاهدهٔ متن", { exact: true });
    const [saved] = await Promise.all([
      reopened.waitForResponse((response) => response.url().endsWith("/api/workspace")
        && response.request().method() === "PUT", { timeout: 120000 }),
      secondResult.click({ timeout: 120000 }),
    ]);
    assert.equal(saved.status(), 204);
    await reopened.locator("#transcript").waitFor();
    assert.equal(await reopened.locator("#result-title").textContent(), names[1]);
    await reopened.locator("#result-audio").waitFor();
    await reopened.goto(`${address}/open?key=${token}`);
    assert.match(reopened.url(), /[&?]job=[a-f0-9]{32}/);
    await reopened.locator("#result-audio").waitFor();
    assert.equal(await reopened.locator("#result-title").textContent(), names[1]);
    const pdf = await reopened.request.get(new URL(await reopened.locator("#download-pdf").getAttribute("href"), address).href);
    assert.equal(pdf.status(), 200);
    assert.ok(await reopened.locator("#save-text").isDisabled());
    await reopened.locator("#open-history").click();
    const oldResult = reopened.locator("#history-list .history-title").filter({hasText:names[1]});
    await oldResult.click();
    await reopened.locator("#result-card").waitFor();
    await reopened.getByRole("button", { name: "تنظیمات", exact: true }).click();
    await reopened.locator(".model-option > summary").filter({ hasText: "جیوا" }).click();
    await reopened.locator("summary").filter({ hasText: "بستهٔ جیوا v3" }).click();
    await reopened.locator('[data-model="givia-persian-turbo"] input').setInputFiles(path.join(models, "Givia-Persian-Turbo-CT2-Windows.zip"));
    await reopened.waitForFunction(() => !document.querySelector('#model option[value="givia-persian-turbo"]').disabled, null, { timeout: 180000 });
    await reopened.getByRole("button", { name: "بستن تنظیمات" }).click();
    await reopened.getByRole("dialog", { name: "تنظیمات" }).waitFor({ state: "hidden" });
    await reopened.locator("#delete-batch").click();
    await reopened.locator("#confirm-submit").click();
    await reopened.waitForURL(address + "/");
    await reopened.locator("#open-history").click();
    await oldResult.waitFor();
    await reopened.goto(`${address}/open?key=${token}`);
    assert.equal(reopened.url(), address + "/");
    await reopened.locator("header #exit-product").click();
    await reopened.getByRole("status").filter({ hasText: "برنامه بسته شد" }).waitFor();
    assert.deepEqual(errors, []);
    console.log("Settings, fresh install, diagnostics, simulated feedback and update, queue reopen and two offline models passed.");
  } catch (error) {
    console.error("Page errors:", errors);
    throw error;
  } finally {
    await context.request.post(address + "/api/exit").catch(() => {});
    await browser.close();
  }
}

verify().catch((error) => {
  console.error(String(error.stack || error).replace(/([?&]key=)[^\s&"']+/g, "$1[redacted]"));
  process.exitCode = 1;
});
