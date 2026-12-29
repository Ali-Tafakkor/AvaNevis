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
const mediaExtensions = new Set(elements.file.accept.split(","));
const maxUploadBytes = Number(elements.file.dataset.maxBytes);
let selectionTooLarge = false;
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
const pendingTitles = new Map();
let readGeneration = 0;
let batchGeneration = 0;
const workspaces = createWorkspaces();
let savePendingTitle;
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

// A speaker may genuinely repeat a word. Offer a selection, never rewrite speech.
function repeatedWordRange(text) {
  let previous, start, end, count = 0;
  for (const match of text.matchAll(/[\p{L}\p{N}][\p{L}\p{M}\p{N}\u200c]*/gu)) {
    const word = match[0].toLowerCase();
    if (word !== previous) {
      if (count >= 8) break;
      previous = word;
      start = match.index;
      count = 0;
    }
    count++;
    end = match.index + match[0].length;
  }
  return count >= 8 ? [start, end] : null;
}

function updateResultActions(result) {
  const empty = !elements.transcript.value.trim();
  const complete = result.status === "completed";
  const noSpeech = empty && !result.edit_revision && !(result.transcript || "").trim();
  elements.resultStatus.textContent = !complete ? "متن ناتمام" : empty ? "بدون متن" : "تکمیل شد";
  const warning = $("#result-warning");
  let message = "";
  if (!complete) message = result.error || "این تبدیل کامل نشده است.";
  else if (noSpeech) {
    message = "گفتاری تشخیص داده نشد. صدای ورودی و زبان انتخابی را بررسی کنید یا مدل دیگری را امتحان کنید.";
    if (result.live_recording && result.history_saved_at && result.media_available)
      message += " صدای ضبط‌شده در تاریخچه ذخیره شده است.";
    else if (elements.saveText && !result.history_saved_at)
      message += " اگر اینجا متن بنویسید، در تاریخچه ذخیره می‌شود.";
  } else if (!empty && !result.edit_revision && Array.isArray(result.segments)
      && result.segments.some(segment => segment?.stream_recovered)) {
    message = "برنامه برای بازیابی متن، صدای فایل را با روش پردازش زنده هم بررسی کرد. متن را با پخش صدا بازبینی کنید.";
  }
  if (warning.textContent !== message) warning.textContent = message;
  warning.hidden = !message;
  const repeated = complete && !empty && !result.edit_revision && !transcriptEdits.has(result.id)
    ? repeatedWordRange(elements.transcript.value) : null;
  $("#repeat-review").hidden = !repeated;
  $("#select-repetition").onclick = !repeated ? null : () => {
    elements.transcript.focus();
    elements.transcript.setSelectionRange(...repeated);
  };
  elements.transcript.placeholder = noSpeech ? "متنی تشخیص داده نشد." : "متن را اینجا بنویسید.";
  elements.copy.disabled = empty;
  $("#plain-downloads").hidden = empty;
  if (elements.saveText) elements.saveText.disabled = empty || Boolean(result.history_saved_at);
}

