const $ = (selector) => document.querySelector(selector);

const elements = {
  workspace: $("#workspace"),
  lastBatch: $("#last-batch"),
  form: $("#upload-form"),
  file: $("#file-input"),
  drop: $("#drop-zone"),
  selection: $("#selection"),
  selectionCount: $("#selection-count"),
  selectedFiles: $("#selected-files"),
  clearSelection: $("#clear-selection"),
  submit: $("#submit-button"),
  submitLabel: $("#submit-label"),
  model: $("#model"),
  modelDescription: $("#model-description"),
  language: $("#language"),
  languageHint: $("#language-hint"),
  goyaLanguageDownload: $("#goya-language-download"),
  batchCard: $("#batch-card"),
  batchSummary: $("#batch-summary"),
  batchFiles: $("#batch-files"),
  batchFeedback: $("#batch-feedback"),
  newJob: $("#new-job"),
  deleteBatch: $("#delete-batch"),
  progressCard: $("#progress-card"),
  activeFile: $("#active-file"),
  progressFill: $("#progress-fill"),
  progressNumber: $("#progress-number"),
  stage: $("#stage-text"),
  timePosition: $("#time-position"),
  eta: $("#eta-text"),
  preview: $("#live-preview"),
  cancel: $("#cancel-button"),
  resultCard: $("#result-card"),
  resultTitle: $("#result-title"),
  resultStatus: $("#result-status"),
  resultMeta: $("#result-meta"),
  transcript: $("#transcript"),
  media: $("#result-media"),
  audio: $("#result-audio"),
  video: $("#result-video"),
  mediaDownload: $("#media-download"),
  copy: $("#copy-button"),
  copyFallback: $("#copy-fallback"),
  saveText: $("#save-text"),
  copyFeedback: $("#copy-feedback"),
  errorCard: $("#error-card"),
  errorTitle: $("#error-title"),
  errorMessage: $("#error-message"),
};

const downloads = document.querySelectorAll("[data-download-format]");
const transcriptEdits = new Map();
const selectedFiles = [];
const queueRows = new Map();
const persianDigits = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 0 });
const languageNames = { fa: "فارسی", en: "انگلیسی", ar: "عربی" };
const terminalStatuses = new Set(["completed", "failed", "cancelled", "interrupted"]);
const statusLabels = {
  queued: "در صف",
  loading_model: "بارگذاری مدل",
  transcribing: "در حال تبدیل",
  completed: "مشاهدهٔ متن",
  failed: "مشاهدهٔ خطا",
  cancelled: "لغو شد",
  interrupted: "مشاهدهٔ توقف",
};

let uploading = false;
let batchId = null;
let activeJobId = null;
let cancellingJobId = null;
let selectedResultId = null;
let displayedResult = null;
let preferredResultId = null;
let pollTimer = null;
let systemTimer = null;
let systemRequest;
const resultNameDialog = $("#result-name-dialog");
const namedResults = new Set();
let pendingTitle;
const speakerReview = typeof createSpeakerReview === "function" ? createSpeakerReview() : null;

function formatBytes(bytes) {
  if (!bytes) return "۰ بایت";
  const units = ["بایت", "کیلوبایت", "مگابایت", "گیگابایت"];
  const index = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
  return `${new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 1 }).format(bytes / 1024 ** index)} ${units[index]}`;
}

function formatDuration(seconds) {
  if (seconds == null || !Number.isFinite(Number(seconds))) return "--:--";
  const value = Math.max(0, Math.round(Number(seconds)));
  const h = Math.floor(value / 3600);
  const m = Math.floor((value % 3600) / 60);
  const s = value % 60;
  const raw = h ? `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}` : `${m}:${String(s).padStart(2, "0")}`;
  return raw.replace(/\d/g, (digit) => "۰۱۲۳۴۵۶۷۸۹"[Number(digit)]);
}

function conversionMetadata(result) {
  const seconds = result.transcription_seconds;
  const time = typeof seconds === "number" && Number.isFinite(seconds)
    ? (seconds < 60 ? `${new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 2 }).format(seconds)} ثانیه`
      : formatDuration(seconds))
    : null;
  return [result.model_label, time && `زمان تبدیل ${time}`].filter(Boolean).join(" · ");
}

async function saveTranscript(id) {
  const edit = transcriptEdits.get(id);
  if (!edit) return;
  clearTimeout(edit.timer);
  while (edit.request || edit.saved !== edit.value) {
    if (!edit.request) {
      const text = edit.value;
      edit.request = (async () => {
        const response = await fetch(`/api/jobs/${id}/transcript`, {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ text, revision: edit.revision }),
        });
        const data = await response.json().catch(() => ({}));
        if (!response.ok) throw new Error(data.error || "ویرایش متن ذخیره نشد. دوباره تلاش کنید.");
        edit.saved = text;
        edit.revision = data.revision;
        if (displayedResult?.id === id) {
          displayedResult.transcript = text;
          displayedResult.edit_revision = data.revision;
          if (elements.saveText && !displayedResult.history_saved_at && data.history_saved_at) {
            displayedResult.history_saved_at = data.history_saved_at;
            elements.saveText.disabled = true;
            elements.saveText.textContent = "در تاریخچه ذخیره شد";
            window.dispatchEvent(new Event("history-changed"));
          }
        }
      })().finally(() => { edit.request = null; });
    }
    await edit.request;
  }
}

elements.transcript.addEventListener("input", () => {
  const result = displayedResult;
  if (!result) return;
  const edit = transcriptEdits.get(result.id) || {
    saved: result.transcript || "", revision: result.edit_revision || 0,
  };
  edit.value = elements.transcript.value;
  transcriptEdits.set(result.id, edit);
  elements.copy.disabled = edit.value === "";
  if (elements.saveText) elements.saveText.disabled = !edit.value.trim() || Boolean(result.history_saved_at);
  setMessage(elements.copyFeedback, "");
  clearTimeout(edit.timer);
  edit.timer = setTimeout(() => {
    saveTranscript(result.id).catch(error => {
      if (displayedResult?.id === result.id) setMessage(elements.copyFeedback, error.message);
    });
  }, 400);
});

