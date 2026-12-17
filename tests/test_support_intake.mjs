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

test("the intake rejects surplus or private diagnostic fields", async () => {
  const { rows, post } = receiver();
  for (const data of [
    { ...extended, schema: 1 },
    { ...extended, details: { conversions: Array(4).fill(conversion) } },
    { ...extended, details: { conversions: [{ ...conversion, transcript: "private" }] } },
    { ...extended, details: { conversions: [{ ...conversion, attempts: [{ backend: "native", path: "test.wav" }] }] } },
    { ...extended, details: { activity: [{ ...extended.details.activity[0], error: "C:\\private.wav" }] } },
    { ...extended, details: { audio: "private" } },
  ]) {
    assert.equal((await post(data)).status, 400);
  }
  assert.equal(rows.size, 0);
});

test("the intake advertises and stores the complete error archive", async () => {
  const { rows, post } = receiver();
  const capability = await intake.fetch(new Request("https://support.invalid/v1/capabilities"));
  assert.deepEqual(await capability.json(), { report_schemas: [1, 2, 3], max_report_bytes: 524288 });
  const errors = Array.from({ length: 200 }, (_, index) => ({ ...fault, id: index.toString(16).padStart(32, "0") }));
  const report = { ...extended, schema: 3, errors };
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
