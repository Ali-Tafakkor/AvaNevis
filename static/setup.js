const actions = [...document.querySelectorAll(".setup-actions[data-model]")];
const cpuThreads = document.querySelector("#cpu-threads");
const cpuThreadStatus = document.querySelector("#cpu-thread-status");
const statusPanel = document.querySelector("#setup-status");
const progress = document.querySelector("#setup-progress");
const message = document.querySelector("#setup-message");
const bytes = document.querySelector("#setup-bytes");
const percent = document.querySelector("#setup-percent");
const pause = document.querySelector("#setup-pause");
const resume = document.querySelector("#setup-resume");
const alternate = document.querySelector("#setup-alternate");
const cancel = document.querySelector("#setup-cancel");
const dismiss = document.querySelector("#setup-dismiss");
const feedback = document.querySelector("#setup-control-feedback");
const numbers = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 1 });
let busy = false;
let submitting = false;
let current = null;
let dismissedError = "";
let requestNumber = 0;
let pollTimer;
const goyaBase = document.querySelector("#goya-base");
const goyaBaseStatus = document.querySelector("#goya-base-status");
let lastBase;

async function refreshBase() {
  if (!goyaBase) return;
  try {
    const response = await fetch("/api/goya/base");
    if (!response.ok) throw new Error();
    const data = await response.json();
    goyaBase.value = data.base;
    const label = data.base === "tinyasr-fa" ? "فارسی اختصاصی جدید" : "فارسی و انگلیسی قبلی";
    goyaBaseStatus.textContent = `مدل فعال: ${label}${data.ready[data.base] ? " (آماده)" : " (نصب نشده)"}.`;
    if (data.pending && current?.state === "working") goyaBaseStatus.textContent += " نسخهٔ انتخابی پس از پایان بررسی فعال می‌شود.";
    if (data.pending && ["error", "cancelled", "paused"].includes(current?.state)) goyaBaseStatus.textContent += " نسخهٔ دیگر هنوز آماده نیست؛ مدل فعال تغییر نکرده است.";
    if (lastBase !== data.base) {
      lastBase = data.base;
      window.dispatchEvent(new Event("models-changed"));
      window.dispatchEvent(new Event("goya-base-changed"));
    }
  } catch { goyaBaseStatus.textContent = "وضعیت مدل پایه دریافت نشد."; }
}

goyaBase?.addEventListener("change", async () => {
  if (busy || submitting) return;
  const choice = goyaBase.value;
  clearTimeout(pollTimer);
  requestNumber += 1;
  submitting = true;
  setBusy(true);
  try {
    const response = await fetch("/api/goya/base", {method: "PUT", headers: {"Content-Type": "application/json"}, body: JSON.stringify({base: choice})});
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || "انتخاب مدل انجام نشد.");
    goyaBaseStatus.textContent = response.status === 202 ? "در حال دریافت و بررسی نسخهٔ انتخابی…" : "مدل پایه تغییر کرد.";
  } catch (error) {
    goyaBase.value = lastBase || "tinyasr-en-fa";
    showStatus(error.message || "انتخاب مدل انجام نشد.", 0);
    dismiss.hidden = false;
  } finally {
    submitting = false;
    setBusy(false);
    poll();
  }
});

if (cpuThreads) {
  let saved = cpuThreads.value;
  cpuThreads.addEventListener("change", async () => {
    cpuThreads.disabled = true;
    cpuThreadStatus.textContent = "در حال ذخیره…";
    try {
      const response = await fetch("/api/hardware/threads", {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ threads: Number(cpuThreads.value) }),
      });
      const data = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(data.error || "تنظیم ذخیره نشد.");
      saved = String(data.threads);
      cpuThreadStatus.textContent = `ذخیره شد. تعداد فعلی برای اجرای بعدی: ${numbers.format(data.effective)} رشته.`;
    } catch (error) {
      cpuThreads.value = saved;
      cpuThreadStatus.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد. دوباره تلاش کنید." : error.message;
    } finally {
      cpuThreads.disabled = false;
    }
  });
}

