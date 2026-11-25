const actions = [...document.querySelectorAll(".setup-actions[data-model]")];
const statusPanel = document.querySelector("#setup-status");
const progress = document.querySelector("#setup-progress");
const message = document.querySelector("#setup-message");
const bytes = document.querySelector("#setup-bytes");
const percent = document.querySelector("#setup-percent");
const pause = document.querySelector("#setup-pause");
const resume = document.querySelector("#setup-resume");
const cancel = document.querySelector("#setup-cancel");
const feedback = document.querySelector("#setup-control-feedback");
const githubToken = document.querySelector("#github-token");
const numbers = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 1 });
let busy = false;
let submitting = false;
let current = null;
let pollTimer;

function setBusy(value) {
  busy = value;
  for (const group of actions) {
    for (const button of group.querySelectorAll("button")) button.disabled = value || group.dataset.ready === "true";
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

function render(state) {
  current = state;
  const online = state.source === "online" || state.source === "github";
  const working = state.state === "working";
  const resumable = state.state === "paused" || (state.state === "error" && state.retryable !== false);
  const finished = ["idle", "ready"].includes(state.state);
  const focusedTransfer = statusPanel.contains(document.activeElement);
  if (finished) statusPanel.hidden = true;
  else showStatus(state.message, state.progress, state.received, state.total);
  setBusy(working);
  pause.hidden = !online || !working || Boolean(state.action);
  resume.hidden = !online || !resumable;
  cancel.hidden = !online || Boolean(state.action) || !(working || resumable);
  if (working) pollTimer = setTimeout(poll, 550);
  if (state.state === "ready") {
    const group = document.querySelector(`[data-model="${state.key}"]`);
    if (group && group.dataset.ready !== "true") {
      const focused = group.contains(document.activeElement) || focusedTransfer;
      group.dataset.ready = "true";
      setBusy(false);
      const installed = document.querySelector(`[data-installed="${state.key}"]`);
      if (installed) installed.hidden = false;
      if (focused) group.closest("details")?.querySelector("summary")?.focus();
      window.dispatchEvent(new Event("models-changed"));
    }
  }
}

async function poll() {
  try {
    const response = await fetch("/api/setup");
    if (!response.ok) throw new Error();
    const state = await response.json();
    if (submitting) return;
    render(state);
  } catch {
    if (!submitting) pollTimer = setTimeout(poll, 1800);
  }
}

async function control(action) {
  if (!current?.key || submitting) return;
  clearTimeout(pollTimer);
  submitting = true;
  for (const button of [pause, resume, cancel]) button.disabled = true;
  feedback.hidden = true;
  try {
    const response = await fetch(`/api/setup/control?key=${encodeURIComponent(current.key)}&action=${action}`, { method: "POST" });
    const info = await response.json();
    if (!response.ok) {
      feedback.textContent = info.error || "درخواست انجام نشد.";
      feedback.hidden = false;
    }
  } catch {
    feedback.textContent = "ارتباط با برنامه برقرار نشد.";
    feedback.hidden = false;
  } finally {
    submitting = false;
    for (const button of [pause, resume, cancel]) button.disabled = false;
    poll();
  }
}

function start(key, source, archive) {
  if (busy) return;
  clearTimeout(pollTimer);
  submitting = true;
  setBusy(true);
  feedback.hidden = true;
  for (const button of [pause, resume, cancel]) button.hidden = true;
  showStatus("در حال آماده‌سازی…", 0);
  statusPanel.scrollIntoView({ block: "nearest" });
  const request = new XMLHttpRequest();
  request.open("POST", `/api/setup?key=${encodeURIComponent(key)}&source=${source}`);
  request.responseType = "json";
  const connectionError = () => {
    submitting = false;
    setBusy(false);
    showStatus("ارتباط با برنامه قطع شد. دوباره تلاش کنید.", 0);
  };
  request.onerror = connectionError;
  request.onload = () => {
    submitting = false;
    if (request.status === 202) {
      poll();
    } else {
      setBusy(false);
      showStatus(request.response?.error || "آماده‌سازی شروع نشد. دوباره تلاش کنید.", 0);
    }
  };
  if (archive) {
    const data = new FormData();
    data.append("archive", archive);
    request.upload.onprogress = (event) => {
      if (event.lengthComputable) showStatus("در حال خواندن فایل انتخاب‌شده…", event.loaded * 100 / event.total, event.loaded, event.total);
    };
    request.send(data);
  } else if (source === "github") {
    request.setRequestHeader("Content-Type", "application/json");
    request.send(JSON.stringify({ token: githubToken.value.trim() }));
    githubToken.value = "";
  } else {
    request.send();
  }
}

pause.addEventListener("click", () => control("pause"));
resume.addEventListener("click", () => control("resume"));
cancel.addEventListener("click", async () => {
  if (await window.confirmAction("دانلود لغو شود و بخش دریافت‌شده پاک شود؟", "لغو دانلود")) control("cancel");
});

for (const group of actions) {
  const file = group.querySelector("input");
  file?.addEventListener("change", () => {
    if (file.files.length) start(group.dataset.model, "upload", file.files[0]);
    file.value = "";
  });
  for (const button of group.querySelectorAll("button")) {
    button.addEventListener("click", () => {
      if (button.dataset.source === "upload") file.click();
      else start(group.dataset.model, button.dataset.source);
    });
  }
}
poll();