for (const link of downloads) {
  link.addEventListener("click", async event => {
    const result = displayedResult;
    const edit = transcriptEdits.get(result?.id);
    const speakerEdits = result && speakerReview?.hasPendingEdits(result.id);
    if (!result || (!speakerEdits && (!edit || (edit.saved === edit.value && !edit.request)))) return;
    event.preventDefault();
    const url = link.href;
    try {
      if (speakerEdits) await speakerReview.save(result.id);
      await saveTranscript(result.id);
      if (displayedResult?.id !== result.id) return;
      window.location.assign(url);
      setMessage(elements.copyFeedback, "");
    } catch (error) {
      if (displayedResult?.id === result.id) setMessage(elements.copyFeedback, error.message);
    }
  });
}

function showResultName() {
  if (!resultNameDialog || !pendingTitle || document.hidden || $("dialog[open]")) return;
  const job = pendingTitle;
  pendingTitle = null;
  resultNameDialog.dataset.jobId = job.id;
  $("#result-name-details").textContent = [job.original_name, conversionMetadata(job)].filter(Boolean).join(" · ");
  const input = $("#result-name-input");
  input.value = "";
  input.placeholder = job.original_name;
  setMessage($("#result-name-error"), "");
  resultNameDialog.showModal();
}

function offerResultName(job) {
  if (!resultNameDialog || !job || namedResults.has(job.id) || resultNameDialog.dataset.jobId === job.id) return;
  pendingTitle = job;
  showResultName();
}

if (resultNameDialog) {
  const form = $("#result-name-form");
  const input = $("#result-name-input");
  const error = $("#result-name-error");
  let saving = false;

  async function saveName(title) {
    if (saving || !resultNameDialog.open) return;
    saving = true;
    const jobId = resultNameDialog.dataset.jobId;
    const controls = [...form.elements];
    controls.forEach(control => { control.disabled = true; });
    try {
      const response = await fetch(`/api/history/${jobId}/title`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ title }),
      });
      const result = await response.json().catch(() => ({}));
      if (!response.ok && response.status !== 404) throw new Error(result.error || "نام متن ذخیره نشد. دوباره تلاش کنید.");
      namedResults.add(jobId);
      if (displayedResult?.id === jobId && result.title) {
        elements.resultTitle.textContent = result.title;
      }
      delete resultNameDialog.dataset.jobId;
      resultNameDialog.close();
      offerResultName(result.pending_title);
      window.dispatchEvent(new Event("history-changed"));
    } catch (failure) {
      setMessage(error, failure.message);
    } finally {
      controls.forEach(control => { control.disabled = false; });
      saving = false;
    }
  }

  form.addEventListener("submit", event => {
    event.preventDefault();
    saveName(input.value);
  });
  $("#result-name-default").addEventListener("click", () => saveName(""));
  resultNameDialog.addEventListener("cancel", event => {
    event.preventDefault();
    saveName("");
  });
  document.addEventListener("close", showResultName, true);
  document.addEventListener("visibilitychange", showResultName);
}

function formatEta(seconds) {
  if (seconds == null) return "زمان باقی‌مانده در حال محاسبه است";
  if (seconds <= 1) return "کمتر از یک ثانیه باقی مانده";
  if (seconds < 60) return `حدود ${persianDigits.format(seconds)} ثانیه باقی مانده`;
  const minutes = Math.ceil(seconds / 60);
  if (minutes < 60) return `حدود ${persianDigits.format(minutes)} دقیقه باقی مانده`;
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  return `حدود ${persianDigits.format(hours)} ساعت و ${persianDigits.format(rest)} دقیقه باقی مانده`;
}

function setMessage(element, message) {
  if (element.textContent !== message) element.textContent = message;
  element.hidden = !message;
}

function showError(title, message) {
  elements.errorTitle.textContent = title;
  elements.errorMessage.textContent = message;
  elements.errorCard.hidden = false;
}

function syncModelSettings() {
  const option = elements.model.selectedOptions[0];
  const forcedLanguage = option?.dataset.forcedLanguage;
  const goya = option?.dataset.goyaLanguages ? JSON.parse(option.dataset.goyaLanguages) : null;
  elements.modelDescription.textContent = option?.dataset.description || "";
  for (const language of elements.language.options) {
    language.disabled = (language.value === "auto" && Boolean(goya)) || (language.value === "ar" && !goya);
  }
  if (forcedLanguage) elements.language.value = forcedLanguage;
  if (goya && elements.language.value === "auto") elements.language.value = "fa";
  const language = elements.language.value;
  const needsDownload = Boolean(goya && !goya[language]);
  elements.language.disabled = Boolean(uploading || forcedLanguage);
  elements.submit.disabled = uploading || selectedFiles.length === 0 || !option || option.disabled || needsDownload;
  elements.languageHint.textContent = forcedLanguage
    ? "زبان این مدل فارسی است."
    : needsDownload ? `برای تبدیل به ${languageNames[language]} بستهٔ زبان را دریافت کنید.` : "زبان را می‌توانید دستی مشخص کنید.";
  if (elements.goyaLanguageDownload) {
    elements.goyaLanguageDownload.hidden = !needsDownload;
    elements.goyaLanguageDownload.disabled = uploading;
  }
  speakerReview?.syncForm();
}

function queueRow(name, index) {
  const row = document.createElement("li");
  row.className = "queue-row";
  const position = document.createElement("span");
  position.className = "queue-number";
  position.setAttribute("aria-hidden", "true");
  position.textContent = persianDigits.format(index + 1);
  const details = document.createElement("div");
  details.className = "queue-name";
  const title = document.createElement("strong");
  title.dir = "auto";
  title.textContent = name;
  details.append(title);
  row.append(position, details);
  return { row, details };
}