const goyaPerformance = document.querySelector("#goya-performance");
if (goyaPerformance) {
  const controls = [...goyaPerformance.querySelectorAll("[data-goya-field]")];
  const status = document.querySelector("#goya-status");
  const effective = document.querySelector("#goya-effective");
  const saved = new Map(controls.map((control) => [control, control.value]));

  async function loadProfile(options) {
    const response = await fetch("/api/hardware/goya", options);
    const profile = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(profile.error || "خواندن تنظیم گویا انجام نشد.");
    for (const control of controls) {
      const { choice, limit, auto } = profile[control.dataset.goyaField];
      control.replaceChildren(new Option(`خودکار (${numbers.format(auto)})`, "0"));
      for (let value = 1; value <= limit; value++) control.add(new Option(numbers.format(value), String(value)));
      control.value = String(choice);
      saved.set(control, control.value);
    }
    effective.textContent = `اجرای بعدی با ${numbers.format(profile.threads.effective)} رشته و Beam ${numbers.format(profile.beam.effective)}.`;
    if (profile.threads.choice > profile.threads.effective || profile.beam.choice > profile.beam.effective) {
      effective.textContent += " حافظهٔ آزاد کم است و تنظیم انتخابی موقتاً محدود می‌شود.";
    }
  }

  async function refreshGoyaProfile() {
    if (!goyaPerformance.open || controls.some((control) => control.disabled)) return;
    for (const control of controls) control.disabled = true;
    try {
      await loadProfile();
      status.textContent = "";
    } catch (error) {
      status.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد." : error.message;
    } finally {
      for (const control of controls) control.disabled = false;
    }
  }
  goyaPerformance.addEventListener("toggle", refreshGoyaProfile);
  window.addEventListener("goya-base-changed", refreshGoyaProfile);
  const drawer = goyaPerformance.closest("dialog");
  new MutationObserver(() => {
    if (drawer.open) refreshGoyaProfile();
  }).observe(drawer, { attributes: true, attributeFilter: ["open"] });

  for (const control of controls) {
    control.addEventListener("change", async () => {
      for (const item of controls) item.disabled = true;
      try {
        await loadProfile({
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ [control.dataset.goyaField]: Number(control.value) }),
        });
        status.textContent = "ذخیره شد.";
      } catch (error) {
        control.value = saved.get(control);
        status.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد." : error.message;
      } finally {
        for (const item of controls) item.disabled = false;
      }
    });
  }
}

function setBusy(value) {
  busy = value;
  if (goyaBase) goyaBase.disabled = value;
  for (const group of actions) {
    const backup = group.querySelector("[data-backup]");
    for (const button of group.querySelectorAll("button")) {
      button.disabled = value || group.dataset.ready === "true" || Boolean(backup && button !== backup);
    }
  }
}

function showStatus(text, value, received = 0, total = 0) {
  statusPanel.hidden = false;
  if (message.textContent !== text) message.textContent = text;
  progress.value = value;
  percent.textContent = total ? `${numbers.format(value)}٪` : "";
  const scale = total >= 10 ** 9 ? 10 ** 9 : 10 ** 6;
  const unit = total >= 10 ** 9 ? "گیگابایت" : "مگابایت";
  bytes.textContent = total ? `${numbers.format(received / scale)} از ${numbers.format(total / scale)} ${unit}` : "";
}

async function setupRequest(url, options = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 15000);
  try {
    const response = await fetch(url, { ...options, cache: "no-store", signal: controller.signal });
    const data = await response.json();
    return { ok: response.ok, data };
  } finally { clearTimeout(timer); }
}

function errorKey(state) {
  return JSON.stringify([state.key, state.source, state.message]);
}

let pollFailures = 0;
function offerReport(visible) {
  document.getElementById("setup-recovery").hidden = !visible;
  document.getElementById("setup-report").hidden = !visible;
  alternate.hidden = !(visible && current?.state === "error" && current.source === "github"
    && current.diagnostic_phase === "transfer"
    && actions.some(group => group.dataset.model === current.key && group.hasAttribute("data-online-backup")));
}