elements.transcript.addEventListener("input", () => {
  const result = displayedResult;
  if (!result) return;
  const edit = transcriptEdits.get(result.id) || {
    saved: result.transcript || "", revision: result.edit_revision || 0,
  };
  edit.value = elements.transcript.value;
  transcriptEdits.set(result.id, edit);
  updateResultActions(result);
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
  if (!resultNameDialog || !pendingTitles.size || document.hidden || $("dialog[open]") ||
      document.activeElement === elements.transcript || window.avaLive?.active || $("#exit-product")?.disabled) return;
  const job = pendingTitles.values().next().value;
  pendingTitles.delete(job.id);
  const audioOnly = job.live_recording && job.has_text === false;
  $("#result-name-title").textContent = audioOnly ? "نام ضبط" : job.live_recording ? "نام ضبط و متن" : "نام متن در تاریخچه";
  $("#result-name-default").textContent = job.live_recording ? "نام پیش‌فرض" : "استفاده از نام فایل";
  resultNameDialog.dataset.jobId = job.id;
  $("#result-name-details").textContent = audioOnly
    ? "گفتاری تشخیص داده نشد. صدای ضبط‌شده را می‌توانید با این نام در تاریخچه پیدا کنید."
    : job.live_recording
    ? "این نام برای فایل صوتی و متن آن در تاریخچه و هنگام دریافت خروجی استفاده می‌شود."
    : [job.original_name, conversionMetadata(job)].filter(Boolean).join(" · ");
  const input = $("#result-name-input");
  input.value = "";
  input.placeholder = job.original_name;
  setMessage($("#result-name-error"), "");
  resultNameDialog.showModal();
}

function offerResultName(job) {
  if (!resultNameDialog) return;
  if (job && !namedResults.has(job.id) && resultNameDialog.dataset.jobId !== job.id) pendingTitles.set(job.id,job);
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
      pendingTitles.delete(jobId);
      if (result.title) workspaces.rename(jobId,result.title);
      if (displayedResult?.id === jobId && result.title) {
        elements.resultTitle.textContent = result.title;
        displayedResult.history_title = result.title;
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

  savePendingTitle = async () => {
    if (!resultNameDialog.open || !input.value.trim()) return;
    await saveName(input.value);
    if (resultNameDialog.open) throw new Error("نام متن هنوز ذخیره نشده است. به برنامه برگردید و نام را بررسی کنید.");
  };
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
  elements.submit.disabled = uploading || selectionTooLarge || selectedFiles.length === 0 || !option || option.disabled || needsDownload;
  elements.languageHint.hidden = !forcedLanguage && !needsDownload;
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
  title.title = name;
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

function renderSelection(warning = "") {
  const count = selectedFiles.length;
  elements.selection.hidden = count === 0;
  const size = selectedFiles.reduce((total, file) => total + file.size, 0);
  selectionTooLarge = size >= maxUploadBytes;
  if (selectionTooLarge) warning += " حجم صف به سقف ۱۰ گیگابایت رسیده است. چند فایل را در صف جداگانه بفرستید.";
  setMessage($("#upload-error"), warning.trim());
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
  if (uploading || !files.length) return;
  const skipped = [];
  for (const file of files) {
    const dot = file.name.lastIndexOf(".");
    if (dot <= 0 || !mediaExtensions.has(file.name.slice(dot).toLowerCase())) {
      skipped.push(`فرمت «${file.name}» پشتیبانی نمی‌شود.`);
    } else if (file.size === 0) {
      skipped.push(`فایل «${file.name}» خالی است.`);
    } else {
      selectedFiles.push(file);
    }
  }
  const summary = skipped.slice(0, 2).join(" ");
  renderSelection(summary + (skipped.length > 2 ? ` ${persianDigits.format(skipped.length - 2)} فایل دیگر هم افزوده نشدند.` : ""));
}

let modelWasSelected = false;
elements.model.addEventListener("change", () => {
  modelWasSelected = true;
  syncModelSettings();
});
function prepareGoyaLanguage() {
  syncModelSettings();
  if (elements.goyaLanguageDownload?.hidden === false && !uploading) {
    const key = elements.language.value === "ar" ? "tinyasr-ar" : elements.language.value === "fa" ? (elements.model.selectedOptions[0]?.dataset.goyaBase || "tinyasr-en-fa") : "tinyasr-en-fa";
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
// A miss just outside the drop zone must not navigate away from unsaved work.
for (const name of ["dragover", "drop"]) {
  document.addEventListener(name, event => {
    if (event.dataTransfer?.types.includes("Files")) event.preventDefault();
  });
}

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
  if (!workspaces.active || (!batchId && workspaces.active.job !== job.id)) {
    return workspaces.openJob(job);
  }
  if (navigate && displayedResult?.id === job.id) {
    elements.resultCard.scrollIntoView({block:"nearest"});
    return;
  }
  if (navigate && selectedResultId !== job.id && displayedResult) {
    const source = workspaces.active;
    try { await workspaces.saveBeforeSwitch(); }
    catch (error) { workspaces.notice(error.message); return; }
    if (source !== workspaces.active) return;
    workspaces.capture();
  }
  const generation = ++readGeneration;
  const currentBatch = batchId;
  selectedResultId = job.id;
  workspaces.choose(job);
  displayedResult = null;
  speakerReview?.reset();
  unloadMedia();
  $("#workspace-loading").hidden = false;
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
    $("#workspace-loading").hidden = true;
    const message = job.error || (job.status === "cancelled" ? "پردازش این فایل لغو شد." : "پردازش این فایل کامل نشد.");
    showError(job.original_name, message);
    if (navigate) elements.errorCard.scrollIntoView({ block: "nearest" });
    return;
  }

  try {
    const response = await fetch(`/api/jobs/${job.id}`, { cache: "no-store" });
    if (!response.ok) throw new Error();
    const result = await response.json();
    if (generation !== readGeneration || batchId !== currentBatch || selectedResultId !== job.id) return;
    displayedResult = result;
    workspaces.choose(result);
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
    updateResultActions(result);
    if (elements.saveText) {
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
    workspaces.restore(result);
    if (navigate && !$("#workspaces").hidden && matchMedia("(max-width: 930px)").matches)
      elements.resultCard.scrollIntoView({block:"start"});
  } catch {
    if (generation === readGeneration && batchId === currentBatch && selectedResultId === job.id) {
      showError(job.original_name || "فایل", "نتیجه دریافت نشد. دوباره این فایل را باز کنید.");
    }
  } finally {
    if (generation === readGeneration) $("#workspace-loading").hidden = true;
  }
}

async function retryResultFile(id, button) {
  const source = workspaces.active;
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
    if (source !== workspaces.active) return;
    if (job.batch_id && job.batch_id !== batchId) {
      await workspaces.retryQueue(job.batch_id,id);
      window.dispatchEvent(new Event("history-changed"));
      return;
    }
    selectedResultId = null;
    elements.resultCard.hidden = elements.errorCard.hidden = true;
    clearTimeout(pollTimer);
    pollBatch();
    window.dispatchEvent(new Event("history-changed"));
  } catch (error) {
    if (source === workspaces.active) showError(displayedResult?.original_name || "تلاش دوباره", error.message);
    else workspaces.notice(error.message);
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
  workspaces.queueInfo(batch,Boolean(active));
  $("#workspace-panel").classList.toggle("many-files",jobs.length>1);
  if (elements.deleteBatch) elements.deleteBatch.hidden = Boolean(active);

  let historyChanged = false;
  for (const [index, job] of jobs.entries()) {
    let button = queueRows.get(job.id);
    if (!button) {
      const { row } = queueRow(job.history_title || job.original_name, index);
      button = document.createElement("button");
      button.type = "button";
      button.className = "queue-control queue-status";
      row.append(button);
      elements.batchFiles.append(row);
      queueRows.set(job.id, button);
    }
    const title = button.closest("li").querySelector("strong");
    const name = job.history_title || job.original_name;
    if (title.textContent !== name) title.textContent = title.title = name;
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
  const generation = ++batchGeneration;
  if (!currentBatch) return;
  try {
    const response = await fetch(`/api/batches/${currentBatch}`, { cache: "no-store" });
    if (currentBatch !== batchId || generation !== batchGeneration) return;
    if (response.status === 404) {
      setMessage(elements.batchFeedback, "این صف پیدا نشد.");
      $("#workspace-loading").hidden = true;
      updateProgress(null);
      return;
    }
    if (!response.ok) throw new Error();
    const batch = await response.json();
    if (currentBatch !== batchId || generation !== batchGeneration) return;
    setMessage(elements.batchFeedback, "");
    if (renderBatch(batch)) pollTimer = setTimeout(pollBatch, 900);
  } catch {
    if (currentBatch !== batchId || generation !== batchGeneration) return;
    setMessage(elements.batchFeedback, "ارتباط قطع شد؛ وضعیت صف دوباره بررسی می‌شود.");
    pollTimer = setTimeout(pollBatch, 1800);
  }
}

function openBatch(id, initialBatch = null, resultId = null) {
  ++readGeneration;
  ++batchGeneration;
  clearTimeout(pollTimer);
  $("#workspace-loading").hidden = true;
  setMessage($("#workspace-error"),"");
  $("#workspace-panel").classList.remove("many-files");
  batchId = id;
  activeJobId = null;
  cancellingJobId = null;
  selectedResultId = null;
  preferredResultId = resultId;
  displayedResult = null;
  speakerReview?.reset();
  unloadMedia();
  queueRows.clear();
  elements.batchFiles.replaceChildren();
  elements.batchSummary.textContent = id ? "در حال دریافت وضعیت صف…" : "";
  setMessage(elements.batchFeedback, "");
  elements.batchCard.hidden = !id;
  if (elements.deleteBatch) elements.deleteBatch.hidden = true;
  elements.resultCard.hidden = true;
  elements.errorCard.hidden = true;
  updateProgress(null);
  renderSelection();
  if (initialBatch) renderBatch(initialBatch);
  if (id) pollBatch();
  else if (resultId) showResult({ id: resultId, status: "completed" });
}

function navigateToBatch(id,batch = null) {
  return workspaces.openQueue(id,batch);
}

elements.form.addEventListener("submit", (event) => {
  event.preventDefault();
  if (!selectedFiles.length || uploading || elements.submit.disabled) return;
  const form = new FormData();
  for (const file of selectedFiles) form.append("files", file);
  form.append("model", elements.model.value);
  form.append("language", elements.language.value);
  if (speakerReview?.enabled()) {
    form.append("diarization", "1");
    form.append("speaker_limit", $("#speaker-limit").value);
  }

  uploading = true;
  document.body.classList.add("is-transcribing");
  renderSelection();
  setMessage($("#upload-error"),"");
  $("#upload-status").hidden = false;
  const meter = $("#upload-status progress");
  meter.value=0;

  const xhr = new XMLHttpRequest();
  xhr.open("POST", "/api/batches");
  xhr.responseType = "json";
  xhr.upload.onprogress = (upload) => {
    if (upload.lengthComputable) meter.value=100*upload.loaded/upload.total;
  };
  const failUpload = (message) => {
    uploading = false;
    document.body.classList.remove("is-transcribing");
    renderSelection();
    $("#upload-status").hidden = true;
    setMessage($("#upload-error"),message);
    $("#upload-error").scrollIntoView({block:"nearest"});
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
    $("#upload-status").hidden = true;
    renderSelection();
    elements.lastBatch.href = "?batch="+batch.id;
    elements.lastBatch.hidden = false;
    navigateToBatch(batch.id, batch);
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
    const shortcut = navigator.platform?.startsWith("Mac") ? "⌘+C" : "Ctrl+C";
    message = `متن انتخاب شد. برای کپی ${shortcut} بزنید.`;
  }
  if (displayedResult === result) setMessage(elements.copyFeedback, message);
});

elements.newJob.addEventListener("click", () => {
  workspaces.showSection("conversion");
  if (!$("#live-card") || $("#live-card").hidden) elements.drop.focus({preventScroll:true});
});
window.addEventListener("ava-live-result", ({detail}) => {
  $("#live-card").hidden = true;
  $("#open-live").setAttribute("aria-expanded","false");
  workspaces.openJob(detail.pending_title?.id === detail.id ? detail.pending_title : {id:detail.id});
  offerResultName(detail.pending_title);
  if (detail.notice) workspaces.notice(detail.notice);
});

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
    elements.lastBatch.hidden = !data.last_batch;
    if (data.last_batch) elements.lastBatch.href = "?batch="+data.last_batch;
    const state = data.model_state.state;
    const availableCount = data.models.filter((model) => model.available).length;
    const currentModel = elements.model.value;
    for (const model of data.models) {
      const option = [...elements.model.options].find((item) => item.value === model.key);
      if (!option) continue;
      option.disabled = !model.available && !model.recommended;
      if (model.languages) option.dataset.goyaLanguages = JSON.stringify(model.languages);
      if (model.base) option.dataset.goyaBase = model.base;
      option.textContent = model.label + (model.recommended ? " (پیشنهادی)" : "") + (model.available ? "" : " — نصب نشده");
    }
    const isCurrentAvailable = data.models.some((model) => model.key === currentModel && (model.available || model.recommended));
    if ((!modelWasSelected || !isCurrentAvailable) && availableCount) elements.model.value = data.default_model;
    const installPrompt = $("#install-model-prompt");
    if (installPrompt) installPrompt.hidden = availableCount > 0;
    speakerReview?.setReady(data.diarization_ready === true);
    syncModelSettings();
    if (!batchId || $("#workspaces").hidden) {
      document.body.classList.toggle("is-transcribing", uploading || Boolean(data.transcription_active));
      document.body.classList.toggle("is-shenava-transcribing", data.active_model === "shenava-koochik");
    }
    if ($("#history-card") || !batchId || state === "loading") systemTimer = setTimeout(refreshSystem, 2200);
  } catch {
    if (!request.signal.aborted) systemTimer = setTimeout(refreshSystem, 3500);
  }
}
window.addEventListener("models-changed", refreshSystem);

const historyCard = $("#history-card");
const typingHistory = $("#direct-history-card");
const historyPage = $("#history-page");
const historySearch = $("#history-search");
const historyFilter = $("#history-filter");
const historyDates = new Intl.DateTimeFormat("fa-IR", { dateStyle: "medium", timeStyle: "short" });
function historyDate(value) {
  // A single unreadable timestamp must not interrupt either history list.
  const date = typeof value === "string" ? Date.parse(value) : NaN;
  return Number.isFinite(date) ? historyDates.format(date) : "تاریخ نامشخص";
}
function filterHistory() {
  const query = (historySearch?.value || "").trim().toLocaleLowerCase().replace(/ي/g, "ی").replace(/ك/g, "ک");
  const kind = historyFilter?.value || "all";
  for (const row of historyPage?.querySelectorAll("#history-list > li, #direct-history-list > li") || []) {
    row.hidden = (kind !== "all" && row.dataset.kind !== kind) || !row.textContent.toLocaleLowerCase().replace(/ي/g, "ی").replace(/ك/g, "ک").includes(query);
  }
  if (historyCard) historyCard.hidden = kind === "direct";
  if (typingHistory) typingHistory.hidden = !["all", "direct"].includes(kind);
}
historySearch?.addEventListener("input", filterHistory);
historyFilter?.addEventListener("change", filterHistory);
window.showAvaNevisSection = workspaces.showSection;
$("#open-history")?.addEventListener("click", () => window.showAvaNevisSection("history"));
$("#open-conversion")?.addEventListener("click", () => window.showAvaNevisSection("conversion"));
if (typingHistory) {
  const list = $("#direct-history-list");
  const status = $("#direct-history-status");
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
        row.dataset.kind = "direct";
        const item = document.createElement("details");
        item.className = "direct-history-output";
        const title = document.createElement("summary");
        title.textContent = [result.direct_application, result.model_label,
          historyDate(result.history_saved_at), formatDuration(result.duration_seconds)].join(" · ");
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
        copy.textContent = "کپی کل متن";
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
      filterHistory();
      status.textContent = entries.length ? "" : "هنوز ضبطی ذخیره نشده است.";
    } catch { if (!request.signal.aborted) status.textContent = "تاریخچه دریافت نشد."; }
  }
  typingHistory.ontoggle = () => { if (typingHistory.open && !historyPage.hidden) loadTypingHistory(); };
  window.addEventListener("history-changed", () => { if (typingHistory.open && !historyPage.hidden) loadTypingHistory(); });
  window.addEventListener("history-view-open", () => { if (typingHistory.open) loadTypingHistory(); });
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
      for (const result of results) {
        const row = document.createElement("li");
        row.className = "queue-row";
        row.dataset.kind = result.live_recording || result.original_name?.startsWith("ضبط زنده ") ? "live" : "file";
        const title = document.createElement("button");
        title.type = "button";
        title.className = "text-button history-title";
        title.dir = "auto";
        title.textContent = result.title || result.original_name;
        title.addEventListener("click", () => {
          workspaces.openJob(result);
        });
        const info = document.createElement("small");
        const savedAt = historyDate(result.history_saved_at);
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
            await workspaces.removedJob(result.id,result.batch_id);
            loadHistory();
          } catch {
            historyStatus.textContent = "حذف متن انجام نشد. دوباره تلاش کنید.";
          }
        });
        const glyph = $("#history-icons").content.querySelector('[data-kind="' + row.dataset.kind + '"]');
        row.append(glyph.cloneNode(true), entry, remove);
        historyList.append(row);
      }
      filterHistory();
    } catch {
      if (!request.signal.aborted) historyStatus.textContent = "تاریخچه دریافت نشد. دوباره بخش تاریخچه را باز کنید.";
    }
  }
  historyCard.addEventListener("toggle", () => { if (historyCard.open && !historyPage.hidden) loadHistory(); });
  window.addEventListener("history-changed", () => { if (historyCard.open && !historyPage.hidden) loadHistory(); });
  window.addEventListener("history-view-open", () => { if (historyCard.open) loadHistory(); });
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
      elements.lastBatch.hidden = true;
      await workspaces.closeBatch(id);
      refreshSystem();
      workspaces.refreshArchive();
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
  const native = window.chrome?.webview;
  const desktopExit = native && $("#desktop-exit");
  const desktopStatus = $("#desktop-exit-status");

  function showExitChoice() {
    if (!desktopExit || exitButton.disabled) return;
    $("#desktop-mic-warning").hidden = !window.avaLive?.active;
    desktopStatus.hidden = true;
    if (!desktopExit.open) desktopExit.showModal();
  }

  function exitProgress(message) {
    if (!desktopExit) return;
    desktopStatus.textContent = message;
    desktopStatus.hidden = false;
  }

  async function saveWorkspace() {
    await Promise.all([...transcriptEdits.keys()].map(saveTranscript));
    await speakerReview?.saveAll();
    await savePendingTitle?.();
    await workspaces.saved();
  }
  window.saveAvaWorkspace = saveWorkspace;

  function showProductMessage(message, confirmExit = false) {
    productMessage.textContent = message;
    exitConfirmation.hidden = !confirmExit;
    feedback.hidden = !message;
    if (confirmExit) exitNo.focus();
  }

  async function exitApp(confirmed) {
    if (exitButton.disabled) return;
    if (!desktopExit && !confirmed && window.avaLive?.active) {
      showProductMessage("ضبط را تمام کنیم و پس از ذخیره از برنامه خارج شویم؟", true);
      return;
    }
    if (desktopExit && uploading) {
      exitProgress("انتقال فایل به آوانویس تمام نشده است. پس از پایان انتقال خارج شوید یا در پس‌زمینه ادامه دهید.");
      return;
    }
    if (uploading && !confirmed) {
      showProductMessage("ارسال فایل‌ها هنوز در جریان است. از برنامه خارج می‌شوید؟", true);
      return;
    }
    exitButton.disabled = exitYes.disabled = true;
    desktopExit?.querySelectorAll("button").forEach(button => { button.disabled = true; });
    let closed = false;
    try {
      exitProgress("در حال پایان ضبط و ذخیرهٔ تغییرات…");
      await window.avaLive?.finishForExit();
      await saveWorkspace();
      for (let attempt = 0; ; attempt++) {
        const response = await fetch("/api/exit", {
          method: "POST", headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ confirmed }),
        });
        const info = await response.json();
        if (response.ok) break;
        if (info.wait_for_save && attempt < 60) {
          exitProgress(info.error);
          await new Promise(resolve => setTimeout(resolve, 500));
          continue;
        }
        if (desktopExit) throw new Error(info.error || "خروج انجام نشد. دوباره تلاش کنید.");
        showProductMessage(info.error || "خروج انجام نشد. دوباره تلاش کنید.", info.confirm_exit === true);
        return;
      }
      closed = true;
      elements.drop.disabled = elements.submit.disabled = true;
      if (window.chrome?.webview) {
        window.chrome.webview.postMessage("close-avanevis");
      } else {
        window.close();
        showProductMessage("برنامه بسته شد. این زبانه را می‌توانید ببندید.");
      }
    } catch (error) {
      const message = error.message || "ارتباط با برنامه برقرار نشد.";
      if (desktopExit) exitProgress(message);
      else showProductMessage(message);
    } finally {
      if (!closed) {
        window.avaLive?.resume();
        exitButton.disabled = exitYes.disabled = false;
        desktopExit?.querySelectorAll("button").forEach(button => { button.disabled = false; });
      }
    }
  }

  if (desktopExit) {
    desktopExit.addEventListener("cancel", event => { if (exitButton.disabled) event.preventDefault(); });
    $("#desktop-stay").onclick = () => desktopExit.close();
    $("#desktop-hide").onclick = () => {
      const picker = $("#direct-shortcut-dialog");
      if (picker?.open) picker.close();
      desktopExit.close();
      native.postMessage("background-avanevis");
    };
    $("#desktop-quit").onclick = () => exitApp(true);
    native.addEventListener("message", ({data}) => {
      if (data?.action === "desktop-exit") showExitChoice();
    });
    native.postMessage("desktop-ready");
  }
  exitButton.addEventListener("click", () => desktopExit ? showExitChoice() : exitApp(false));
  exitYes.addEventListener("click", () => exitApp(true));
  exitNo.addEventListener("click", () => {
    showProductMessage("");
    exitButton.focus();
  });
}

workspaces.restoreAddress();
refreshSystem();