function selectionButton(icon, action, file, disabled, onClick) {
  const button = document.createElement("button");
  button.type = "button";
  button.className = "queue-control";
  button.textContent = icon;
  button.title = action;
  button.setAttribute("aria-label", `${action} ${file.name}`);
  button.disabled = uploading || disabled;
  button.addEventListener("click", onClick);
  return button;
}

function moveFile(index, direction) {
  const destination = index + direction;
  const [file] = selectedFiles.splice(index, 1);
  selectedFiles.splice(destination, 0, file);
  renderSelection();
  const buttons = [...elements.selectedFiles.children[destination].querySelectorAll("button:not(:disabled)")];
  buttons[0]?.focus();
}

function renderSelection() {
  const count = selectedFiles.length;
  elements.selection.hidden = count === 0;
  const size = selectedFiles.reduce((total, file) => total + file.size, 0);
  elements.selectionCount.textContent = `${persianDigits.format(count)} فایل · ${formatBytes(size)}`;
  elements.file.disabled = uploading;
  elements.model.disabled = uploading;
  elements.clearSelection.disabled = uploading;
  elements.drop.disabled = uploading;
  elements.submitLabel.textContent = count > 1 ? `شروع تبدیل ${persianDigits.format(count)} فایل` : "شروع تبدیل به متن";
  syncModelSettings();

  elements.selectedFiles.replaceChildren(...selectedFiles.map((file, index) => {
    const { row, details } = queueRow(file.name, index);
    const sizeLabel = document.createElement("small");
    sizeLabel.textContent = formatBytes(file.size);
    details.append(sizeLabel);
    const actions = document.createElement("div");
    actions.className = "queue-actions";
    actions.append(
      selectionButton("↑", "بالا بردن", file, index === 0, () => moveFile(index, -1)),
      selectionButton("↓", "پایین بردن", file, index === count - 1, () => moveFile(index, 1)),
      selectionButton("×", "حذف", file, false, () => {
        selectedFiles.splice(index, 1);
        renderSelection();
        const next = elements.selectedFiles.children[Math.min(index, selectedFiles.length - 1)];
        (next?.querySelector("button:last-child") || elements.drop).focus();
      }),
    );
    row.append(actions);
    return row;
  }));
}

function addFiles(files) {
  if (uploading || batchId || !files.length) return;
  selectedFiles.push(...files);
  elements.errorCard.hidden = true;
  renderSelection();
}

let modelWasSelected = false;
elements.model.addEventListener("change", () => {
  modelWasSelected = true;
  syncModelSettings();
});
function prepareGoyaLanguage() {
  syncModelSettings();
  if (elements.goyaLanguageDownload?.hidden === false && !uploading) {
    const key = elements.language.value === "ar" ? "tinyasr-ar" : "tinyasr-en-fa";
    window.dispatchEvent(new CustomEvent("goya-language-requested", { detail: key }));
  }
}
elements.language.addEventListener("change", prepareGoyaLanguage);
elements.goyaLanguageDownload?.addEventListener("click", prepareGoyaLanguage);
elements.file.addEventListener("change", () => {
  addFiles([...elements.file.files]);
  elements.file.value = "";
});
elements.clearSelection.addEventListener("click", () => {
  selectedFiles.length = 0;
  renderSelection();
  elements.drop.focus();
});
elements.drop.addEventListener("click", () => elements.file.click());
["dragenter", "dragover"].forEach((name) => {
  elements.drop.addEventListener(name, (event) => {
    event.preventDefault();
    if (!uploading) elements.drop.classList.add("dragging");
  });
});
["dragleave", "drop"].forEach((name) => {
  elements.drop.addEventListener(name, (event) => {
    event.preventDefault();
    elements.drop.classList.remove("dragging");
  });
});
elements.drop.addEventListener("drop", (event) => addFiles([...event.dataTransfer.files]));

function setProgress(value) {
  elements.progressFill.style.width = `${value}%`;
  elements.progressNumber.textContent = `${persianDigits.format(Math.round(value))}٪`;
}

function updateProgress(job) {
  activeJobId = job?.id || null;
  if (batchId) document.body.classList.toggle("is-transcribing", Boolean(job));
  if (batchId) document.body.classList.toggle("is-shenava-transcribing", job?.requested_model === "shenava-koochik");
  elements.progressCard.hidden = !job;
  if (!job) return;
  const speaker = speakerReview?.isActive(job) ? job.diarization : null;
  setProgress(Math.min(100, Math.max(0, Number((speaker || job).progress || 0))));
  elements.activeFile.textContent = job.original_name;
  elements.stage.textContent = (speaker || job).stage || statusLabels[job.status];
  elements.eta.textContent = speaker || job.status === "queued" ? "" : formatEta(job.eta_seconds);
  elements.timePosition.textContent = !speaker && job.duration_seconds
    ? `${formatDuration(job.processed_seconds)} از ${formatDuration(job.duration_seconds)}`
    : "";
  elements.preview.textContent = job.preview || "";
  elements.preview.hidden = Boolean(speaker) || !job.preview;
  elements.cancel.hidden = false;
  elements.cancel.textContent = speaker ? "لغو تفکیک گویندگان" : "لغو این فایل";
  elements.cancel.disabled = cancellingJobId === job.id || (speaker || job).stage?.startsWith("در حال لغو");
}

function unloadMedia() {
  if (!elements.media) return;
  elements.media.hidden = true;
  for (const player of [elements.audio, elements.video]) {
    if (player.hasAttribute("src")) {
      player.pause();
      player.removeAttribute("src");
      player.load();
    }
    player.hidden = true;
  }
}

