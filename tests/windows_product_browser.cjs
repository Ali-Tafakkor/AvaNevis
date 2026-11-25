const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const { chromium } = require("playwright-core");

async function verify() {
  const [launcher, profile, models, edge] = process.argv.slice(2).map((value) => path.resolve(value));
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
  const browser = await chromium.launch({ executablePath: edge });
  const context = await browser.newContext({ viewport: { width: 1280, height: 880 } });
  const page = await context.newPage();
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));

  try {
    await page.goto(`${address}/open?key=${token}`);
    assert.equal(new URL(page.url()).pathname, "/");
    const previousSetup = await page.request.get(address + "/setup", { maxRedirects: 0 });
    assert.equal(previousSetup.headers().location, "/#models");
    assert.equal(await page.locator("#install-model-prompt").isVisible(), true);
    assert.equal(await page.locator("header #exit-product").isVisible(), true);
    const system = await (await page.request.get(address + "/api/system")).json();
    assert.equal(await page.locator(".brand-version").textContent(), system.version);
    assert.equal(await page.evaluate(() => getComputedStyle(document.body).backgroundColor), "rgb(8, 26, 35)");
    assert.ok(await page.evaluate(() => document.querySelector(".background-wave").getBoundingClientRect().height >= window.innerHeight));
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
    const hardware = drawer.locator("summary").filter({ hasText: "سخت‌افزار موردنیاز" });
    await hardware.click();
    assert.equal((await page.locator("#models").textContent()).includes("AVX2"), false);
    await hardware.click();
    await page.waitForFunction(() => document.querySelector("#models").getBoundingClientRect().left > 0);
    await page.screenshot({ path: path.join(profile, "drawer.png"), animations: "disabled" });
    const drawerBox = await drawer.boundingBox();
    await page.mouse.click(drawerBox.x + drawerBox.width + 70, drawerBox.y + 60);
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
        simulatedDownload = { key: "nava-ct2", source: "online", state, action: null,
          progress: 25, received: 400000000, total: 1600000000, message: "آزمون دریافت مدل" };
      }
      if (simulatedDownload) {
        const starting = request.method() === "POST" && new URL(request.url()).pathname === "/api/setup";
        await route.fulfill({ status: starting ? 202 : 200, json: simulatedDownload });
      }
      else await route.continue();
    });
    await modelButton.click();
    await page.locator('[data-model="nava-ct2"]').getByRole("button", { name: "دانلود از هاگینگ‌فیس" }).click();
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
    await page.reload();

    const audio = path.join(__dirname, "..", "tmp", "persian-asr-benchmark", "audio");
    const names = fs.readdirSync(audio).filter((name) => name.endsWith(".wav")).slice(0, 2);
    const [picker] = await Promise.all([page.waitForEvent("filechooser"), page.locator("#drop-zone").click()]);
    assert.equal(picker.isMultiple(), true);
    await picker.setFiles(names.map((name) => path.join(audio, name)));
    assert.equal(await page.locator("#submit-button").isDisabled(), true);
    await modelButton.click();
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
    await reopened.goto(`${address}/open?key=${token}`);
    assert.equal(reopened.url(), batch);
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
    await reopened.locator("#save-text").click();
    await reopened.locator("#history-card summary").click();
    await reopened.locator("#history-list").getByText(names[1], { exact: true }).waitFor();
    await reopened.getByRole("button", { name: "تنظیمات", exact: true }).click();
    await reopened.locator(".model-option summary").filter({ hasText: "جیوا توربو" }).click();
    await reopened.locator('[data-model="givia-persian-turbo"] input').setInputFiles(path.join(models, "Givia-Persian-Turbo-CT2-Windows.zip"));
    await reopened.waitForFunction(() => !document.querySelector('#model option[value="givia-persian-turbo"]').disabled, null, { timeout: 180000 });
    await reopened.getByRole("button", { name: "بستن تنظیمات" }).click();
    await reopened.getByRole("dialog", { name: "تنظیمات" }).waitFor({ state: "hidden" });
    await reopened.locator("#delete-batch").click();
    await reopened.locator("#confirm-submit").click();
    await reopened.waitForURL(address + "/");
    await reopened.locator("#history-list").getByText(names[1], { exact: true }).waitFor();
    await reopened.goto(`${address}/open?key=${token}`);
    assert.equal(reopened.url(), address + "/");
    await reopened.locator("header #exit-product").click();
    await reopened.getByRole("status").filter({ hasText: "برنامه بسته شد" }).waitFor();
    assert.deepEqual(errors, []);
    console.log("Drawer, backdrop, palette, font, version, mobile layout, setup, browser reopen and model import passed.");
  } finally {
    await context.request.post(address + "/api/exit").catch(() => {});
    await browser.close();
  }
}

verify().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
