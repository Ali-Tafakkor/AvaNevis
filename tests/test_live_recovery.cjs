"use strict";

const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const vm = require("node:vm");
const { chromium } = require("playwright-core");

const ROOT = path.resolve(__dirname, "..");

test("the AudioWorklet sends the final packet before its command-specific acknowledgement", () => {
  const sent = [];
  let Processor;
  const ctx = vm.createContext({ sampleRate: 16000, AudioWorkletProcessor: class {
    constructor() { this.port = { postMessage: value => sent.push(value) }; }
  }, registerProcessor: (_name, value) => { Processor = value; } });
  vm.runInContext(readFileSync(path.join(ROOT, "static", "live-processor.js"), "utf8"), ctx);
  const processor = new Processor({ processorOptions: { packetSeconds: 4 } });
  processor.process([[[0.1, 0.2, -0.3]]]);
  processor.port.onmessage({ data: { command: "pause", id: 1 } });
  assert.equal(sent[0].byteLength, 6);
  assert.equal(sent[1].flushed, 1);
  processor.port.onmessage({ data: { command: "stop", id: 2 } });
  assert.equal(sent[2].flushed, 2);
  assert.equal(processor.listening, false);
  processor.port.onmessage({ data: "resume" });
  assert.equal(processor.listening, true);
});

test("native sample rates produce correctly sized 16 kHz packets across callbacks", () => {
  for (const sampleRate of [16000, 44100, 48000, 96000]) {
    const sent = [];
    let Processor;
    const ctx = vm.createContext({ sampleRate, AudioWorkletProcessor: class {
      constructor() { this.port = { postMessage: value => sent.push(value) }; }
    }, registerProcessor: (_name, value) => { Processor = value; } });
    vm.runInContext(readFileSync(path.join(ROOT, "static", "live-processor.js"), "utf8"), ctx);
    const processor = new Processor({ processorOptions: { packetSeconds: 0.32 } });
    for (let i = 0; i < sampleRate; i += 128) {
      processor.process([[new Float32Array(Math.min(128, sampleRate - i)).fill(0.25)]]);
    }
    processor.port.onmessage({ data: { command: "stop", id: 8 } });
    assert.equal(sent.pop().flushed, 8);
    assert.deepEqual(sent.map(p => p.byteLength), [10240, 10240, 10240, 1280]);
    assert.ok(sent.every(part => new Int16Array(part).every(sample => sample === 8192)));
  }
});