function showMedia(result) {
  if (!elements.media || !result.media_available) return;
  const address = `/api/jobs/${result.id}/media`;
  const video = /\.(avi|mkv|mov|mp4|mpeg|mpg|webm)$/i.test(result.original_name);
  const player = video ? elements.video : elements.audio;
  player.src = address;
  player.hidden = false;
  elements.mediaDownload.href = address + "?download=1";
  elements.media.hidden = false;
}

async function showResult(job, navigate = false) {
  const currentBatch = batchId;
  selectedResultId = job.id;
  displayedResult = null;
  speakerReview?.reset();
  unloadMedia();
  if (navigate && elements.media) {
    const url = new URL(location.href);
    url.searchParams.set("job", job.id);
    history.replaceState(null, "", url);
    fetch("/api/workspace", {
      method: "PUT", headers: { "Content-Type": "application/json" }, keepalive: true,
      body: JSON.stringify({ job: job.id, batch: currentBatch }),
    }).catch(() => {});
  }
  elements.resultCard.hidden = true;
  elements.errorCard.hidden = true;
  elements.copyFallback.hidden = true;
  elements.copyFallback.value = "";
  setMessage(elements.copyFeedback, "");
  const retryError = $("#retry-error");
  const retryResult = $("#retry-result");
  for (const button of [retryError, retryResult]) {
    if (button) {
      button.hidden = !job.can_retry;
      button.onclick = () => retryResultFile(job.id, button);
    }
  }
  for (const [id, button] of queueRows) button.setAttribute("aria-pressed", String(id === job.id));

  if (job.status !== "completed" && !job.has_partial_text) {
    const message = job.error || (job.status === "cancelled" ? "پردازش این فایل لغو شد." : "پردازش این فایل کامل نشد.");
    showError(job.original_name, message);
    if (navigate) elements.errorCard.scrollIntoView({ block: "nearest" });
    return;
  }

  try {
    const response = await fetch(`/api/jobs/${job.id}`, { cache: "no-store" });
    if (!response.ok) throw new Error();
    const result = await response.json();
    if (batchId !== currentBatch || selectedResultId !== job.id) return;
    displayedResult = result;
    elements.resultStatus.textContent = result.status === "completed" ? "تکمیل شد" : "متن ناتمام";
    if (retryResult) retryResult.hidden = !result.can_retry;
    elements.resultTitle.textContent = result.history_title || result.original_name;
    const edit = transcriptEdits.get(result.id);
    if (edit && (edit.saved !== edit.value || edit.revision >= (result.edit_revision || 0))) {
      elements.transcript.value = edit.value;
    } else {
      transcriptEdits.delete(result.id);
      elements.transcript.value = result.transcript || "";
    }
    const probability = result.language_probability
      ? ` · اطمینان زبان ${persianDigits.format(Math.round(result.language_probability * 100))}٪`
      : "";
    const language = languageNames[result.detected_language] || result.detected_language || "نامشخص";
    const devices = {
      cuda: "گرافیک + پردازنده (CUDA)",
      direct3d: "گرافیک + پردازنده (Direct3D)",
      cpu: "پردازنده",
      cpu_fallback: "پردازنده (ادامهٔ خودکار)",
    };
    const device = Object.hasOwn(devices, result.inference_device) ? ` · ${devices[result.inference_device]}` : "";
    elements.resultMeta.textContent = `مدل: ${result.model_label} · زبان: ${language} · مدت فایل ${formatDuration(result.duration_seconds)} · زمان پردازش ${formatDuration(result.transcription_seconds)}${probability}${device}`;
    elements.copy.disabled = !elements.transcript.value;
    if (elements.saveText) {
      elements.saveText.disabled = !elements.transcript.value.trim() || Boolean(result.history_saved_at);
      elements.saveText.textContent = result.history_saved_at ? "در تاریخچه ذخیره شد" : "ذخیرهٔ متن";
    }
    for (const link of downloads) {
      const { downloadFormat, downloadView } = link.dataset;
      link.href = `/api/jobs/${result.id}/download/${downloadFormat}`
        + (downloadView === "conversation" ? "?view=conversation" : "");
    }
    showMedia(result);
    speakerReview?.show(result);
    elements.resultCard.hidden = false;
    if (navigate) elements.resultCard.scrollIntoView({ block: "nearest" });
  } catch {
    if (batchId === currentBatch && selectedResultId === job.id) {
      showError(job.original_name, "نتیجه دریافت نشد. دوباره همین فایل را در صف انتخاب کنید.");
    }
  }
}

async function retryResultFile(id, button) {
  button.disabled = true;
  try {
    await saveTranscript(id);
    const response = await fetch(`/api/jobs/${id}/retry`, { method: "POST" });
    if (!response.ok) {
      const data = await response.json().catch(() => ({}));
      throw new Error(data.error || "شروع دوباره انجام نشد.");
    }
    transcriptEdits.delete(id);
    const job = await response.json();
    if (job.batch_id && job.batch_id !== batchId) {
      navigateToBatch(job.batch_id);
      return;
    }
    selectedResultId = null;
    elements.resultCard.hidden = elements.errorCard.hidden = true;
    clearTimeout(pollTimer);
    pollBatch();
    window.dispatchEvent(new Event("history-changed"));
  } catch (error) {
    showError(displayedResult?.original_name || "تلاش دوباره", error.message);
  } finally {
    button.disabled = false;
  }
}

