(() => {
  const get = (id) => document.getElementById(id);
  const details = get("update-settings");
  const check = get("update-check");
  const install = get("update-install");
  const cancel = get("update-cancel");
  const pause = get("update-pause");
  const report = get("update-report");
  let failures = 0;
  const feedback = get("update-status");
  const notes = get("update-notes");
  const progress = get("update-progress");
  const native = window.chrome?.webview;
  const manualPackages = {
    macos: { button: "ذخیرهٔ فایل DMG", hint: "فایل DMG بررسی شد. پس از خروج از آوانویس، برنامه را در Applications جایگزین کنید." },
    linux: { button: "ذخیرهٔ فایل DEB", hint: "فایل DEB بررسی شد. پس از خروج از آوانویس، بسته را با مدیر بستهٔ اوبونتو نصب کنید." },
  };
  const manual = manualPackages[details.dataset.platform];
  const toast = get("update-toast");
  const showUpdate = get("update-toast-open");
  const digits = new Intl.NumberFormat("fa-IR", { maximumFractionDigits: 0 });
  let state = "idle";
  let promptWhenReady = false;
  let prompting = false;
  let timer;
  let startupChecked = false;
  let requestNumber = 0;

  async function confirmInstall() {
    if (prompting) return;
    prompting = true;
    install.disabled = true;
    const message = "نسخهٔ جدید دانلود و بررسی شد. نصب همین حالا شروع شود؟ آوانویس در زمان نصب بسته می‌شود. نصب ممکن است چند دقیقه طول بکشد. تا بازشدن خودکار نسخهٔ جدید صبر کنید و روی آیکون آوانویس کلیک نکنید.";
    try {
      if (await window.confirmAction(message, "شروع نصب")) {
        await window.saveAvaWorkspace?.();
        await refresh("install");
      }
    } catch (error) {
      feedback.textContent = error.message || "ویرایش‌ها ذخیره نشدند. نصب آغاز نشد.";
    } finally {
      install.disabled = false;
      prompting = false;
    }
  }

  async function request(action) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const response = await fetch("/api/update", {
        method: action ? "POST" : "GET",
        cache: "no-store", signal: controller.signal,
        headers: { "Content-Type": "application/json" },
        body: action ? JSON.stringify({ action, confirmed: action === "download" || action === "install" }) : undefined,
      });
      const data = await response.json();
      if (!response.ok || !data.state) throw new Error(data.error || "به‌روزرسانی در دسترس نیست.");
      return data;
    } finally { clearTimeout(timer); }
  }

  async function refresh(action, automatic = false) {
    const number = ++requestNumber;
    clearTimeout(timer);
    timer = undefined;
    try {
      const data = await request(action);
      if (number !== requestNumber) return;
      failures = 0;
      state = data.state;
      const downloading = state === "downloading";
      const busy = downloading || state === "checking" || state === "installing";
      check.disabled = busy;
      const resumable = state === "paused" || (state === "error" && data.received > 0);
      pause.hidden = !downloading;
      report.hidden = state !== "error";
      cancel.hidden = progress.hidden = !downloading && !resumable;
      pause.disabled = cancel.disabled = Boolean(data.stopping);
      progress.value = data.size ? data.received / data.size * 100 : 0;
      get("update-current").textContent = `نسخهٔ نصب‌شده ${data.current}`;
      notes.hidden = !data.notes;
      notes.textContent = data.notes || "";
      install.hidden = !data.version || busy || !(native || manual);
      install.disabled = false;
      install.textContent = state === "ready" ?
        (manual?.button || "نصب و بازکردن دوبارهٔ آوانویس") : resumable ? "ادامهٔ دانلود" : "دریافت نسخهٔ جدید";
      feedback.textContent = ({
        checking: data.message || "در حال بررسی انتشارهای گیت‌هاب…",
        available: `نسخهٔ ${data.version} موجود است. حجم دریافت ${digits.format(data.size / 1048576)} مگابایت است.`,
        downloading: data.message || `در حال دریافت نصب‌کننده · ${digits.format(progress.value)}٪`,
        ready: `نسخهٔ ${data.version} آماده است. ` + (manual?.hint || "نصب‌کننده بررسی شد. هر زمان آماده بودید، نصب را شروع کنید."),
        installing: "آوانویس بسته می‌شود و پس از نصب دوباره باز خواهد شد.",
      })[state] || data.message || data.result || "";
      if (state === "error" && !/بعداً|دوباره تلاش کنید/.test(feedback.textContent)) {
        feedback.textContent += " اگر مشکل ادامه داشت، بعداً تلاش کنید یا گزارش فنی بفرستید.";
      }
      if (data.version && !native && !manual && !busy) feedback.textContent += " نصب را از پنجرهٔ دسکتاپ آوانویس انجام دهید.";
      if (automatic && !startupChecked && !busy && state === "idle") {
        startupChecked = true;
        await refresh("check", true);
        return;
      }
      if (automatic && (state === "available" || state === "ready") && data.version) {
        showUpdate.textContent = state === "ready"
          ? `فایل نصب آوانویس ${data.version} آماده است`
          : `نسخهٔ ${data.version} آوانویس در دسترس است`;
        toast.hidden = false;
      }
      if (state === "ready" && promptWhenReady) {
        promptWhenReady = false;
        await confirmInstall();
      } else if (state === "installing") {
        native?.postMessage("close-avanevis");
      } else if (busy) {
        timer = setTimeout(() => refresh(undefined, automatic), 850);
      } else {
        promptWhenReady = false;
      }
    } catch (error) {
      if (number !== requestNumber) return;
      promptWhenReady = false;
      check.disabled = install.disabled = cancel.disabled = pause.disabled = false;
      feedback.textContent = "وضعیت به‌روزرسانی دریافت نشد. " + (error instanceof TypeError ? "اتصال به برنامه را بررسی کنید." : error.message);
      if (++failures <= 3) timer = setTimeout(() => refresh(), failures * 1500);
      else {
        pause.hidden = cancel.hidden = install.hidden = true;
        report.hidden = false;
        feedback.textContent += " بعداً دوباره بررسی کنید یا گزارش فنی بفرستید.";
      }
    }
  }

  showUpdate.onclick = () => {
    toast.hidden = true;
    window.openSettingsSection("update");
    (install.hidden ? check : install).focus();
  };
  get("update-toast-close").onclick = () => { toast.hidden = true; };
  details.addEventListener("toggle", () => { if (details.open && !timer) refresh(); });
  check.onclick = () => { check.disabled = true; refresh("check"); };
  pause.onclick = () => { pause.disabled = true; promptWhenReady = false; refresh("pause"); };
  cancel.onclick = async () => {
    promptWhenReady = false;
    if (await window.confirmAction("دریافت نسخهٔ جدید لغو و بخش دانلودشده پاک شود؟", "لغو دریافت")) {
      cancel.disabled = true;
      refresh("cancel");
    }
  };
  install.onclick = () => {
    toast.hidden = true;
    if (state === "ready") {
      if (manual) window.location.assign("/api/update/download");
      else confirmInstall();
      return;
    }
    install.disabled = true;
    promptWhenReady = !manual;
    refresh("download");
  };
  if (native || manual) {
    const whatsNew = get("whats-new");
    if (whatsNew) {
      whatsNew.addEventListener("close", () => {
        fetch("/api/update", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ action: "acknowledge-changes", version: whatsNew.dataset.version }),
          keepalive: true,
        }).catch(() => {});
      }, { once: true });
      whatsNew.showModal();
    }
    refresh(undefined, true);
  }
})();
