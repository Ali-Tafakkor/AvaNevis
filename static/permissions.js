(() => {
  const dialog = document.getElementById("permissions-dialog");
  if (!dialog) return;
  const status = document.getElementById("permissions-status");
  const probe = document.getElementById("permissions-probe");
  const done = document.getElementById("permissions-done");
  const later = document.getElementById("permissions-later");
  let state = dialog.dataset.microphone || "unknown";
  let probing = false;
  let saving = false;

  window.microphoneGuidance = (error) => {
    if (error?.name === "NotFoundError") return "میکروفونی پیدا نشد. اتصال ورودی صدا را بررسی کنید.";
    if (error?.name === "NotReadableError") return "میکروفون مشغول است یا سیستم به آن دسترسی ندارد. برنامهٔ دیگری را که از آن استفاده می‌کند ببندید و دوباره بررسی کنید.";
    if (error?.message === "Timeout") return "زمان بررسی تمام شد. درخواست مجوز را پاسخ دهید و دوباره بررسی کنید.";
    if (error?.message === "Unavailable") return "این پنجره از ضبط پشتیبانی نمی‌کند. مرورگر را به‌روز کنید.";
    if (dialog.dataset.platform === "macos") return "در System Settings › Privacy & Security › Microphone به مرورگری که آوانویس را باز کرده اجازه دهید. مجوز میکروفون این صفحه را هم در مرورگر فعال کنید و دوباره بررسی کنید.";
    if (dialog.dataset.platform === "linux") return "ورودی صدا در تنظیمات سیستم و اجازهٔ میکروفون این صفحه در مرورگر را بررسی کنید.";
    return "در تنظیمات حریم خصوصی ویندوز، دسترسی میکروفون برای برنامه‌های دسکتاپ را فعال و دوباره بررسی کنید.";
  };

  function display() {
    status.textContent = state === "granted" ? "میکروفون: آخرین بررسی موفق بود؛ در صورت تغییر مجوز سیستم ممکن است دوباره نیاز به بررسی باشد." :
      state === "denied" ? window.microphoneGuidance() :
      "میکروفون: هنوز بررسی نشده است. در صورت نیاز می‌توانید همین حالا اجازه دهید.";
  }
  async function save(reviewed) {
    const response = await fetch("/api/permissions", {method: "PUT", headers: {"Content-Type": "application/json"}, body: JSON.stringify({microphone: state, reviewed})});
    if (!response.ok) throw new Error("ثبت وضعیت دسترسی انجام نشد.");
    const data = await response.json();
    dialog.dataset.reviewed = data.version || "";
    dialog.dataset.microphone = data.microphone;
  }
  function show() {
    if (!dialog.open) { display(); dialog.showModal(); }
  }
  function setDisabled(value) { probe.disabled = done.disabled = later.disabled = value; }
  probe.addEventListener("click", async () => {
    if (probing || saving) return;
    probing = true;
    setDisabled(true);
    status.textContent = "در حال بررسی میکروفون؛ درخواست سیستم را تأیید کنید.";
    let timer;
    let expired = false, hint = "";
    try {
      if (!navigator.mediaDevices?.getUserMedia) throw new Error("Unavailable");
      const request = navigator.mediaDevices.getUserMedia({audio: true}).then(stream => {
        // Even a late permission response must never leave the microphone running.
        stream.getTracks().forEach(track => track.stop());
        if (expired) throw new Error("Expired");
      });
      await Promise.race([request, new Promise((_, reject) => {
        timer = setTimeout(() => { expired = true; reject(new Error("Timeout")); }, 20000);
      })]);
      state = "granted";
    } catch (error) {
      state = ["NotAllowedError", "SecurityError"].includes(error?.name) ? "denied" : "unknown";
      hint = window.microphoneGuidance(error);
      const reason = state === "denied" ? "permission_denied" : error?.name === "NotReadableError" ?
        "device_busy" : error?.name === "NotFoundError" ? "device_missing" : "capture_error";
      fetch("/api/live/diagnostics", {method: "POST", headers: {"Content-Type": "application/json"},
        body: JSON.stringify({event: "failed", phase: "permission", error: reason})}).catch(() => {});
    } finally {
      clearTimeout(timer);
      probing = false;
      try { await save(false); display(); if (hint) status.textContent = hint; }
      catch { status.textContent = "وضعیت بررسی ذخیره نشد؛ دوباره تلاش کنید."; }
      setDisabled(false);
    }
  });
  async function finish() {
    if (probing || saving) return;
    saving = true;
    setDisabled(true);
    try { await save(true); dialog.close(); }
    catch { status.textContent = "ثبت بررسی انجام نشد. دوباره تلاش کنید."; }
    finally { saving = false; setDisabled(false); }
  }
  done.addEventListener("click", finish);
  later.addEventListener("click", finish);
  dialog.addEventListener("cancel", event => { event.preventDefault(); finish(); });
  document.getElementById("open-permissions")?.addEventListener("click", show);
  if (dialog.dataset.reviewed !== dialog.dataset.version) {
    const changes = document.getElementById("whats-new");
    // Let the release-notes dialog finish before asking for access.
    if (changes?.open) changes.addEventListener("close", show, {once: true});
    else show();
  }
})();
