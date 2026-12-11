(() => {
  const get = (id) => document.getElementById(id);
  const dialog = get("fault-report");
  const drawer = get("models");
  const openReport = get("open-fault-report");
  const reportNotice = get("report-notice");
  const manualReport = get("open-manual-report");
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
  const reportTime = new Intl.DateTimeFormat("fa-IR", { dateStyle: "medium", timeStyle: "short" });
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
    get("fault-message").textContent = message;
    const recorded = new Date(report.at);
    const timeLabel = get("fault-time");
    timeLabel.hidden = !Number.isFinite(recorded.getTime());
    timeLabel.textContent = timeLabel.hidden ? "" : `زمان ثبت گزارش: ${reportTime.format(recorded)}`;
    get("fault-guidance").textContent = guidance;
    get("fault-guidance").hidden = !guidance;
    const scope = report.details
      ? "گزارش شامل مشخصات سخت‌افزار، اطلاعات فنی حداکثر سه تبدیل آخر و رویدادهای اخیر برنامه است. فایل صوتی، نام فایل و متن تبدیل در گزارش درج نمی‌شوند."
      : "فایل صوتی، نام فایل و متن تبدیل در گزارش درج نمی‌شوند.";
    get("fault-consent").textContent = online
      ? `گزارش پس از تأیید شما به ${destination} ارسال می‌شود. ${scope}`
      : `${scope} می‌توانید گزارش را ذخیره و برای پشتیبانی بفرستید.`;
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
      openReport.hidden = reportNotice.hidden = !current;
    } catch { /* The next poll can reconnect after an engine restart. */ }
  }

  async function openManualReport(event) {
    if (busy) return;
    manualTrigger = event.currentTarget;
    busy = manualReport.disabled = true;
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
      supportFeedback.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد." : error.message;
    } finally {
      busy = manualReport.disabled = false;
    }
  }
  manualReport.onclick = openManualReport;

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
      openReport.hidden = reportNotice.hidden = true;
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
  dialog.addEventListener("close", () => {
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
  reportNotice.onclick = () => { if (!busy) openFault(); };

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
})();