function render(state) {
  pollFailures = 0;
  current = state;
  const online = state.source === "online" || state.source === "github";
  const working = state.state === "working";
  const error = state.state === "error";
  const resumable = state.state === "paused" || (error && state.retryable !== false);
  const dismissed = error && dismissedError === errorKey(state);
  const finished = ["idle", "ready"].includes(state.state);
  const focusedTransfer = statusPanel.contains(document.activeElement);
  if (!error) dismissedError = "";
  if (finished || (dismissed && !(online && resumable))) statusPanel.hidden = true;
  else showStatus(dismissed ? "" : state.message, state.progress, state.received, state.total);
  offerReport(error && !dismissed);
  dismiss.hidden = !error || dismissed;
  resume.textContent = error && !state.received ? "تلاش دوباره" : "ادامهٔ دانلود";
  setBusy(working);
  refreshBase();
  pause.hidden = !online || !working || Boolean(state.action);
  resume.hidden = !online || !resumable;
  cancel.hidden = !online || Boolean(state.action) || !(working || resumable || error);
  if (working) pollTimer = setTimeout(poll, 550);
  if (state.state === "ready") {
    const group = document.querySelector(`[data-model="${state.key}"]`);
    if (group && group.dataset.ready !== "true") {
      const focused = group.contains(document.activeElement) || focusedTransfer;
      group.dataset.ready = "true";
      setBusy(false);
      const installed = document.querySelector(`[data-installed="${state.key}"]`);
      if (installed) installed.hidden = false;
      if (state.key === "tinyasr-ar") document.querySelector('[data-installed="tinyasr-en-fa"]').hidden = false;
      if (focused) group.closest("details")?.querySelector("summary")?.focus();
      window.dispatchEvent(new Event("models-changed"));
    }
  }
}

async function poll() {
  const number = requestNumber;
  try {
    const response = await setupRequest("/api/setup");
    if (!response.ok) throw new Error();
    const state = response.data;
    if (submitting || number !== requestNumber) return;
    render(state);
  } catch {
    if (submitting || number !== requestNumber) return;
    if (++pollFailures >= 3 && (busy || current?.state === "working")) {
      message.textContent = "ارتباط با برنامه قطع شد. وضعیت دانلود را دوباره بررسی می‌کنیم.";
      offerReport(true);
    }
    pollTimer = setTimeout(poll, Math.min(10000, 1800 * pollFailures));
  }
}

async function control(action) {
  if (!current?.key || submitting) return;
  clearTimeout(pollTimer);
  requestNumber += 1;
  dismissedError = "";
  submitting = true;
  for (const button of [pause, resume, alternate, cancel]) button.disabled = true;
  feedback.hidden = true;
  try {
    const response = await setupRequest(`/api/setup/control?key=${encodeURIComponent(current.key)}&action=${action}`, { method: "POST" });
    const info = response.data;
    if (!response.ok) {
      feedback.textContent = info.error || "درخواست انجام نشد.";
      feedback.hidden = false;
    }
  } catch {
    feedback.textContent = "ارتباط با برنامه برقرار نشد.";
    feedback.hidden = false;
  } finally {
    submitting = false;
    for (const button of [pause, resume, alternate, cancel]) button.disabled = false;
    poll();
  }
}

function start(key, source, archive) {
  if (busy) return;
  clearTimeout(pollTimer);
  requestNumber += 1;
  dismissedError = "";
  current = null;
  offerReport(false);
  submitting = true;
  setBusy(true);
  feedback.hidden = true;
  dismiss.hidden = true;
  for (const button of [pause, resume, cancel]) button.hidden = true;
  showStatus("در حال آماده‌سازی…", 0);
  statusPanel.scrollIntoView({ block: "nearest" });
  const request = new XMLHttpRequest();
  request.open("POST", `/api/setup?key=${encodeURIComponent(key)}&source=${source}`);
  request.responseType = "json";
  const requestError = (text) => {
    submitting = false;
    setBusy(false);
    showStatus(text, 0);
    offerReport(true);
    dismiss.hidden = false;
  };
  request.onerror = request.ontimeout = () => {
    requestError("ارتباط با برنامه قطع شد. وضعیت دریافت را دوباره بررسی می‌کنیم.");
    pollTimer = setTimeout(poll, 1800);
  };
  if (!archive) request.timeout = 20000;
  request.onload = () => {
    submitting = false;
    if (request.status === 202) {
      poll();
    } else {
      requestError(request.response?.error || "آماده‌سازی شروع نشد. دوباره تلاش کنید.");
    }
  };
  if (archive) {
    const data = new FormData();
    data.append("archive", archive);
    request.upload.onprogress = (event) => {
      if (event.lengthComputable) showStatus("در حال خواندن فایل انتخاب‌شده…", event.loaded * 100 / event.total, event.loaded, event.total);
    };
    request.send(data);
  } else {
    request.send();
  }
}

