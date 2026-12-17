(() => {
  const get = (id) => document.getElementById(id);
  const details = get("update-settings");
  const check = get("update-check");
  const install = get("update-install");
  const cancel = get("update-cancel");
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
      if (await window.confirmAction(message, "شروع نصب")) await refresh("install");
    } finally {
      install.disabled = false;
      prompting = false;
    }
  }

  async function request(action) {
    const response = await fetch("/api/update", {
      method: action ? "POST" : "GET",
      cache: "no-store",
      headers: { "Content-Type": "application/json" },
      body: action ? JSON.stringify({ action, confirmed: action === "download" || action === "install" }) : undefined,
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(data.error || "به‌روزرسانی در دسترس نیست.");
    return data;
  }

  async function refresh(action, automatic = false) {
    const number = ++requestNumber;
    clearTimeout(timer);
    timer = undefined;
    try {
      const data = await request(action);
      if (number !== requestNumber) return;
      state = data.state;
      const downloading = state === "downloading";
      const busy = downloading || state === "checking" || state === "installing";
      check.disabled = busy;
      cancel.hidden = !downloading;
      cancel.disabled = false;
      progress.hidden = !downloading;
      progress.value = data.size ? data.received / data.size * 100 : 0;
      get("update-current").textContent = `نسخهٔ نصب‌شده ${data.current}`;
      notes.hidden = !data.notes;
      notes.textContent = data.notes || "";
      install.hidden = !data.version || busy || !(native || manual);
      install.disabled = false;
      install.textContent = state === "ready" ?
        (manual?.button || "نصب و بازکردن دوبارهٔ آوانویس") : "دریافت نسخهٔ جدید";
      feedback.textContent = ({
        checking: "در حال بررسی انتشارهای گیت‌هاب…",
        available: `نسخهٔ ${data.version} موجود است. حجم دریافت ${digits.format(data.size / 1048576)} مگابایت است.`,
        downloading: `در حال دریافت نصب‌کننده · ${digits.format(progress.value)}٪`,
        ready: manual?.hint || "نصب‌کننده دریافت و بررسی شد. هر زمان آماده بودید، نصب را شروع کنید.",
        installing: "آوانویس بسته می‌شود و پس از نصب دوباره باز خواهد شد.",
      })[state] || data.message || data.result || "";
      if (data.version && !native && !manual && !busy) feedback.textContent += " نصب را از پنجرهٔ دسکتاپ آوانویس انجام دهید.";
      if (automatic && !startupChecked && !busy && state !== "ready") {
        startupChecked = true;
        await refresh("check", true);
        return;
      }
      if (automatic && state === "available" && data.version) {
        showUpdate.textContent = `نسخهٔ ${data.version} آوانویس در دسترس است`;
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
      check.disabled = install.disabled = cancel.disabled = false;
      feedback.textContent = error.message;
    }
  }

  showUpdate.onclick = () => {
    const drawer = get("models");
    toast.hidden = true;
    if (!drawer.open) drawer.showModal();
    details.open = true;
    details.scrollIntoView({ block: "nearest" });
    (install.hidden ? check : install).focus();
  };
  get("update-toast-close").onclick = () => { toast.hidden = true; };
  details.addEventListener("toggle", () => { if (details.open && !timer) refresh(); });
  check.onclick = () => { check.disabled = true; refresh("check"); };
  cancel.onclick = () => { cancel.disabled = true; promptWhenReady = false; refresh("cancel"); };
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