function renderBatch(batch) {
  offerResultName(batch.pending_title);
  const { jobs } = batch;
  const present = new Set(jobs.map((job) => job.id));
  for (const [id, button] of queueRows) {
    if (!present.has(id)) {
      button.closest("li").remove();
      queueRows.delete(id);
    }
  }
  const finished = jobs.filter((job) => terminalStatuses.has(job.status));
  const completed = finished.filter((job) => job.status === "completed");
  const active = jobs.find((job) => !terminalStatuses.has(job.status) || speakerReview?.isActive(job));
  const summary = `${persianDigits.format(completed.length)} از ${persianDigits.format(jobs.length)} فایل تبدیل شد`;
  const unsuccessful = finished.length - completed.length;
  const detail = unsuccessful ? ` · ${persianDigits.format(unsuccessful)} فایل ناموفق یا لغوشده` : "";
  if (elements.batchSummary.textContent !== summary + detail) elements.batchSummary.textContent = summary + detail;
  elements.newJob.hidden = Boolean(active);
  if (elements.deleteBatch) elements.deleteBatch.hidden = Boolean(active);

  let historyChanged = false;
  for (const [index, job] of jobs.entries()) {
    let button = queueRows.get(job.id);
    if (!button) {
      const { row } = queueRow(job.original_name, index);
      button = document.createElement("button");
      button.type = "button";
      button.className = "queue-control queue-status";
      row.append(button);
      elements.batchFiles.append(row);
      queueRows.set(job.id, button);
    }
    const status = speakerReview?.isActive(job) ? "diarizing" : job.status;
    if (button.dataset.status !== status) {
      const label = status === "diarizing" ? "مشاهدهٔ متن · تفکیک در جریان"
        : job.has_partial_text ? "مشاهدهٔ متن ناتمام" : statusLabels[job.status];
      button.textContent = label;
      button.setAttribute("aria-label", `${label} ${job.original_name}`);
      button.dataset.status = status;
      button.dataset.partial = String(job.has_partial_text);
      if (job.history_saved_at) historyChanged = true;
      button.disabled = !terminalStatuses.has(job.status);
      button.onclick = button.disabled ? null : () => showResult(job, true);
      button.setAttribute("aria-pressed", String(job.id === selectedResultId));
    }
    if (displayedResult?.id === job.id && displayedResult.batch_id === batchId) speakerReview?.update(job);
  }
  if (historyChanged) window.dispatchEvent(new Event("history-changed"));

  updateProgress(active);
  const initialResult = finished.find((job) => job.id === preferredResultId)
    || (!preferredResultId || !active ? completed[0] || (!active && finished[0]) : null);
  if (!selectedResultId && initialResult) showResult(initialResult);
  return Boolean(active);
}

async function pollBatch() {
  const currentBatch = batchId;
  if (!currentBatch) return;
  try {
    const response = await fetch(`/api/batches/${currentBatch}`, { cache: "no-store" });
    if (currentBatch !== batchId) return;
    if (response.status === 404) {
      setMessage(elements.batchFeedback, "این صف پیدا نشد.");
      elements.newJob.hidden = false;
      updateProgress(null);
      return;
    }
    if (!response.ok) throw new Error();
    const batch = await response.json();
    if (currentBatch !== batchId) return;
    setMessage(elements.batchFeedback, "");
    if (renderBatch(batch)) pollTimer = setTimeout(pollBatch, 900);
  } catch {
    if (currentBatch !== batchId) return;
    setMessage(elements.batchFeedback, "ارتباط قطع شد؛ وضعیت صف دوباره بررسی می‌شود.");
    pollTimer = setTimeout(pollBatch, 1800);
  }
}

function openBatch(id, initialBatch = null, resultId = null) {
  clearTimeout(pollTimer);
  batchId = id;
  activeJobId = null;
  cancellingJobId = null;
  selectedResultId = null;
  preferredResultId = resultId;
  displayedResult = null;
  speakerReview?.reset();
  unloadMedia();
  document.body.classList.toggle("resumed-view", Boolean(id || resultId));
  queueRows.clear();
  elements.batchFiles.replaceChildren();
  elements.batchSummary.textContent = id ? "در حال دریافت وضعیت صف…" : "";
  setMessage(elements.batchFeedback, "");
  elements.workspace.hidden = Boolean(id);
  elements.batchCard.hidden = !id;
  elements.newJob.hidden = true;
  if (elements.deleteBatch) elements.deleteBatch.hidden = true;
  elements.resultCard.hidden = true;
  elements.errorCard.hidden = true;
  updateProgress(null);
  renderSelection();
  if (!id) {
    let lastId;
    try { lastId = localStorage.getItem("whisper-last-batch"); } catch { /* storage is optional */ }
    elements.lastBatch.hidden = !/^[a-f0-9]{32}$/.test(lastId || "");
    if (!elements.lastBatch.hidden) elements.lastBatch.href = `?batch=${lastId}`;
    refreshSystem();
  }
  if (initialBatch) renderBatch(initialBatch);
  if (id) pollBatch();
  else if (resultId) showResult({ id: resultId, status: "completed" });
}

function navigateToBatch(id, batch = null) {
  const url = new URL(location.href);
  if (id) url.searchParams.set("batch", id);
  else url.searchParams.delete("batch");
  url.searchParams.delete("job");
  url.hash = "";
  history.pushState(null, "", url);
  openBatch(id, batch);
}

function readBatchFromAddress() {
  const params = new URLSearchParams(location.search);
  const batch = params.get("batch");
  const job = params.get("job");
  const validId = /^[a-f0-9]{32}$/;
  openBatch(validId.test(batch) ? batch : null, null, validId.test(job) ? job : null);
}