dismiss.addEventListener("click", () => {
  if (current?.state === "error") {
    dismissedError = errorKey(current);
    render(current);
  } else {
    statusPanel.hidden = true;
  }
  if (!statusPanel.hidden && !resume.hidden) resume.focus();
  else document.querySelector(".sidebar-close").focus();
});
pause.addEventListener("click", () => control("pause"));
resume.addEventListener("click", () => control("resume"));
alternate.addEventListener("click", () => {
  if (!alternate.hidden && !submitting && current?.state === "error") start(current.key, "online");
});
cancel.addEventListener("click", async () => {
  if (await window.confirmAction("دانلود لغو شود و بخش دریافت‌شده پاک شود؟", "لغو دانلود")) control("cancel");
});

async function backupIncomplete(group, button) {
  if (busy || submitting) return;
  const prompt = "پوشهٔ این بسته در مسیر مدل‌ها با یک نام پشتیبان نگه داشته می‌شود. هیچ فایلی حذف نمی‌شود. پس از آن می‌توانید منبع نصب را انتخاب کنید. ادامه می‌دهید؟";
  if (!await window.confirmAction(prompt, "تغییر نام و نگهداری پوشه") || busy || submitting) return;
  const notice = group.querySelector("[data-repair-message]");
  submitting = true;
  setBusy(true);
  try {
    const response = await setupRequest("/api/setup/backup", {
      method: "POST",
      headers: {"Content-Type": "application/json"},
      body: JSON.stringify({key: group.dataset.model, confirmed: true}),
    });
    if (!response.ok) throw new Error(response.data.error || "نسخهٔ پشتیبان ایجاد نشد.");
    notice.textContent = "پوشهٔ قبلی با این نام در مسیر مدل‌ها نگهداری شد. اکنون منبع نصب را انتخاب کنید. ";
    const name = document.createElement("bdi");
    name.dir = "ltr";
    name.textContent = response.data.backup;
    notice.append(name);
    button.remove();
  } catch (error) {
    notice.textContent = error instanceof TypeError || error.name === "AbortError"
      ? "وضعیت پوشه مشخص نیست. ارتباط را بررسی و صفحه را دوباره باز کنید." : error.message;
  } finally {
    submitting = false;
    setBusy(current?.state === "working");
    group.querySelector("button:not(:disabled)")?.focus();
  }
}

for (const group of actions) {
  const file = group.querySelector("input");
  file?.addEventListener("change", () => {
    if (file.files.length) start(group.dataset.model, "upload", file.files[0]);
    file.value = "";
  });
  for (const button of group.querySelectorAll("button")) {
    button.addEventListener("click", () => {
      if (button.hasAttribute("data-backup")) backupIncomplete(group, button);
      else if (button.dataset.source === "upload") file.click();
      else start(group.dataset.model, button.dataset.source);
    });
  }
}
window.addEventListener("goya-language-requested", ({ detail: key }) => {
  const group = actions.find((item) => item.dataset.model === key);
  if (!group || group.dataset.ready === "true") return;
  window.openSettingsSection("models");
  group.closest(".model-option").open = true;
  group.closest("details").open = true;
  if (group.querySelector("[data-backup]")) {
    group.querySelector("[data-backup]").focus();
    return;
  }
  if (!busy && !submitting) start(key, "online");
});
setBusy(false);
poll();
