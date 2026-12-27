import assert from "node:assert/strict";
import test from "node:test";
import intake from "../support/intake.mjs";

const base = {
  schema: 1, id: "0123456789abcdef0123456789abcdef", version: "1.9.1",
  at: "2026-12-11T00:00:00+00:00", code: "manual_report", phase: "request",
};
const conversion = {
  at: base.at, input: "file", model: "tinyasr-en-fa", status: "completed", audio_ms: 4904150,
  device: "direct3d", threads: 4, attempts: [{
    backend: "direct3d", device: "direct3d", probe_cpu_ms: 471, probe_gpu_ms: 370,
    adapter: { name: "AMD Radeon 780M Graphics", vendor: 4098, vram_mib: 407 },
  }],
};
const extended = {
  ...base, schema: 2, details: {
    conversions: [conversion],
    activity: [
      { at: base.at, area: "model_setup", event: "failed", phase: "transfer", error: "http_status", http_status: 503 },
      { at: base.at, area: "microphone", event: "failed", phase: "permission", error: "permission_denied" },
      { at: base.at, area: "export", event: "failed", phase: "request", format: "docx" },
    ],
  },
};
const fault = {
  id: "a".repeat(32), version: "1.8.0", at: "2025-01-01T10:00:00+00:00",
  code: "worker_exit", phase: "decode", model: "shenava-rizeh-v1.6", exit_code: "C0000005",
};

function receiver() {
  const rows = new Map();
  const env = {
    REPORTS: {
      prepare(sql) {
        return { bind(id, body) {
          return { async first() {
            if (sql.startsWith("INSERT") && !rows.has(id)) {
              rows.set(id, JSON.parse(body));
              return { id };
            }
            return sql.startsWith("SELECT") && rows.has(id) ? { id } : null;
          } };
        } };
      },
    },
  };
  const post = data => intake.fetch(new Request("https://support.invalid/v1/reports", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(data),
  }), env);
  return { rows, post };
}

test("the intake stores full diagnostics and accepts legacy reports", async () => {
  const { rows, post } = receiver();
  assert.equal((await post(extended)).status, 201);
  assert.deepEqual(rows.get(base.id), extended);
  assert.deepEqual(await (await post(extended)).json(), { id: base.id });
  assert.equal(rows.size, 1);
  assert.equal((await post({ ...base, id: "b".repeat(32) })).status, 201);
  assert.equal((await post({ ...base, id: "c".repeat(32), code: "feedback", message: "پیشنهاد" })).status, 201);
});

test("Android feedback accepts Persian text and emoji without diagnostic metadata", async () => {
  const { rows, post } = receiver();
  const message = "ا".repeat(498) + "\n🎤";
  const feedback = { ...base, code: "feedback", version: "0.7.0", message };
  const response = await post(feedback);
  assert.equal(response.status, 201);
  assert.deepEqual(await response.json(), { id: base.id });
  assert.deepEqual(rows.get(base.id), feedback);
  for (const data of [{ message: "" }, { message: message + "!" }, { details: {} }, { schema: 2 }]) {
    assert.equal((await post({ ...feedback, ...data })).status, 400);
  }
});

test("the intake accepts categorized Android capture and update diagnostics", async () => {
  const { rows, post } = receiver();
  const live = { at: base.at, input: "live", model: "tinyasr-en-fa", status: "completed", audio_ms: 7500 };
  const report = {
    ...base, version: "0.5.1", schema: 2, details: {
      conversions: [
        live,
        { ...live, input: "system_audio", status: "failed", last_phase: "capture", error: "no_audio_signal" },
      ],
      activity: [
        { at: base.at, area: "system_audio", event: "rejected", phase: "permission", error: "permission_denied" },
        { at: base.at, area: "update", event: "failed", phase: "request", error: "timeout" },
        { at: base.at, area: "update", event: "failed", phase: "update", error: "rate_limit", http_status: 429 },
      ],
    },
  };
  assert.equal((await post(report)).status, 201);
  assert.deepEqual(rows.get(base.id), report);
  assert.equal((await post({
    ...report, details: { conversions: [{ ...report.details.conversions[1], source_app: "com.example" }] },
  })).status, 400);
});