elements.form.addEventListener("submit", (event) => {
  event.preventDefault();
  if (!selectedFiles.length || uploading || batchId || elements.submit.disabled) return;
  const form = new FormData();
  for (const file of selectedFiles) form.append("files", file);
  form.append("model", elements.model.value);
  form.append("language", elements.language.value);
  if (speakerReview?.enabled()) form.append("diarization", "1");

  uploading = true;
  document.body.classList.add("is-transcribing");
  renderSelection();
  elements.errorCard.hidden = true;
  elements.progressCard.hidden = false;
  elements.activeFile.textContent = `${persianDigits.format(selectedFiles.length)} فایل`;
  elements.stage.textContent = "در حال بارگذاری در پردازشگر محلی";
  elements.timePosition.textContent = "";
  elements.eta.textContent = "";
  elements.cancel.hidden = true;
  elements.preview.hidden = true;
  setProgress(0);

  const xhr = new XMLHttpRequest();
  xhr.open("POST", "/api/batches");
  xhr.responseType = "json";
  xhr.upload.onprogress = (upload) => {
    if (upload.lengthComputable) setProgress(100 * upload.loaded / upload.total);
  };
  const failUpload = (message) => {
    uploading = false;
    document.body.classList.remove("is-transcribing");
    renderSelection();
    updateProgress(null);
    showError("بارگذاری فایل‌ها انجام نشد", message);
    elements.errorCard.scrollIntoView({ block: "nearest" });
  };
  xhr.onload = () => {
    const batch = xhr.response;
    if (xhr.status !== 202 || !batch?.id) {
      const message = xhr.status === 413
        ? "حجم کل بارگذاری از سقف ۱۰ گیگابایت بیشتر است. فایل‌ها را در چند صف ارسال کنید."
        : batch?.error || "دوباره تلاش کنید.";
      failUpload(message);
      return;
    }
    uploading = false;
    selectedFiles.length = 0;
    try { localStorage.setItem("whisper-last-batch", batch.id); } catch { /* the batch URL still works */ }
    navigateToBatch(batch.id, batch);
    elements.batchCard.scrollIntoView({ block: "start" });
  };
  xhr.onerror = () => failUpload("ارتباط با پردازشگر محلی برقرار نشد.");
  xhr.send(form);
});

elements.cancel.addEventListener("click", async () => {
  const jobId = activeJobId;
  if (!jobId) return;
  cancellingJobId = jobId;
  elements.cancel.disabled = true;
  try {
    const response = await fetch(`/api/jobs/${jobId}/cancel`, { method: "POST" });
    if (!response.ok) throw new Error();
    if (activeJobId === jobId) elements.stage.textContent = "در حال لغو...";
  } catch {
    if (activeJobId === jobId) {
      cancellingJobId = null;
      elements.cancel.disabled = false;
      elements.eta.textContent = "لغو انجام نشد؛ دوباره تلاش کنید.";
    }
  }
});

async function writeTranscriptClipboard(transcript) {
  const webview = window.chrome?.webview;
  if (!webview?.addEventListener) {
    if (window.ClipboardItem && navigator.clipboard?.write) {
      // Start the write within the click gesture even if pending edits take time to save.
      const body = transcript.then(text => {
        if (!text) throw new Error("Transcript unavailable");
        return new Blob([text], { type: "text/plain" });
      });
      body.catch(() => {});
      return navigator.clipboard.write([new ClipboardItem({ "text/plain": body })]);
    }
    const text = await transcript;
    if (text) await navigator.clipboard.writeText(text);
    return;
  }
  const text = await transcript;
  if (!text) return;
  return new Promise((resolve, reject) => {
    const id = crypto.randomUUID();
    function finish(success) {
      clearTimeout(timer);
      webview.removeEventListener("message", receive);
      if (success) resolve();
      else reject(new Error("Clipboard unavailable"));
    }
    function receive(event) {
      if (event.data?.action === "transcript-copied" && event.data.id === id) finish(event.data.ok);
    }
    const timer = setTimeout(() => finish(false), 4000);
    webview.addEventListener("message", receive);
    try {
      webview.postMessage(`copy-transcript:${id}:${text}`);
    } catch {
      finish(false);
    }
  });
}

elements.copy.addEventListener("click", async () => {
  const result = displayedResult;
  if (!result) return;
  const conversation = speakerReview?.inConversation();
  elements.copyFallback.hidden = true;
  setMessage(elements.copyFeedback, "");
  const transcript = (async () => {
    if (conversation) await speakerReview.save(result.id);
    else await saveTranscript(result.id);
    if (displayedResult !== result) return "";
    return conversation ? speakerReview.text(result.id) : elements.transcript.value;
  })();
  const copied = writeTranscriptClipboard(transcript).then(() => true, () => false);
  let text;
  try {
    text = await transcript;
  } catch (error) {
    if (displayedResult === result) setMessage(elements.copyFeedback, error.message);
    return;
  }
  if (displayedResult !== result || !text) return;
  let message = "متن کپی شد.";
  if (!await copied) {
    if (displayedResult !== result) return;
    elements.copyFallback.value = text;
    elements.copyFallback.hidden = false;
    elements.copyFallback.focus();
    elements.copyFallback.select();
    const shortcut = navigator.platform.startsWith("Mac") ? "⌘+C" : "Ctrl+C";
    message = `متن انتخاب شد. برای کپی ${shortcut} بزنید.`;
  }
  if (displayedResult === result) setMessage(elements.copyFeedback, message);
});

elements.newJob.addEventListener("click", () => {
  navigateToBatch(null);
  elements.workspace.scrollIntoView({ block: "start" });
  elements.drop.focus({ preventScroll: true });
});
window.addEventListener("popstate", readBatchFromAddress);
readBatchFromAddress();

