(() => {
  const get = (id) => document.getElementById(id);
  const dialog = get("fault-report");
  const drawer = get("models");
  const openReport = get("open-fault-report");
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
  const inbox = get("report-inbox");
  const inboxList = get("report-inbox-list");
  const inboxMore = get("report-inbox-more");
  const reportSaved = get("fault-saved");
  const reportFile = get("fault-file");
  const native = window.chrome?.webview;
  const reportTime = new Intl.DateTimeFormat("fa-IR", { dateStyle: "medium", timeStyle: "short" });
  function reportDate(value) {
    const date = typeof value === "string" ? Date.parse(value) : NaN;
    return Number.isFinite(date) ? reportTime.format(date) : "تاریخ نامشخص";
  }
  let current = null;
  let busy = false;
  let refreshing = false;
  let nextBefore = null;
  let openingFromInbox = false;
  let backTo = null;
  let skippedAlert = null;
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

  async function reportRequest(path, payload) {
    const response = await fetch(`/api/reports/${path}`, payload ? {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    } : { cache: "no-store" });
    if (response.status === 204) return;
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(data.error || "ارتباط با بخش گزارش‌ها برقرار نشد.");
    return data;
  }

  function openFault(info, previous = null) {
    if (document.querySelector("dialog[open]")) return;
    current = info;
    backTo = previous;
    const { id, revision, report, message, guidance, online, destination, unavailable } = info;
    const manual = report.code === "manual_report";
    get("fault-title").textContent = info.microphone ? "وضعیت میکروفون" :
      manual ? "گزارش فنی آوانویس" : "گزارش خطای آوانویس";
    get("fault-message").textContent = message;
    get("fault-time").textContent = reportDate(report.at);
    get("fault-time").hidden = false;
    get("fault-guidance").textContent = guidance;
    get("fault-guidance").hidden = !guidance;
    const scope = "گزارش شامل خطاهای ثبت‌شده، مشخصات فنی و فعالیت‌های اخیر است. فایل صوتی، نام فایل و متن تبدیل درج نمی‌شوند.";
    get("fault-consent").textContent = online ? `گزارش پس از تأیید شما به ${destination} ارسال می‌شود. ${scope}` : `${scope} ${unavailable}`;
    get("fault-summary").textContent = `مشاهدهٔ گزارش و خطاها (${(report.errors?.length ?? 0).toLocaleString("fa-IR")})`;
    get("fault-preview").textContent = JSON.stringify(report, null, 2);
    get("fault-preview").parentElement.open = false;
    get("fault-feedback").textContent = "";
    reportFile.href = `/api/reports/${id}/download?revision=${revision}`;
    reportSaved.hidden = true;
    reportSend.hidden = !online;
    openSupport(dialog);
    if (online) reportRequest(id, { action: "offered", revision }).catch(() => {});
  }

  // An automatic modal must never cover the microphone controls. Capture may
  // start while either request is in flight. Leave the alert pending until idle.
  function canOfferReport() {
    return !busy && !document.hidden && !window.avaLive?.active && !document.querySelector("dialog[open]");
  }

  async function refreshReport() {
    if (refreshing || !canOfferReport()) return;
    refreshing = true;
    try {
      const info = await reportRequest("pending?alert=1");
      if (!info.alert || info.alert === skippedAlert || !canOfferReport()) return;
      const fault = await reportRequest(info.alert);
      if (!canOfferReport()) return;
      if (fault.online) openFault(fault);
      else if (fault.oversized) skippedAlert = info.alert;
    } catch { /* The next poll can reconnect after an engine restart. */ }
    finally { refreshing = false; }
  }

  async function loadInbox(before = null) {
    inboxMore.disabled = true;
    try {
      const page = await reportRequest(before ? `pending?before=${before}` : "pending");
      if (!inbox.open) return;
      if (!before) inboxList.replaceChildren();
      get("report-inbox-status").textContent = page.count
        ? `${page.count.toLocaleString("fa-IR")} گزارش در انتظار. موارد پس از ارسال یا ذخیرهٔ موفق از این فهرست خارج می‌شوند.`
        : "گزارشی در انتظار نیست.";
      for (const item of page.items) {
        const row = document.createElement("li");
        const button = document.createElement("button");
        button.className = "text-button";
        const title = item.microphone ? "وضعیت میکروفون" : item.code === "manual_report" ? "گزارش فنی" : "خطای برنامه";
        button.textContent = `${title} · ${reportDate(item.at)}`;
        button.onclick = async () => {
          if (busy) return;
          busy = button.disabled = true;
          try {
            const info = await reportRequest(item.id);
            if (!inbox.open) return;
            openingFromInbox = true;
            inbox.close();
            openFault(info, inbox);
          } catch (error) {
            get("report-inbox-status").textContent = error.message;
          } finally {
            busy = button.disabled = false;
          }
        };
        row.append(button);
        inboxList.append(row);
      }
      nextBefore = page.next_before;
      inboxMore.hidden = !nextBefore;
    } catch (error) {
      get("report-inbox-status").textContent = error.message;
    } finally { inboxMore.disabled = false; }
  }

  function openInbox() {
    inboxList.replaceChildren();
    inboxMore.hidden = true;
    get("report-inbox-status").textContent = "در حال خواندن گزارش‌ها…";
    inbox.showModal();
    loadInbox();
  }

  inboxMore.onclick = () => loadInbox(nextBefore);
  inbox.addEventListener("close", () => {
    if (openingFromInbox) {
      openingFromInbox = false;
      return;
    }
    if (!document.querySelector("dialog[open]")) {
      drawer.showModal();
      openReport.focus();
    }
  });
  openReport.onclick = () => {
    if (busy) return;
    drawer.close();
    openInbox();
  };

  document.querySelectorAll("[data-transfer-report]").forEach((button) => {
    button.addEventListener("click", () => manualReport.click());
  });
  manualReport.onclick = async () => {
    if (busy) return;
    busy = manualReport.disabled = true;
    supportFeedback.textContent = "در حال آماده‌سازی گزارش…";
    try {
      const info = await reportRequest("manual", {});
      supportFeedback.textContent = "";
      if (drawer.open) drawer.close();
      openFault(info, drawer);
    } catch (error) {
      supportFeedback.textContent = error instanceof TypeError ? "ارتباط با برنامه برقرار نشد." : error.message;
        window.openSettingsSection("support");
        supportFeedback.scrollIntoView({ block: "nearest" });
    } finally {
      busy = manualReport.disabled = false;
    }
  };

  async function decide(action, snapshot) {
    if (!snapshot) return;
    const { id, revision } = snapshot;
    const inDialog = () => dialog.open && current?.id === id && current.revision === revision;
    if (action === "send") busy = reportSend.disabled = true;
    try {
      await reportRequest(id, { action, confirmed: true, revision });
      if (inDialog()) {
        current = null;
        showSuccess(dialog, action === "send" ? "گزارش فنی با موفقیت ارسال شد." : "فایل گزارش ذخیره شد.");
      } else if (inbox.open) loadInbox();
    } catch (error) {
      if (inDialog()) get("fault-feedback").textContent = error.message;
    } finally {
      if (action === "send") busy = reportSend.disabled = false;
      refreshReport();
    }
  }

  reportSend.onclick = () => { if (!busy) decide("send", current); };
  reportFile.onclick = () => { reportSaved.hidden = false; };
  reportSaved.onclick = () => { if (!busy) decide("saved", current); };
  native?.addEventListener("message", (event) => {
    if (event.data?.action === "report-download-completed") decide("saved", event.data);
  });
  get("fault-later").onclick = () => { if (!busy) dialog.close(); };
  dialog.addEventListener("cancel", (event) => { if (busy) event.preventDefault(); });
  dialog.addEventListener("close", () => {
    current = null;
    if (backTo && !document.querySelector("dialog[open]")) {
      if (backTo === inbox) openInbox();
      else {
        drawer.showModal();
        manualReport.focus();
      }
    }
    backTo = null;
    refreshReport();
  });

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
  function recordClientFault(type) {
    reportRequest("client-fault", { type }).then(refreshReport).catch(() => {});
  }
  window.addEventListener("error", (event) => {
    if (event.target === window) recordClientFault("script");
    else if (event.target instanceof HTMLScriptElement || event.target instanceof HTMLLinkElement) recordClientFault("resource");
  }, true);
  window.addEventListener("unhandledrejection", () => recordClientFault("promise"));
  refreshReport();
  setInterval(refreshReport, 3500);
  document.addEventListener("visibilitychange", refreshReport);
})();