test("audio export diagnostics distinguish conversion, sharing and saving without file details", async () => {
  const { rows, post } = receiver();
  const audio = { at: base.at, area: "export", event: "failed", phase: "decode", format: "mp3",
    audio_action: "share_text", audio_source: "live", error: "media_error" };
  const activity = [
    audio,
    { ...audio, event: "ready", phase: "request", format: "wav", error: undefined },
    { ...audio, phase: "transfer", format: "m4a", audio_source: "microphone", audio_action: "save", error: "disk_full" },
    { ...audio, phase: "request", format: "wav", audio_source: "system_audio", audio_action: "share", error: "unavailable" },
    { ...audio, phase: "request", format: "wav", audio_source: "keyboard", audio_action: "share", error: "unavailable" },
  ];
  const report = { ...base, schema: 2, version: "0.5.1", details: { activity } };
  assert.equal((await post(report)).status, 201);
  assert.deepEqual(rows.get(base.id), JSON.parse(JSON.stringify(report)));
  for (const bad of [{ uri: "file:///x" }, { audio_action: "private" }, { audio_source: "a.wav" }, { format: "a.mp3" }]) {
    assert.equal((await post({ ...report, details: { activity: [{ ...audio, ...bad }] } })).status, 400);
  }
});

test("keyboard and Rizeh diagnostics contain no typed text or host package", async () => {
  const { rows, post } = receiver();
  const item = { at: base.at, input: "keyboard", model: "shenava-rizeh-v1.6", status: "completed" };
  const activity = [{ at: base.at, area: "keyboard", event: "completed", phase: "finish" }];
  const report = { ...base, schema: 2, version: "0.7.0", details: { conversions: [item], activity } };
  assert.equal((await post(report)).status, 201);
  assert.deepEqual(rows.get(base.id), report);
  for (const extra of [{ text: "private" }, { host_package: "com.example" }]) {
    assert.equal((await post({ ...report, details: { conversions: [{ ...item, ...extra }] } })).status, 400);
  }
});

test("the intake rejects surplus or private diagnostic fields", async () => {
  const { rows, post } = receiver();
  for (const data of [
    { ...extended, schema: 1 },
    { ...extended, details: { conversions: Array(4).fill(conversion) } },
    { ...extended, details: { conversions: [{ ...conversion, transcript: "private" }] } },
    { ...extended, details: { conversions: [{ ...conversion, attempts: [{ backend: "native", path: "test.wav" }] }] } },
    { ...extended, details: { activity: [{ ...extended.details.activity[0], error: "C:\\private.wav" }] } },
    { ...extended, details: { audio: "private" } },
    { ...extended, details: { desktop_platform: "private" } },
  ]) {
    assert.equal((await post(data)).status, 400);
  }
  assert.equal(rows.size, 0);
});

test("the intake advertises and stores the complete error archive", async () => {
  const { rows, post } = receiver();
  const capability = await intake.fetch(new Request("https://support.invalid/v1/capabilities"));
  assert.deepEqual(await capability.json(), { report_schemas: [1, 2, 3], max_report_bytes: 524288, desktop_platform: true });
  const errors = Array.from({ length: 200 }, (_, index) => ({ ...fault, id: index.toString(16).padStart(32, "0") }));
  const report = { ...extended, schema: 3, errors, details: { ...extended.details, desktop_platform: "macos" } };
  assert.ok(JSON.stringify(report).length > 24 * 1024);
  assert.equal((await post(report)).status, 201);
  assert.deepEqual(rows.get(base.id), report);
  for (const invalid of [
    { ...report, errors: undefined },
    { ...report, schema: 2 },
    { ...report, errors: [{ ...fault, path: "private.wav" }] },
    { ...report, errors: [{ ...fault, id: "invalid" }] },
    { ...report, errors: Array(4000).fill(fault) },
  ]) assert.equal((await post(invalid)).status, 400);
});