async function refreshSystem() {
  clearTimeout(systemTimer);
  systemRequest?.abort();
  const request = new AbortController();
  systemRequest = request;
  try {
    const response = await fetch("/api/system", { signal: request.signal });
    if (!response.ok) throw new Error();
    const data = await response.json();
    if (request.signal.aborted) return;
    offerResultName(data.pending_title);
    if ($("#history-card") && !batchId && elements.lastBatch.hidden && data.last_batch) {
      elements.lastBatch.href = `?batch=${data.last_batch}`;
      elements.lastBatch.hidden = false;
    }
    const state = data.model_state.state;
    const availableCount = data.models.filter((model) => model.available).length;
    const currentModel = elements.model.value;
    for (const model of data.models) {
      const option = [...elements.model.options].find((item) => item.value === model.key);
      if (!option) continue;
      option.disabled = !model.available && !model.recommended;
      if (model.languages) option.dataset.goyaLanguages = JSON.stringify(model.languages);
      option.textContent = model.label + (model.recommended ? " (پیشنهادی)" : "") + (model.available ? "" : " — نصب نشده");
    }
    const isCurrentAvailable = data.models.some((model) => model.key === currentModel && (model.available || model.recommended));
    if ((!modelWasSelected || !isCurrentAvailable) && availableCount) elements.model.value = data.default_model;
    const installPrompt = $("#install-model-prompt");
    if (installPrompt) installPrompt.hidden = availableCount > 0;
    speakerReview?.setReady(data.diarization_ready === true);
    syncModelSettings();
    if (!batchId) {
      document.body.classList.toggle("is-transcribing", uploading || Boolean(data.transcription_active));
      document.body.classList.toggle("is-shenava-transcribing", data.active_model === "shenava-koochik");
    }
    if (!batchId || state === "loading") systemTimer = setTimeout(refreshSystem, 2200);
  } catch {
    if (!request.signal.aborted && !batchId) systemTimer = setTimeout(refreshSystem, 3500);
  }
}
window.addEventListener("models-changed", refreshSystem);
refreshSystem();

