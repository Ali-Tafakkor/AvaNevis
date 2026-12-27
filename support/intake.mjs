import diagnostics from "./diagnostics-schema.json" with { type: "json" };

const codes = new Set([
  "worker_exit", "engine_exit", "interrupted", "desktop_error", "webview_error",
  "low_memory", "disk_full", "media_error", "model_error", "gpu_error", "slow_operation", "unexpected_error",
  "manual_report", "feedback",
]);
const phases = new Set(["startup", "load", "decode", "transcribe", "setup", "request", "desktop", "benchmark"]);
const models = new Set(["nava-ct2", "givia-persian-turbo", "shenava-koochik"]);
const sources = new Set(["app.py", "runtime_support.py", "inference_worker.py", "model_setup.py",
  "product_start.py", "transcribe.py", "audio.py", "vad.py", "feature_extractor.py"]);
const numbers = [
  "logical_cpus", "ram_mib", "available_mib", "commit_available_mib", "disk_free_mib",
  "windows_build", "threads", "duration_seconds", "processed_seconds", "min_available_mib", "line",
];
const baseFields = ["schema", "id", "version", "at", "code", "phase"];
const fields = new Set([...baseFields, "model", "device", "exit_code", "source", "graphics", "details", "errors", ...numbers]);
const feedbackFields = new Set([...baseFields, "message"]);
const reportLimit = 512 * 1024;
const legacyReportLimit = 24 * 1024;
const graphicsChoices = {
  stage: ["probe", "load", "inference", "cleanup", "compare"],
  status: ["running", "ready", "unavailable", "failed", "completed"],
  reason: ["no_cuda_device", "unsupported_cuda", "cuda_driver", "cuda_libraries", "gpu_memory", "cuda_kernel",
    "cuda_error", "worker_exit", "slow_operation", "low_memory", "model_error", "disk_full", "unexpected_error"],
  compute_type: ["int8_float16", "float16", "int8_float32"],
};
const graphicsPatterns = {
  name: /^(?:NVIDIA|GeForce|Quadro|Tesla) [A-Za-z0-9 ._+()\/\-]{1,72}$/,
  driver_version: /^[0-9]{1,4}(?:\.[0-9]{1,4}){1,3}$/,
};
const graphicsNumbers = ["vram_available_mib", "vram_total_mib", "cuda_ms", "cpu_ms"];
const graphicsFields = new Set([...Object.keys(graphicsChoices), ...Object.keys(graphicsPatterns), ...graphicsNumbers]);

function matches(value, pattern) {
  return typeof value === "string" && pattern.test(value);
}

function boundedInteger(value) {
  return Number.isSafeInteger(value) && value >= 0 && value <= 100_000_000;
}

function validGraphics(graphics) {
  return graphics && typeof graphics === "object" && !Array.isArray(graphics)
    && Object.keys(graphics).every((key) => graphicsFields.has(key))
    && graphicsChoices.stage.includes(graphics.stage) && graphicsChoices.status.includes(graphics.status)
    && Object.entries(graphicsChoices).every(([key, choices]) => !(key in graphics) || choices.includes(graphics[key]))
    && Object.entries(graphicsPatterns).every(([key, pattern]) => !(key in graphics) || matches(graphics[key], pattern))
    && graphicsNumbers.every((key) => !(key in graphics) || boundedInteger(graphics[key]));
}

const diagnosticPatterns = {
  hardware_name: /^[A-Za-z0-9][A-Za-z0-9 .&+()_\-]{0,95}$/,
  timestamp: /^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\+00:00$/,
  hex_code: /^[A-F0-9]{8}$/,
  report_id: /^[a-f0-9]{32}$/,
  version: /^[0-9.]{1,24}$/,
};

