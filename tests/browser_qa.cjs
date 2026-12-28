const assert = require("node:assert/strict");
const path = require("node:path");
const { chromium } = require("playwright-core");

const address = process.env.WHISPER_QA_ADDRESS || "http://127.0.0.1:7860";
assert.ok(["localhost", "127.0.0.1"].includes(new URL(address).hostname));
const sampleAudio = process.env.WHISPER_QA_AUDIO;
const batchAudio = JSON.parse(process.env.WHISPER_QA_BATCH_AUDIO || "[]");
const modelKeys = ["givia-persian-turbo", "nava-ct2"];

async function chooseFiles(page, files) {
  const [picker] = await Promise.all([
    page.waitForEvent("filechooser"),
    page.locator("#drop-zone").click(),
  ]);
  assert.equal(picker.isMultiple(), true);
  await picker.setFiles(files);
}

async function startBatch(page) {
  const [upload] = await Promise.all([
    page.waitForResponse((response) => response.url().endsWith("/api/batches") && response.request().method() === "POST"),
    page.locator("#submit-button").click(),
  ]);
  assert.equal(upload.status(), 202, await upload.text());
  return upload.json();
}

async function verifyTranscription(page, model) {
  await chooseFiles(page, sampleAudio);
  const batch = await startBatch(page);
  const [{ id }] = batch.jobs;
  const result = page.locator("#result-card:not([hidden]), #error-card:not([hidden])");
  await result.waitFor({ timeout: 180_000 });
  assert.equal(await result.getAttribute("id"), "result-card", await result.innerText());

  const jobResponse = await page.request.get(`${address}/api/jobs/${id}`);
  assert.equal(jobResponse.status(), 200);
  const job = await jobResponse.json();
  assert.equal(job.requested_model, model);
  assert.equal(job.detected_language, "fa");
  assert.equal(job.status, "completed");
  assert.match(job.transcript, /\p{Script=Arabic}/u);
  assert.equal(await page.locator("#transcript").inputValue(), job.transcript);
  assert.ok(job.segments.length > 0);
  let lastEnd = 0;
  for (const segment of job.segments) {
    assert.ok(segment.end > segment.start && segment.end <= job.duration_seconds + 0.01);
    if (model === "nava-ct2") {
      assert.ok(segment.start >= lastEnd && segment.end - segment.start <= 28.002);
      lastEnd = segment.end;
    }
  }
  if (model === "nava-ct2" && process.env.WHISPER_QA_LONG_AUDIO === "1") {
    assert.ok(job.duration_seconds > 30 && job.segments.length > 1 && lastEnd > 30);
  }

  const pdf = await page.request.get(`${address}${await page.locator("#download-pdf").getAttribute("href")}`);
  assert.equal(pdf.status(), 200);
  assert.equal((await pdf.body()).subarray(0, 4).toString(), "%PDF");
  const markdown = await page.request.get(`${address}${await page.locator("#download-md").getAttribute("href")}`);
  assert.equal(markdown.status(), 200);
  const plain = value => value.replace(/\s+/gu, " ").trim();
  assert.equal(plain(await markdown.text()), plain(job.transcript));
  console.log(JSON.stringify({ model, duration: job.duration_seconds, segments: job.segments.length, lastSegmentEnd: job.segments.at(-1).end }));
  await page.locator("#new-job").click();
}

async function verifyBatch(page) {
  const names = batchAudio.map((audio) => path.basename(audio));
  await page.setViewportSize({ width: 390, height: 820 });
  await chooseFiles(page, batchAudio.slice(0, 2));
  await chooseFiles(page, batchAudio[2]);
  assert.deepEqual(await page.locator("#selected-files strong").allTextContents(), names);
  await page.getByRole("button", { name: `بالا بردن ${names[2]}`, exact: true }).click();
  await page.getByRole("button", { name: `بالا بردن ${names[2]}`, exact: true }).click();
  const order = [names[2], names[0], names[1]];
  assert.deepEqual(await page.locator("#selected-files strong").allTextContents(), order);
  assert.equal(await page.locator("#selected-files").evaluate((list) => list.scrollWidth <= list.clientWidth), true);

  const batch = await startBatch(page);
  assert.deepEqual(batch.jobs.map((job) => job.original_name), order);
  await page.waitForURL(new RegExp(`batch=${batch.id}`));
  await page.reload();
  await page.waitForFunction(n=>document.querySelectorAll('#batch-files [data-status="completed"]').length===n,order.length,{timeout:180_000});
  assert.deepEqual(await page.locator("#batch-files strong").allTextContents(), order);

  const reports = [];
  for (const summary of batch.jobs) {
    const response = await page.request.get(`${address}/api/jobs/${summary.id}`);
    const job = await response.json();
    assert.equal(job.status, "completed", job.error);
    assert.match(job.transcript, /\p{Script=Arabic}/u);
    reports.push(job);
    await page.getByRole("button", { name: `مشاهدهٔ متن ${job.original_name}`, exact: true }).click();
    await page.locator("#result-card").waitFor();
    assert.equal(await page.locator("#result-title").innerText(), job.original_name);
    assert.equal(await page.locator("#transcript").inputValue(), job.transcript);
    await page.locator("#copy-button").click();
    await page.locator("#copy-feedback:not([hidden])").waitFor();
    assert.equal(await page.evaluate(() => window.copiedText), job.transcript);

    const md = await page.request.get(`${address}${await page.locator("#download-md").getAttribute("href")}`);
    assert.equal(md.status(), 200);
    assert.equal((await md.text()).replace(/\s+/gu, " ").trim(), job.transcript.replace(/\s+/gu, " ").trim());
    const pdf = await page.request.get(`${address}${await page.locator("#download-pdf").getAttribute("href")}`);
    assert.equal(pdf.status(), 200);
    assert.equal((await pdf.body()).subarray(0, 4).toString(), "%PDF");
  }
  assert.equal(new Set(reports.map((job) => job.transcript)).size, 3);
  for (let index = 1; index < reports.length; index++) {
    assert.ok(Date.parse(reports[index - 1].finished_at) <= Date.parse(reports[index].started_at));
  }
  await page.locator("#new-job").click();
  await page.locator("#last-batch").click();
  await page.locator("#new-job").waitFor();
  assert.deepEqual(await page.locator("#batch-files strong").allTextContents(), order);
  console.log(`Batch order, refresh, copy and exports verified for: ${order.join(", ")}`);
}

(async () => {
  const browser = await chromium.launch({
    headless: true,
    executablePath: process.env.WHISPER_QA_BROWSER || undefined,
  });
  try {
    const page = await browser.newPage();
    await page.addInitScript(() => {
      Object.defineProperty(navigator, "clipboard", {
        value: { writeText: async (value) => { window.copiedText = value; } },
      });
    });
    const home = await page.goto(address, { waitUntil: "networkidle" });
    assert.equal(home.status(), 200);
    assert.equal(await page.locator("html").getAttribute("dir"), "rtl");
    assert.equal(await page.locator("#submit-button").isDisabled(), true);
    const available = await page.locator("#model option:enabled").evaluateAll((options) => options.map((option) => option.value));
    assert.deepEqual(available, modelKeys);
    assert.equal(await page.locator("#model").inputValue(), "givia-persian-turbo");

    for (const model of modelKeys) {
      await page.locator("#model").selectOption(model);
      assert.equal(await page.locator("#language").inputValue(), "fa");
      assert.equal(await page.locator("#language").isDisabled(), true);
      if (sampleAudio) await verifyTranscription(page, model);
    }
    if (batchAudio.length === 3) await verifyBatch(page);
    console.log("Both Persian models are selectable.");
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
