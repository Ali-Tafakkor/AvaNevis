(() => {
  const get = (id) => document.getElementById(id);
  const dialog = get("fault-report");
  const drawer = get("models");
  const openReport = get("open-fault-report");
  const manualReport = get("open-manual-report");
  const graphicsReport = get("performance-report");
  const openFeedback = get("open-feedback");
  const feedbackDialog = get("feedback-dialog");
  const feedbackForm = get("feedback-form");
  const feedbackMessage = get("feedback-message");
  const feedbackStatus = get("feedback-status");
  const feedbackSend = get("feedback-send");
  const feedbackCancel = get("feedback-cancel");
  const supportFeedback = get("support-feedback");
  const reportSend = get("fault-send");
  const reportDiscard = get("fault-discard");
  const deferred = new Set();
  let current = null;
  let busy = false;
  let returnToSettings = false;
  let manualTrigger = manualReport;
  let feedbackId;

  function openSupport(modal) {
    modal.querySelector(".support-content").hidden = false;
    modal.querySelector(".support-success").hidden = true;
    modal.showModal();
  }

  function showSuccess(modal, message) {
    const success = modal.querySelector(".support-success");
    modal.querySelector(".support-content").hidden = true;
    success.hidden = false;
    success.querySelector("[role=status]").textContent = message;
    success.querySelector("button").focus();
    const timer = setTimeout(() => modal.close(), 5000);
    modal.addEventListener("close", () => clearTimeout(timer), { once: true });
  }

  function openFault(fromSettings = false) {
    if (!current || document.querySelector("dialog[open]")) return;
    const { report, message, guidance, online, destination } = current;
    const manual = report.code === "manual_report";
    returnToSettings = fromSettings;
    get("fault-title").textContent = manual ? "گزارش فنی آوانویس" : "گزارش خطای آوانویس";
    get("fault-message").textContent = manual ? message : `متأسفیم که کار شما با مشکل روبه‌رو شد. ${message}`;
    get("fault-guidance").textContent = guidance;
    get("fault-guidance").hidden = !guidance;
    get("fault-resources").hidden = manual;
    get("fault-consent").textContent = online
      ? `آیا مایلید گزارش فنی زیر به ${destination} ارسال شود؟ گزارش شامل فایل صوتی، نام فایل یا متن تبدیل نیست.`
      : "می‌توانید گزارش فنی را ذخیره و برای پشتیبانی بفرستید. دریافت آنلاین در این نسخه تنظیم نشده است.";
    get("fault-preview").textContent = JSON.stringify(report, null, 2);
    get("fault-feedback").textContent = "";
    get("fault-file").href = `/api/reports/${report.id}/download`;
    reportSend.hidden = !online;
    openSupport(dialog);
  }

  async function refreshReport() {
    if (document.hidden || dialog.open || busy) return;
    try {
      const response = await fetch("/api/reports/pending", { cache: "no-store" });
      if (!response.ok) return;
      const info = await response.json();
      if (dialog.open || busy) return;
      current = info.report ? info : null;
      openReport.hidden = !current;
      if (current && !deferred.has(info.report.id)) openFault();
    } catch { /* The next poll can reconnect after an engine restart. */ }
  }

  async function openManualReport(event) {
    if (busy) return;
    manualTrigger = event.currentTarget;
    busy = manualReport.disabled = graphicsReport.disabled = true;
    supportFeedback.textContent = "در حال آماده‌سازی گزارش…";
    try {
      const response = await fetch("/api/reports/manual", { method: "POST" });
      const info = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(info.error || "آماده‌سازی گزارش انجام نشد.");
      current = info;
      openReport.hidden = false;
      supportFeedback.textContent = "";
      drawer.close();
      openFault(true);
    } catch (error) {
      const status = manualTrigger === graphicsReport ? get("performance-feedback") : supportFeedback;
      status.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد." : error.message;
    } finally {
      busy = manualReport.disabled = graphicsReport.disabled = false;
    }
  }
  manualReport.onclick = graphicsReport.onclick = openManualReport;

  async function decide(action) {
    if (!current || busy) return;
    busy = true;
    reportSend.disabled = reportDiscard.disabled = true;
    try {
      const response = await fetch(`/api/reports/${current.report.id}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action, confirmed: action === "send" }),
      });
      if (!response.ok) {
        const data = await response.json().catch(() => ({}));
        throw new Error(data.error || "درخواست انجام نشد. دوباره تلاش کنید.");
      }
      current = null;
      openReport.hidden = true;
      if (action === "send") showSuccess(dialog, "گزارش فنی با موفقیت ارسال شد.");
      else {
        if (returnToSettings) supportFeedback.textContent = "گزارش حذف شد.";
        dialog.close();
      }
    } catch (error) {
      get("fault-feedback").textContent = error.message;
    } finally {
      busy = false;
      reportSend.disabled = reportDiscard.disabled = false;
    }
  }

  reportSend.onclick = () => decide("send");
  reportDiscard.onclick = () => decide("discard");
  get("fault-later").onclick = () => { if (!busy) dialog.close(); };
  dialog.addEventListener("cancel", (event) => { if (busy) event.preventDefault(); });
  get("fault-resources").onclick = () => {
    if (busy) return;
    returnToSettings = false;
    dialog.close();
    if (!drawer.open) drawer.showModal();
    get("performance-settings").open = true;
    get("performance-settings").scrollIntoView({ block: "nearest" });
  };
  dialog.addEventListener("close", () => {
    if (current) deferred.add(current.report.id);
    if (returnToSettings && !document.querySelector("dialog[open]")) {
      drawer.showModal();
      manualTrigger.focus();
    }
    returnToSettings = false;
    if (!current) refreshReport();
  });
  openReport.onclick = () => {
    if (!current || busy) return;
    supportFeedback.textContent = "";
    manualTrigger = openReport;
    drawer.close();
    openFault(true);
  };

  openFeedback.onclick = () => {
    if (busy) return;
    drawer.close();
    openSupport(feedbackDialog);
  };
  feedbackMessage.addEventListener("input", () => {
    feedbackId = undefined;
    feedbackStatus.textContent = "";
  });
  feedbackCancel.onclick = () => feedbackDialog.close();
  feedbackDialog.addEventListener("cancel", (event) => { if (busy) event.preventDefault(); });
  feedbackDialog.addEventListener("close", () => {
    if (!document.querySelector("dialog[open]")) {
      drawer.showModal();
      openFeedback.focus();
    }
  });
  feedbackForm.onsubmit = async (event) => {
    event.preventDefault();
    if (busy) return;
    const message = feedbackMessage.value.trim();
    if (!message) {
      feedbackStatus.textContent = "نظر یا پیشنهادتان را وارد کنید.";
      feedbackMessage.focus();
      return;
    }
    feedbackId ||= crypto.randomUUID().replaceAll("-", "");
    busy = feedbackSend.disabled = feedbackCancel.disabled = feedbackMessage.readOnly = true;
    feedbackStatus.textContent = "در حال ارسال…";
    try {
      const response = await fetch("/api/reports/feedback", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: feedbackId, message, confirmed: true }),
      });
      if (!response.ok) {
        const data = await response.json().catch(() => ({}));
        throw new Error(data.error || "ارسال انجام نشد. دوباره تلاش کنید.");
      }
      feedbackForm.reset();
      feedbackId = undefined;
      feedbackStatus.textContent = "";
      showSuccess(feedbackDialog, "نظر یا پیشنهاد شما با موفقیت ارسال شد.");
    } catch (error) {
      feedbackStatus.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد. دوباره تلاش کنید." : error.message;
    } finally {
      busy = feedbackSend.disabled = feedbackCancel.disabled = feedbackMessage.readOnly = false;
    }
  };
  refreshReport();
  setInterval(refreshReport, 3500);
  document.addEventListener("visibilitychange", refreshReport);

  const section = get("performance-settings");
  const form = get("performance-form");
  const threadSelect = get("performance-threads");
  const gpu = get("performance-gpu");
  const benchmark = get("performance-benchmark");
  const reportButton = get("performance-report");
  const cudaGuide = get("performance-cuda-guide");
  const modelSelect = get("model");
  const feedback = get("performance-feedback");
  const digits = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 1 });
  const seconds = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 2 });
  const graphicsProblems = {
    no_cuda_device: "گرافیک NVIDIA از طریق CUDA در دسترس نیست.",
    unsupported_cuda: "این کارت حالت پردازش لازم برای مدل را پشتیبانی نمی‌کند.",
    cuda_driver: "ارتباط CUDA با درایور NVIDIA برقرار نشد. پس از به‌روزرسانی درایور، برنامه را دوباره باز کنید.",
    cuda_libraries: "کتابخانهٔ cuBLAS از CUDA 12 بارگذاری نشد. مؤلفهٔ cuBLAS را از نصب‌کنندهٔ NVIDIA اضافه کنید و برنامه را دوباره باز کنید.",
    gpu_memory: "حافظهٔ آزاد گرافیکی برای اجرای این مدل در زمان آزمون کافی نبود. برنامه‌های گرافیکی را ببندید و دوباره امتحان کنید.",
    cuda_kernel: "درایور یا کارت نتوانست عملیات CUDA لازم برای مدل را اجرا کند.",
  };
  let poll;
  let maximumThreads = 0;
  let graphicsCanBenchmark = false;
  let performanceData;

  async function requestPerformance(path, method, payload) {
    const response = await fetch(path, {
      method, cache: "no-store", headers: { "Content-Type": "application/json" },
      body: payload ? JSON.stringify(payload) : undefined,
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(data.error || "دریافت وضعیت منابع انجام نشد.");
    return data;
  }

  function showSettings(data, syncInputs) {
    performanceData = data;
    const ram = data.resources.ram_mib;
    const available = data.resources.available_mib;
    get("performance-resources").textContent = [
      `${digits.format(data.resources.logical_cpus)} پردازندهٔ منطقی`,
      ram ? `${digits.format(ram / 1024)} گیگابایت رم` : "",
      available !== undefined ? `${digits.format(available / 1024)} گیگابایت در دسترس` : "",
      `پیشنهاد ${digits.format(data.recommended)} رشته، اجرای فعلی ${digits.format(data.threads)} رشته`,
      `سقف انتخاب ${digits.format(data.maximum_threads)} رشته`,
    ].filter(Boolean).join(" · ");
    if (maximumThreads !== data.maximum_threads) {
      maximumThreads = data.maximum_threads;
      threadSelect.replaceChildren(new Option("خودکار", "0"));
      for (let count = 1; count <= maximumThreads; count += 1) {
        threadSelect.add(new Option(`${digits.format(count)} رشته`, String(count)));
      }
      threadSelect.value = String(data.settings.threads);
    }
    if (syncInputs) {
      threadSelect.value = String(data.settings.threads);
      gpu.checked = data.settings.gpu;
    }
    threadSelect.disabled = data.override;
    const graphics = data.graphics;
    const graphicsText = get("performance-graphics");
    const free = graphics.vram_available_mib;
    const name = graphics.name || (graphics.state === "available" ? "گرافیک سازگار با CUDA" : "");
    const problem = graphicsProblems[graphics.reason];
    if (graphics.state === "checking") {
      graphicsText.textContent = "در حال بررسی سازگاری گرافیک…";
    } else {
      graphicsText.textContent = [name, free === undefined ? "" :
        `${digits.format(free / 1024)} گیگابایت حافظهٔ گرافیکی در دسترس`, problem].filter(Boolean).join(" · ")
        || "وضعیت اجرای CUDA مشخص نشد.";
    }
    graphicsCanBenchmark = data.benchmark.state !== "running" && graphics.state === "available";
    reportButton.hidden = graphics.state === "checking" || data.benchmark.state === "running";
    cudaGuide.hidden = graphics.reason !== "cuda_libraries" && data.benchmark.reason !== "cuda_libraries";
    syncBenchmarkButton();
    syncGpuConsent();
    clearTimeout(poll);
    if (graphics.state === "checking" || data.benchmark.state === "running") {
      if (section.open) poll = setTimeout(() => loadSettings(false), 1100);
    }
    const result = data.benchmark;
    if (result.state === "running") {
      feedback.textContent = "در حال آزمون محلی CPU و GPU…";
    } else if (result.state === "unavailable") {
      const engine = result.device === "cpu" ? "پردازنده" : "گرافیک";
      feedback.textContent = graphicsProblems[result.reason] || (result.reason === "slow_operation"
        ? `آزمون ${engine} از مهلت تعیین‌شده گذشت.`
        : `اجرای مدل در مرحلهٔ آزمون ${engine} ناموفق بود. جزئیات فنی در بخش پشتیبانی آماده است.`);
    } else if (result.state === "completed") {
      const model = Array.from(modelSelect.options).find(option => option.value === result.model)?.textContent.trim();
      feedback.textContent = `${model || "مدل آزموده‌شده"} · زمان نمونه با ${digits.format(result.threads)} رشته روی CPU ${seconds.format(result.cpu_seconds)} و روی GPU ${seconds.format(result.gpu_seconds)} ثانیه بود. `
        + (result.faster ? "می‌توانید استفاده از گرافیک را فعال و ذخیره کنید." : "افزایش سرعت برای فعال‌سازی گرافیک کافی نبود.");
    }
  }

  function syncGpuConsent() {
    if (!performanceData) return;
    const { settings, gpu_ready, benchmark: result } = performanceData;
    const chosen = Number(threadSelect.value);
    const savedReady = chosen === settings.threads && gpu_ready.length > 0;
    const testedReady = result.state === "completed" && result.faster && chosen === result.configured_threads;
    gpu.disabled = !(gpu.checked || savedReady || testedReady);
  }

  function syncBenchmarkButton() {
    const cpuOnly = modelSelect.value === form.dataset.cpuOnlyModel;
    benchmark.disabled = !graphicsCanBenchmark || cpuOnly;
    benchmark.textContent = cpuOnly ? "شیوا روی پردازنده اجرا می‌شود" : "سنجش CPU و GPU با مدل انتخابی";
  }

  modelSelect.addEventListener("change", syncBenchmarkButton);
  threadSelect.addEventListener("change", syncGpuConsent);
  gpu.addEventListener("change", syncGpuConsent);
  window.addEventListener("models-changed", syncBenchmarkButton);

  async function loadSettings(syncInputs) {
    try {
      showSettings(await requestPerformance("/api/performance", "GET"), syncInputs);
    } catch (error) {
      feedback.textContent = error.message;
    }
  }

  section.addEventListener("toggle", () => { if (section.open) loadSettings(true); });
  form.onsubmit = async (event) => {
    event.preventDefault();
    try {
      const data = await requestPerformance("/api/performance", "PUT", { threads: Number(threadSelect.value), gpu: gpu.checked });
      showSettings(data, true);
      if (data.benchmark.state !== "running") feedback.textContent = "تنظیمات ذخیره شد.";
    } catch (error) {
      feedback.textContent = error.message;
    }
  };
  benchmark.onclick = async () => {
    benchmark.disabled = true;
    try {
      await requestPerformance("/api/performance/benchmark", "POST", {
        model: modelSelect.value, threads: Number(threadSelect.value),
      });
      await loadSettings(false);
    } catch (error) {
      syncBenchmarkButton();
      feedback.textContent = error.message;
    }
  };
})();