test("automatic reports wait for live capture and its naming dialog, even across pending requests", async () => {
  const script = readFileSync(path.join(ROOT, "static", "support.js"), "utf8");
  const browser = await chromium.launch({ executablePath: process.env.WHISPER_QA_CHROME ||
    "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true });
  try {
    const page = await browser.newPage();
    const errors = [];
    page.on("pageerror", error => errors.push(error.message));
    const controls = new Set([...script.matchAll(/get\("([\w-]+)"\)/g)].map(match => match[1]));
    controls.delete("fault-report");
    await page.setContent('<dialog id="naming"></dialog><dialog id="fault-report">' +
      '<div class="support-content"></div><div class="support-success"></div></dialog>' +
      [...controls].map(id => '<button id="' + id + '"></button>').join(""));
    await page.evaluate(() => {
      window.avaLive = { active: true };
      window.calls = [];
      window.setInterval = fn => { window.poll = fn; };
      window.fetch = async (url, options) => {
        const action = options.body ? JSON.parse(options.body).action :
          url.endsWith("pending?alert=1") ? "list" : "read";
        window.calls.push(action);
        if (window.beginAt === action) window.avaLive.active = true;
        if (action === "list") return Response.json({ alert: "queued" });
        if (action === "read") return Response.json({ id: "queued", revision: 1, online: true,
          report: { code: "webview_error" }, message: "نمونه", destination: "local test" });
        return new Response(null, { status: 204 });
      };
    });
    await page.addScriptTag({ content: script });
    const check = () => page.evaluate(() => ({
      calls: window.calls, opened: document.getElementById("fault-report").open,
    }));
    assert.deepEqual(await check(), { calls: [], opened: false });
    for (const [phase, expected] of [["list", ["list"]], ["read", ["list", "read"]]]) {
      await page.evaluate(async phase => {
        window.calls = [];
        window.beginAt = phase;
        window.avaLive.active = false;
        await window.poll();
        await window.poll();
      }, phase);
      assert.deepEqual(await check(), { calls: expected, opened: false });
    }
    await page.evaluate(async () => {
      window.calls = [];
      window.beginAt = "";
      document.getElementById("naming").showModal();
      window.avaLive.active = false;
      await window.poll();
    });
    assert.deepEqual(await check(), { calls: [], opened: false });
    await page.evaluate(async () => {
      document.getElementById("naming").close();
      await window.poll();
      await window.poll();
    });
    assert.deepEqual(await check(), { calls: ["list", "read", "offered"], opened: true });
    assert.deepEqual(errors, []);
  } finally { await browser.close(); }
});

test("Mac permission guide allows recheck, distinguishes busy devices and stops late streams", async () => {
  const browser = await chromium.launch({ executablePath: process.env.WHISPER_QA_CHROME ||
    "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true });
  const errors = [];
  try {
    const page = await browser.newPage();
    page.on("pageerror", error => errors.push(error.message));
    await page.setContent(`<dialog id="permissions-dialog" data-platform="macos" data-version="2.0.3">
      <button id="permissions-probe">Probe</button><button id="permissions-later">Later</button>
      <button id="permissions-done">Done</button><span id="permissions-status"></span></dialog>`);
    await page.evaluate(() => {
      const lab = window.lab = {attempt:0, closed:0, states:[]};
      const timeout = window.setTimeout;
      window.setTimeout = (fn, delay) => timeout(fn, delay === 20000 ? 25 : delay);
      Object.defineProperty(navigator, "mediaDevices", {value: {getUserMedia: async () => {
        if (++lab.attempt === 1) throw new DOMException("denied", "NotAllowedError");
        if (lab.attempt === 2) throw new DOMException("busy", "NotReadableError");
        if (lab.attempt === 3) await new Promise(resolve => timeout(resolve, 120));
        return {getTracks: () => [{stop: () => lab.closed++}]};
      }}});
      window.fetch = async (url, opts) => {
        if (url !== "/api/permissions") return new Response(null, {status:204});
        const data = JSON.parse(opts.body);
        lab.states.push(data.microphone);
        return new Response(JSON.stringify(data));
      };
    });
    await page.addScriptTag({path: path.join(ROOT, "static", "permissions.js")});
    for (const message of ["System Settings", "مشغول", "زمان بررسی", "موفق"]) {
      await page.locator("#permissions-probe").click();
      await page.waitForFunction(text => document.querySelector("#permissions-status").textContent.includes(text), message);
    }
    await page.waitForFunction(() => lab.closed === 2);
    assert.deepEqual(await page.evaluate(() => lab.states), ["denied", "unknown", "unknown", "granted"]);
    assert.deepEqual(errors, []);
  } finally { await browser.close(); }
});

function fixture() {
  const ids = ["open-live", "live-model-control", "live-model-next", "live-language-control",
    "live-device-controls", "live-status", "live-signal", "live-start", "live-pause", "live-finish",
    "live-cancel", "live-close", "live-text", "live-confirmed", "live-preview-text", "live-meter",
    "live-engine", "live-model-hint", "live-recording", "live-time"];
  return `<div id="live-card" data-goya-live="false"></div>
    <select id="model"><option value="shenava-koochik">Shenava</option></select>
    <select id="live-model"><option value="shenava-koochik" data-packet-seconds="4">Shenava</option></select>
    <select id="live-language"><option value="fa">FA</option></select>
    <select id="live-device"><option value="stub-mic">Mic</option></select>
    ${ids.map(id => `<button id="${id}">${id}</button>`).join("")}`;
}

test("live capture requires an installed language, including after an in-place model change", async () => {
  const browser = await chromium.launch({ executablePath: process.env.WHISPER_QA_CHROME ||
    "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true });
  const errors = [];
  try {
    const page = await browser.newPage();
    page.on("pageerror", error => errors.push(error.message));
    await page.setContent(fixture());
    await page.evaluate(() => {
      const byId = id => document.getElementById(id);
      byId("live-card").dataset.goyaLive = "true";
      byId("model").options[0].disabled = true;
      // The file selector also offers Gooya before installation to allow downloads.
      const option = new Option("Gooya", "tinyasr-en-fa");
      option.dataset.goyaLanguages = JSON.stringify({ fa: false, en: false, ar: false });
      byId("model").add(option);
      byId("live-model").add(new Option("Choose", ""), 0);
      byId("live-model").add(new Option("Gooya", "tinyasr-en-fa"));
      byId("live-model").value = "";
      const direct = document.createElement("select");
      direct.id = "direct-model";
      direct.add(new Option("Gooya", "tinyasr-en-fa"));
      direct.add(new Option("Shiva", "shenava-koochik"));
      document.body.appendChild(direct);
      byId("live-language").add(new Option("EN", "en"));
      byId("live-language").add(new Option("AR", "ar"));
    });
    await page.addScriptTag({path: path.join(ROOT, "static", "live.js")});
    const open = page.locator("#open-live");
    const model = page.locator("#live-model");
    assert.ok(await open.isDisabled());
    assert.ok(await page.locator("#live-model-hint").isVisible());
    for (const shiva of [false, true]) {
      for (const mask of [1, 2, 4, 3, 5, 6, 7, 0]) {
        const ready = {fa: Boolean(mask & 1), en: Boolean(mask & 2), ar: Boolean(mask & 4)};
        await page.evaluate(({ready, shiva}) => {
          const options = document.getElementById("model").options;
          options[0].disabled = !shiva;
          options[1].dataset.goyaLanguages = JSON.stringify(ready);
          // /api/system may complete after the original models-changed event.
        }, {ready, shiva});
        assert.equal(await open.isEnabled(), shiva || Boolean(mask));
        assert.equal(await model.locator('[value="tinyasr-en-fa"]').isEnabled(), Boolean(mask));
        assert.equal(await model.locator('[value="shenava-koochik"]').isEnabled(), shiva);
        assert.equal(await page.locator('#direct-model [value="tinyasr-en-fa"]').isEnabled(), ready.fa);
        assert.equal(await page.locator('#direct-model [value="shenava-koochik"]').isEnabled(), shiva);
        if (mask) {
          await model.selectOption("tinyasr-en-fa");
          const selected = await page.locator("#live-language").inputValue();
          assert.ok(ready[selected]);
          for (const [lang, enabled] of Object.entries(ready)) {
            assert.equal(await page.locator(`#live-language option[value="${lang}"]`).isEnabled(), enabled);
          }
        } else {
          assert.equal(await model.inputValue(), "");
          assert.ok(await page.locator("#live-model-next").isDisabled());
        }
      }
    }
    assert.deepEqual(errors, []);
  } finally { await browser.close(); }
});

async function prepare(page, behavior, selected = "stub-mic") {
  await page.setContent(fixture());
  await page.locator("#live-device option").evaluate((opt, id) => { opt.value = id; }, selected);
  await page.evaluate(behavior => {
    // A real browser without AbortSignal.timeout, as on some older engines.
    Object.defineProperty(AbortSignal, "timeout", { value: undefined, configurable: true });
    const track = new EventTarget();
    track.stop = () => {};
    const stream = { getTracks: () => [track], getAudioTracks: () => [track] };
    Object.defineProperty(navigator, "mediaDevices", { configurable: true,
      value: Object.assign(new EventTarget(), { getUserMedia: async () => stream,
        enumerateDevices: async () => [{ kind: "audioinput", deviceId: "stub-mic" }] }) });
    const lab = window.lab = { behavior, track, commands: [], diagnostics: [], packets: [], finished: false,
      finishCalls: 0, requests: 0 };
    window.AudioContext = class {
      constructor() { this.sampleRate = 16000; this.state = "running"; this.audioWorklet = { addModule: async () => {} }; }
      resume() { return Promise.resolve(); }
      close() { this.state = "closed"; return Promise.resolve(); }
      createAnalyser() { return { fftSize: 256, getFloatTimeDomainData() {}, connect(next) { return next; } }; }
      createMediaStreamSource() { return { connect(next) { return next; } }; }
    };
    window.AudioWorkletNode = class {
      constructor() {
        this.port = lab.port = { postMessage(data) {
          lab.commands.push(data);
          if (data === "resume") return;
          if (lab.behavior === "throw") throw new Error("detached port");
          if (lab.behavior === "ack") queueMicrotask(() => lab.port.onmessage({ data: { flushed: data.id } }));
          if (lab.behavior === "legacy") queueMicrotask(() => lab.port.onmessage({ data: "flushed" }));
        } };
      }
      connect(next) { return next; }
    };
    window.fetch = async (url, options = {}) => {
      const method = options.method || "GET";
      const json = (body, status = 200) => new Response(JSON.stringify(body), { status });
      lab.requests++;
      if (url === "/api/live/diagnostics") { lab.diagnostics.push(JSON.parse(options.body)); return new Response(null, { status: 204 }); }
      if (!options.signal) throw new Error("request missing timeout signal");
      if (url === "/api/live" && method === "POST") return json({ id: "test", packet_seconds: 4 }, 201);
      if (url.includes("/chunks/")) { lab.packets.push(options.body.byteLength); return new Response(null, { status: 204 }); }
      if (url.endsWith("/finish")) { lab.finishCalls++; lab.finished = true; return new Response(null, { status: 204 }); }
      return json({ text: [], preview: "", recorded_seconds: 1, device: "cpu", status: lab.finished ? "completed" : "transcribing" });
    };
  }, behavior);
  await page.addScriptTag({ path: path.join(ROOT, "static", "live.js") });
  await page.locator("#live-start").click();
  await page.waitForFunction(() => window.lab.port?.onmessage);
  await page.evaluate(() => lab.port.onmessage({ data: new ArrayBuffer(16) }));
  await page.waitForFunction(() => lab.packets.length === 1);
}

test("losing an explicit microphone saves once, even when the audio service keeps its track alive", async () => {
  const browser = await chromium.launch({ executablePath: process.env.WHISPER_QA_CHROME ||
    "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true });
  try {
    for (const mode of ["missing", "paused", "empty", "default", "late"]) {
      const page = await browser.newPage();
      const errors = [];
      page.on("pageerror", error => errors.push(error.message));
      try {
        await prepare(page, "ack", mode === "default" ? "default" : "stub-mic");
        await page.evaluate(async () => {
          const media = navigator.mediaDevices;
          lab.emit = async inputs => {
            media.enumerateDevices = inputs;
            media.dispatchEvent(new Event("devicechange"));
            await new Promise(resolve => setTimeout(resolve, 10));
          };
          // Unavailable lists, hidden identifiers and a camera change are not evidence of disconnection.
          await lab.emit(async () => { throw new Error("unavailable"); });
          await lab.emit(async () => [{kind:"audioinput", deviceId:""}]);
          await lab.emit(async () => [{kind:"videoinput", deviceId:"camera"}, {kind:"audioinput", deviceId:"stub-mic"}]);
          // A slow enumeration returns after a newer device notification.
          await lab.emit(() => new Promise(resolve => { lab.slow = resolve; }));
          await lab.emit(async () => [{kind:"audioinput",deviceId:"stub-mic"}]);
          lab.slow?.([]);
        });
        assert.ok(await page.evaluate(() => window.avaLive.active && !lab.finishCalls));
        if (mode === "paused") await page.locator("#live-pause").click();
        await page.evaluate(async mode => {
          if (mode === "late") await lab.emit(() => new Promise(resolve => { lab.late = resolve; }));
          else await lab.emit(async () => mode === "empty" ? [] : [{kind:"audioinput",deviceId:"another"}]);
        }, mode);
        if (mode === "default" || mode === "late") {
          assert.ok(await page.evaluate(() => window.avaLive.active && !lab.finishCalls));
          await page.locator("#live-finish").click();
          if (mode === "late") await page.evaluate(() => lab.late([]));
        }
        await page.waitForFunction(() => lab.finishCalls === 1 && !window.avaLive.active, null, {timeout: 5000});
        const result = await page.evaluate(async () => {
          lab.track.dispatchEvent(new Event("ended"));
          let checked = false;
          await lab.emit(async () => { checked = true; return []; });
          return { checked, packets:lab.packets, finish:lab.finishCalls,
            missing:lab.diagnostics.filter(d => d.error === "device_missing").length };
        });
        assert.deepEqual(result, { checked:false, packets:[16], finish:1,
          missing:["default", "late"].includes(mode) ? 0 : 1 }, mode);
        assert.deepEqual(errors, [], mode);
      } finally { await page.close(); }
    }
  } finally { await browser.close(); }
});

test("recording recovers from missing timeout API, failed/late flush and overlapping pause and stop", async () => {
  const browser = await chromium.launch({ executablePath: process.env.WHISPER_QA_CHROME ||
    "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true });
  try {
    for (const behavior of ["ack", "throw", "legacy", "hold"]) {
      const page = await browser.newPage();
      const errors = [];
      page.on("pageerror", error => errors.push(error.message));
      try {
        await prepare(page, behavior);
        if (behavior === "hold") {
          await page.locator("#live-pause").click();
          await page.waitForFunction(() => lab.commands.length === 1);
          await page.evaluate(() => lab.track.dispatchEvent(new Event("ended")));
          await page.waitForFunction(() => lab.commands.length === 2);
          // A delayed pause ACK must not complete the stop request.
          await page.evaluate(() => lab.port.onmessage({ data: { flushed: lab.commands[0].id } }));
          await page.waitForTimeout(75);
          assert.equal(await page.evaluate(() => lab.finishCalls), 0);
          await page.evaluate(() => lab.port.onmessage({ data: { flushed: lab.commands[1].id } }));
        } else {
          await page.locator("#live-finish").click();
        }
        await page.waitForFunction(() => lab.finishCalls === 1, null, { timeout: 5000 });
        await page.waitForFunction(() => document.getElementById("live-recording").hidden, null, { timeout: 5000 });
        const result = await page.evaluate(() => ({ packets: lab.packets, diagnostics: lab.diagnostics,
          finishCalls: lab.finishCalls }));
        assert.deepEqual(result.packets, [16]);
        assert.equal(result.finishCalls, 1);
        if (["throw", "legacy"].includes(behavior)) {
          assert.ok(result.diagnostics.some(item => item.error === "capture_error"));
        }
        assert.deepEqual(errors, [], behavior);
      } finally { await page.close(); }
    }
  } finally { await browser.close(); }
});