const historyCard = $("#history-card");
const typingHistory = $("#direct-history-card");
if (typingHistory) {
  const list = $("#direct-history-list");
  const status = $("#direct-history-status");
  const dates = new Intl.DateTimeFormat("fa-IR", { dateStyle: "medium", timeStyle: "short" });
  let reading;
  async function loadTypingHistory() {
    reading?.abort();
    const request = new AbortController();
    reading = request;
    status.textContent = "در حال دریافت تاریخچه…";
    try {
      const response = await fetch("/api/history?mode=direct", { signal: request.signal });
      if (!response.ok) throw new Error();
      const results = await response.json();
      if (request.signal.aborted) return;
      const entries = results.map(result => {
        const row = document.createElement("li");
        const item = document.createElement("details");
        item.className = "direct-history-output";
        const title = document.createElement("summary");
        title.textContent = [result.direct_application, result.model_label,
          dates.format(new Date(result.history_saved_at)), formatDuration(result.duration_seconds)].join(" · ");
        const output = document.createElement("p");
        output.dir = "auto";
        const audio = document.createElement("audio");
        audio.controls = true;
        audio.preload = "none";
        audio.hidden = true;
        const download = document.createElement("a");
        download.className = "text-button";
        download.textContent = "دریافت صوت";
        download.hidden = true;
        const copy = document.createElement("button");
        copy.className = "text-button";
        copy.textContent = "کپی متن";
        copy.hidden = true;
        copy.onclick = async () => {
          try { await navigator.clipboard.writeText(output.textContent); copy.textContent = "کپی شد"; }
          catch { copy.textContent = "کپی انجام نشد"; }
        };
        const remove = document.createElement("button");
        remove.className = "text-button danger";
        remove.textContent = "حذف ضبط";
        remove.onclick = async () => {
          if (!await window.confirmAction("صوت و متن این ضبط حذف شوند؟", "حذف ضبط")) return;
          const deletion = await fetch(`/api/jobs/${result.id}`, { method: "DELETE" }).catch(() => null);
          if (deletion?.ok) loadTypingHistory();
          else status.textContent = "حذف ضبط انجام نشد.";
        };
        let opened = false;
        item.ontoggle = async () => {
          if (!item.open) { audio.pause(); return; }
          if (opened) return;
          output.textContent = "در حال دریافت متن…";
          try {
            const detail = await fetch(`/api/jobs/${result.id}`, { signal: request.signal });
            if (!detail.ok) throw new Error();
            const saved = await detail.json();
            output.textContent = saved.transcript || "متنی ثبت نشده است.";
            copy.hidden = !saved.transcript;
            if (saved.media_available) {
              audio.src = `/api/jobs/${result.id}/media`;
              download.href = audio.src + "?download=1";
              audio.hidden = download.hidden = false;
            }
            opened = true;
          } catch { output.textContent = "متن دریافت نشد. دوباره این ضبط را باز کنید."; }
        };
        item.append(title, output, audio, download, copy, remove);
        row.append(item);
        return row;
      });
      for (const audio of list.querySelectorAll("audio")) audio.pause();
      list.replaceChildren(...entries);
      status.textContent = entries.length ? "" : "هنوز ضبطی ذخیره نشده است.";
    } catch { if (!request.signal.aborted) status.textContent = "تاریخچه دریافت نشد."; }
  }
  typingHistory.ontoggle = () => { if (typingHistory.open) loadTypingHistory(); };
  window.addEventListener("history-changed", () => { if (typingHistory.open) loadTypingHistory(); });
  window.addEventListener("typing-view-hidden", () => {
    for (const audio of list.querySelectorAll("audio")) audio.pause();
  });
}
if (historyCard) {
  const historyStatus = $("#history-status");
  const historyList = $("#history-list");
  let historyRequest;

  async function loadHistory() {
    historyRequest?.abort();
    const request = new AbortController();
    historyRequest = request;
    historyStatus.textContent = "در حال دریافت تاریخچه…";
    try {
      const response = await fetch("/api/history", { signal: request.signal });
      if (!response.ok) throw new Error();
      const results = await response.json();
      if (request.signal.aborted) return;
      historyList.replaceChildren();
      historyStatus.textContent = results.length ? "" : "هنوز متنی ذخیره نشده است.";
      const dates = new Intl.DateTimeFormat("fa-IR", { dateStyle: "medium", timeStyle: "short" });
      for (const result of results) {
        const row = document.createElement("li");
        row.className = "queue-row";
        const title = document.createElement("button");
        title.type = "button";
        title.className = "text-button history-title";
        title.dir = "auto";
        title.textContent = result.title || result.original_name;
        title.addEventListener("click", () => {
          if (batchId && !queueRows.has(result.id)) navigateToBatch(null);
          showResult({ ...result, has_partial_text: result.status !== "completed" }, true);
        });
        const info = document.createElement("small");
        const savedAt = result.history_saved_at ? dates.format(new Date(result.history_saved_at)) : "";
        info.textContent = [conversionMetadata(result), result.status !== "completed" ? "متن ناتمام" : "", savedAt]
          .filter(Boolean).join(" · ");
        const entry = document.createElement("div");
        entry.className = "history-entry";
        const source = document.createElement("small");
        source.className = "history-source";
        const filename = document.createElement("bdi");
        filename.textContent = result.original_name;
        source.append("فایل اصلی ", filename);
        entry.append(title, source, info);
        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "text-button danger";
        remove.textContent = "حذف این فایل";
        remove.setAttribute("aria-label", `حذف این فایل از تاریخچه: ${title.textContent}`);
        remove.addEventListener("click", async () => {
          if (!await window.confirmAction(`متن «${title.textContent}» و فایل اصلی آن در صورت وجود برای همیشه حذف شوند؟`, "حذف این فایل")) return;
          try {
            if (displayedResult?.id === result.id) unloadMedia();
            const response = await fetch(`/api/jobs/${result.id}`, { method: "DELETE" });
            if (!response.ok) throw new Error();
            clearTimeout(transcriptEdits.get(result.id)?.timer);
            transcriptEdits.delete(result.id);
            speakerReview?.forget(result.id);
            if (queueRows.has(result.id) && queueRows.size > 1) navigateToBatch(batchId);
            else if (selectedResultId === result.id || queueRows.has(result.id)) navigateToBatch(null);
            loadHistory();
          } catch {
            historyStatus.textContent = "حذف متن انجام نشد. دوباره تلاش کنید.";
          }
        });
        row.append(entry, remove);
        historyList.append(row);
      }
    } catch {
      if (!request.signal.aborted) historyStatus.textContent = "تاریخچه دریافت نشد. دوباره بخش تاریخچه را باز کنید.";
    }
  }
  historyCard.addEventListener("toggle", () => { if (historyCard.open) loadHistory(); });
  window.addEventListener("history-changed", () => { if (historyCard.open) loadHistory(); });
  elements.saveText.addEventListener("click", async () => {
    const result = displayedResult;
    if (!result || elements.saveText.disabled) return;
    elements.saveText.disabled = true;
    try {
      await saveTranscript(result.id);
      const response = await fetch(`/api/history/${result.id}`, { method: "PUT" });
      if (!response.ok) throw new Error();
      if (displayedResult?.id === result.id) {
        elements.saveText.disabled = true;
        elements.saveText.textContent = "در تاریخچه ذخیره شد";
        setMessage(elements.copyFeedback, "متن در تاریخچه ذخیره شد.");
      }
      if (historyCard.open) loadHistory();
    } catch {
      if (displayedResult?.id === result.id) {
        elements.saveText.disabled = false;
        setMessage(elements.copyFeedback, "ذخیرهٔ متن انجام نشد. دوباره تلاش کنید.");
      }
    }
  });
  elements.deleteBatch.addEventListener("click", async () => {
    const id = batchId;
    if (!id || !await window.confirmAction("فایل‌های اصلی و متن‌های ذخیره‌نشدهٔ این صف حذف شوند؟ متن‌های ذخیره‌شده در تاریخچه می‌مانند.", "حذف فایل‌های صف")) return;
    try {
      await Promise.all([...queueRows.keys()].flatMap(id => [saveTranscript(id), speakerReview?.save(id)]));
      unloadMedia();
      const response = await fetch(`/api/batches/${id}`, { method: "DELETE" });
      if (!response.ok) throw new Error("حذف کامل نشد. دوباره تلاش کنید.");
      try { localStorage.removeItem("whisper-last-batch"); } catch { /* storage is optional */ }
      elements.lastBatch.hidden = true;
      navigateToBatch(null);
      if (historyCard.open) loadHistory();
    } catch (error) {
      pollBatch();
      setMessage(elements.batchFeedback, error.message || "حذف کامل نشد. دوباره تلاش کنید.");
    }
  });

  const feedback = $("#product-feedback");
  const productMessage = $("#product-message");
  const exitConfirmation = $("#exit-confirmation");
  const exitButton = $("#exit-product");
  const exitYes = $("#exit-yes");
  const exitNo = $("#exit-no");

  function showProductMessage(message, confirmExit = false) {
    productMessage.textContent = message;
    exitConfirmation.hidden = !confirmExit;
    feedback.hidden = !message;
    if (confirmExit) exitNo.focus();
  }

  async function exitApp(confirmed) {
    if (exitButton.disabled) return;
    if (uploading && !confirmed) {
      showProductMessage("ارسال فایل‌ها هنوز در جریان است. از برنامه خارج می‌شوید؟", true);
      return;
    }
    exitButton.disabled = exitYes.disabled = true;
    try {
      await Promise.all([...transcriptEdits.keys()].map(saveTranscript));
      await speakerReview?.saveAll();
      const response = await fetch("/api/exit", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ confirmed }),
      });
      const info = await response.json();
      if (!response.ok) {
        showProductMessage(info.error || "خروج انجام نشد. دوباره تلاش کنید.", info.confirm_exit === true);
        return;
      }
      elements.drop.disabled = elements.submit.disabled = true;
      if (window.chrome?.webview) {
        window.chrome.webview.postMessage("close-avanevis");
      } else {
        window.close();
        showProductMessage("برنامه بسته شد. این زبانه را می‌توانید ببندید.");
      }
    } catch (error) {
      showProductMessage(error.message || "ارتباط با برنامه برقرار نشد.");
    } finally {
      exitButton.disabled = exitYes.disabled = false;
    }
  }

  exitButton.addEventListener("click", () => exitApp(false));
  exitYes.addEventListener("click", () => exitApp(true));
  exitNo.addEventListener("click", () => {
    showProductMessage("");
    exitButton.focus();
  });
}