function validDiagnostic(value, rule) {
  if (typeof rule === "object") {
    return Array.isArray(value) && value.length <= rule.max && value.every(item => validDiagnostic(item, rule.items));
  }
  if (Object.hasOwn(diagnostics.objects, rule)) {
    const fields = diagnostics.objects[rule];
    return value !== null && typeof value === "object" && !Array.isArray(value)
      && (diagnostics.required[rule] || []).every(key => Object.hasOwn(value, key))
      && Object.entries(value).every(([key, item]) => Object.hasOwn(fields, key) && validDiagnostic(item, fields[key]));
  }
  if (rule === "number") return Number.isSafeInteger(value) && value >= 0 && value <= 2_147_483_647;
  if (Object.hasOwn(diagnosticPatterns, rule)) {
    return typeof value === "string" && !/[\r\n]/.test(value) && diagnosticPatterns[rule].test(value);
  }
  return diagnostics.enums[rule].includes(value);
}

function valid(report) {
  if (!report || typeof report !== "object" || ![1, 2, 3].includes(report.schema) || !matches(report.id, /^[a-f0-9]{32}$/)
    || !matches(report.version, /^[0-9.]{1,24}$/)
    || !matches(report.at, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\+00:00$/)
    || !codes.has(report.code) || !phases.has(report.phase)) return false;
  if (report.code === "feedback") {
    return report.schema === 1 && report.phase === "request" && Object.keys(report).every((key) => feedbackFields.has(key))
      && typeof report.message === "string" && Boolean(report.message.trim())
      && [...report.message].length <= 500 && !/[\x00-\x08\x0b\x0c\x0e-\x1f\ud800-\udfff]/u.test(report.message);
  }
  return Object.keys(report).every((key) => fields.has(key))
    && (report.schema === 1 ? !("details" in report) : validDiagnostic(report.details, "details"))
    && (report.schema === 3
      ? Array.isArray(report.errors) && report.errors.every(item => validDiagnostic(item, "fault"))
      : !("errors" in report))
    && (!("model" in report) || models.has(report.model))
    && (!("device" in report) || ["cpu", "cuda"].includes(report.device))
    && (!("exit_code" in report) || matches(report.exit_code, /^[0-9A-F]{8}$/))
    && (!("source" in report) || sources.has(report.source))
    && (!("graphics" in report) || validGraphics(report.graphics))
    && numbers.every((key) => !(key in report) || boundedInteger(report[key]));
}

async function readBody(request) {
  const chunks = [];
  let size = 0;
  if (!request.body) return null;
  const reader = request.body.getReader();
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > reportLimit) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.length;
  }
  const report = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
  return size > legacyReportLimit && report?.schema !== 3 ? null : report;
}

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname;
    if (path === "/v1/capabilities" && request.method === "GET") {
      return Response.json({ report_schemas: [1, 2, 3], max_report_bytes: reportLimit, desktop_platform: true },
        { headers: { "Cache-Control": "no-store" } });
    }
    if (path !== "/v1/reports" || request.method !== "POST") {
      return new Response(null, { status: 404 });
    }
    if (!(request.headers.get("Content-Type") || "").toLowerCase().startsWith("application/json")) {
      return new Response(null, { status: 415 });
    }
    const ip = request.headers.get("CF-Connecting-IP") || "unknown";
    if ((env.CLIENT_LIMIT && !(await env.CLIENT_LIMIT.limit({ key: ip })).success)
      || (env.INTAKE_LIMIT && !(await env.INTAKE_LIMIT.limit({ key: "all" })).success)) {
      return new Response(null, { status: 429, headers: { "Retry-After": "60" } });
    }
    let report;
    try {
      report = await readBody(request);
    } catch {
      return new Response(null, { status: 400 });
    }
    if (!valid(report)) return new Response(null, { status: 400 });
    const accepted = await env.REPORTS.prepare(
      "INSERT INTO reports (id, received_at, body) SELECT ?, datetime('now'), ? "
        + "WHERE (SELECT count(*) FROM reports WHERE received_at >= datetime('now', '-1 day')) < 120 "
        + "ON CONFLICT(id) DO NOTHING RETURNING id",
    ).bind(report.id, JSON.stringify(report)).first();
    if (!accepted && !await env.REPORTS.prepare("SELECT id FROM reports WHERE id = ?").bind(report.id).first()) {
      return new Response(null, { status: 429, headers: { "Retry-After": "3600" } });
    }
    return Response.json({ id: report.id }, { status: 201, headers: { "Cache-Control": "no-store" } });
  },
};
