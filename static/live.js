(() => {
  const get = (id) => document.getElementById(id);
  const liveModel = get("live-model");
  const fileModel = get("model");
  const directModel = get("direct-model");
  const open = get("open-live");
  const card = get("live-card");
  const chooseModel = get("live-model-control");
  const modelNext = get("live-model-next");
  const liveLanguage = get("live-language");
  const chooseDevice = get("live-device-controls");
  const pilot = card.dataset.goyaLive === "true";
  const goya = "tinyasr-en-fa";
  const status = get("live-status");
  const signal = get("live-signal");
  const device = get("live-device");
  const start = get("live-start");
  const pause = get("live-pause");
  const finish = get("live-finish");
  const cancel = get("live-cancel");
  const close = get("live-close");
  const text = get("live-text");
  const confirmed = get("live-confirmed");
  const preview = get("live-preview-text");
  const meter = get("live-meter");
  const engine = get("live-engine");
  const digits = new Intl.NumberFormat("fa-IR", { useGrouping: false });
  const seconds = new Intl.NumberFormat("fa-IR", { minimumIntegerDigits: 2 });
  const engines = {
    cpu: "پردازش با CPU",
    cpu_fallback: "ادامه با CPU",
    cuda: "پردازش با کمک GPU",
    direct3d: "پردازش با کمک GPU",
  };
  let capture = null;
  let selecting = false;
  const native = window.chrome?.webview;
  const directButton = get("open-direct-typing");
  const directPreview = get("direct-live-preview");
  let initializing = null;
  let leaving = false;

  function publishCapture(session, state) {
    if (!session.direct && native) native.postMessage({ action: "desktop-live", state });
  }

  // Exit waits for a terminal server result, including the final audio packet.
  // Hiding the window never enters this path or requests microphone access.
  window.avaLive = {
    get active() { return Boolean(capture || initializing); },
    async finishForExit() {
      leaving = true;
      if (initializing) initializing.controller.abort();
      const session = capture;
      if (!session) return;
      const completed = new Promise(resolve => { session.exitFinished = resolve; });
      if (session.mode !== "finishing") void stopCapture(session);
      try {
        const ok = await withDeadline(completed, 90000, "ذخیرهٔ ضبط هنوز تأیید نشده است. پس از پایان پردازش دوباره تلاش کنید.");
        if (!ok) throw new Error("ذخیرهٔ کامل ضبط تأیید نشد. پیش از خروج، نتیجه را در تاریخچه بررسی کنید.");
      } finally {
        delete session.exitFinished;
      }
    },
    resume() { leaving = false; },
  };

  const bars = Array.from({ length: 40 }, () => meter.appendChild(document.createElement("i")));

  function goyaLanguages() {
    const source = fileModel.querySelector(`option[value="${goya}"]`);
    return JSON.parse(source?.dataset.goyaLanguages || "{}");
  }

  function syncButton() {
    const available = [];
    for (const option of liveModel.options) {
      if (!option.value) continue;
      const fileOption = fileModel.querySelector(`option[value="${option.value}"]`);
      // Gooya remains selectable for file downloads even before the first
      // language is installed. Live capture needs a usable language now.
      option.disabled = option.value === goya
        ? !Object.values(goyaLanguages()).some(Boolean)
        : !fileOption || fileOption.disabled;
      if (!option.disabled) available.push(option);
    }
    if (liveModel.selectedOptions[0]?.disabled && liveModel.value) {
      liveModel.value = pilot ? "" : available[0]?.value || "";
      if (pilot) chooseDevice.hidden = true;
    }
    if (!pilot) {
      if (!liveModel.value) liveModel.value = available[0]?.value || "";
      chooseModel.hidden = Boolean(capture) || available.length < 2;
    } else {
      syncLanguage();
      modelNext.disabled = selecting || !liveModel.value;
    }
    for (const option of directModel?.options || []) {
      const source = available.find(item => item.value === option.value);
      option.disabled = !source || modelLanguageUnavailable(source);
    }
    open.disabled = !available.length;
    get("live-model-hint").hidden = !open.disabled;
  }

  function syncLanguage() {
    const show = liveModel.value === goya;
    get("live-language-control").hidden = !show;
    if (!show) return;
    const languages = goyaLanguages();
    for (const option of liveLanguage.options) option.disabled = !languages[option.value];
    if (liveLanguage.selectedOptions[0]?.disabled || !liveLanguage.value) {
      liveLanguage.value = [...liveLanguage.options].find(option => !option.disabled)?.value || "";
    }
  }

  window.addEventListener("models-changed", syncButton);
  new MutationObserver(syncButton).observe(fileModel, { subtree: true, attributeFilter: ["disabled", "data-goya-languages"] });
  syncButton();

  async function request(path, options = {}) {
    // Not all browsers exposing AudioWorklet implement AbortSignal.timeout.
    // Bound the entire request, including its response body.
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 8000);
    try {
      const response = await fetch(`/api/live${path}`, { cache: "no-store", ...options, signal: controller.signal });
      if (!response.ok) {
        const data = await response.json().catch(() => ({}));
        const error = new Error(data.error || "ارتباط با بخش ضبط آوانویس برقرار نشد.");
        error.status = response.status;
        throw error;
      }
      return response.status === 204 ? null : await response.json();
    } finally {
      clearTimeout(timer);
    }
  }

  function recordDiagnostic(event, phase, error, httpStatus) {
    fetch("/api/live/diagnostics", {
      method: "POST", headers: { "Content-Type": "application/json" }, keepalive: true,
      body: JSON.stringify({ event, phase, error, http_status: httpStatus }),
    }).catch(() => {});
  }

  function microphoneReason(error) {
    if (["NotAllowedError", "SecurityError"].includes(error.name)) return "permission_denied";
    if (["NotFoundError", "OverconstrainedError"].includes(error.name)) return "device_missing";
    if (error.name === "NotReadableError") return "device_busy";
    return "capture_error";
  }

  const platform = get("permissions-dialog")?.dataset.platform;
  function microphoneError(error = {}) {
    if (error.name === "NotAllowedError" || error.name === "SecurityError") return window.microphoneGuidance?.(error) || "مجوز میکروفون را در سیستم و مرورگر بررسی کنید و دوباره تلاش کنید.";
    if (error.name === "NotFoundError" || error.name === "OverconstrainedError") return "میکروفون پیدا نشد. اتصال آن را بررسی کنید و دوباره انتخاب کنید.";
    if (error.name === "NotReadableError") return "میکروفون در دسترس نیست. آن را از برنامهٔ دیگر آزاد کنید یا میکروفون دیگری انتخاب کنید.";
    return error.message || "راه‌اندازی میکروفون ممکن نشد.";
  }

  async function withDeadline(operation, ms, message) {
    let timer;
    try {
      return await Promise.race([operation, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(message)), ms);
      })]);
    } finally { clearTimeout(timer); }
  }

  async function listMicrophones() {
    const media = navigator.mediaDevices;
    let probe, expired = false;
    chooseDevice.hidden = true;
    selecting = true;
    liveModel.disabled = true;
    if (modelNext) modelNext.disabled = true;
    close.disabled = true;
    status.textContent = "در انتظار اجازهٔ دسترسی به میکروفون…";
    try {
      if (!media?.getUserMedia) {
        recordDiagnostic("failed", "permission", "unsupported");
        status.textContent = "دسترسی میکروفون در این پنجره در دسترس نیست.";
        return;
      }
      probe = await withDeadline(media.getUserMedia({ audio: true }).then(stream => {
        if (expired) stream.getTracks().forEach(track => track.stop());
        return stream;
      }), 20000, "پاسخ درخواست میکروفون نرسید. مجوز را بررسی کنید و دوباره تلاش کنید.");
      const devices = await withDeadline(Promise.resolve().then(() => media.enumerateDevices()),
        5000, "فهرست میکروفون‌ها در دسترس نیست.").catch(() => []);
      const inputs = devices.filter((item) => item.kind === "audioinput" && item.deviceId);
      if (!inputs.length && probe.getAudioTracks().some(track => track.readyState !== "ended")) {
        inputs.push({ deviceId: "avanevis-default", label: "میکروفون پیش‌فرض سیستم" });
      }
      const preferred = device.value;
      device.replaceChildren(...inputs.map((input, index) => new Option(input.label || `میکروفون ${digits.format(index + 1)}`, input.deviceId)));
      if (!inputs.length) {
        recordDiagnostic("failed", "permission", "device_missing");
        status.textContent = "میکروفونی برای انتخاب پیدا نشد.";
        return;
      }
      recordDiagnostic("ready", "permission");
      if (inputs.some((input) => input.deviceId === preferred)) device.value = preferred;
      chooseDevice.hidden = false;
      status.textContent = "میکروفون موردنظر را انتخاب کنید و «شروع ضبط» را بزنید.";
      device.focus();
    } catch (error) {
      recordDiagnostic("failed", "permission", microphoneReason(error));
      status.textContent = microphoneError(error);
    } finally {
      expired = true;
      probe?.getTracks().forEach((track) => track.stop());
      selecting = close.disabled = false;
      liveModel.disabled = false;
      syncButton();
    }
  }

  function watchMicrophone(session, selected) {
    const media = navigator.mediaDevices;
    const tracks = session.stream.getAudioTracks();
    const current = () => capture === session && session.mode !== "finishing";
    function disconnected() {
      if (!current()) return;
      for (const track of tracks) track.enabled = false;
      recordDiagnostic("interrupted", "capture", "device_missing");
      session.notice = "میکروفون قطع شد. بخش دریافت‌شده ذخیره می‌شود.";
      void stopCapture(session);
    }

    // Audio services can reroute a live track when its hardware disappears.
    // A user who picked a particular source did not request the fallback.
    const specific = selected && !["default", "communications", "avanevis-default"].includes(selected);
    let revision = 0;
    async function checkSelected() {
      if (!current()) return;
      const request = ++revision;
      let devices;
      try { devices = await media.enumerateDevices(); }
      catch { return; }
      if (request !== revision || !current()) return;
      const inputs = devices.filter(item => item.kind === "audioinput");
      // Some engines withhold the list from hidden documents until they regain focus.
      if (!inputs.length && document.hidden) return;
      if (inputs.every(item => item.deviceId && item.deviceId !== selected)) disconnected();
    }
    for (const track of tracks) track.addEventListener("ended", disconnected);
    const watchList = specific && media?.addEventListener && media?.enumerateDevices;
    if (watchList) {
      media.addEventListener("devicechange", checkSelected);
      document.addEventListener("visibilitychange", checkSelected);
    }
    session.unwatch = () => {
      ++revision;
      for (const track of tracks) track.removeEventListener("ended", disconnected);
      if (watchList) {
        media.removeEventListener("devicechange", checkSelected);
        document.removeEventListener("visibilitychange", checkSelected);
      }
    };
  }

  function releaseAudio(session) {
    session.unwatch?.();
    session.unwatch = null;
    cancelAnimationFrame(session.frame);
    session.stream?.getTracks().forEach((track) => track.stop());
    if (session.context && session.context.state !== "closed") session.context.close().catch(() => {});
    animateCapture(session, false);
    meter.classList.remove("has-signal");
    for (const bar of bars) bar.style.transform = "scaleY(.12)";
  }

  function animateCapture(session, active) {
    document.body.classList.toggle("is-live-transcribing", active);
    document.body.classList.toggle("is-shenava-live-transcribing", active && session.model === "shenava-koochik");
  }

  function showMeter(session) {
    const samples = new Float32Array(session.analyser.fftSize);
    const levels = Array(bars.length).fill(.12);
    let latestPaint = 0;
    let lastSignal = 0;
    function draw(now) {
      if (capture !== session || session.mode !== "recording") return;
      if (now - latestPaint >= 42) {
        latestPaint = now;
        session.analyser.getFloatTimeDomainData(samples);
        let power = 0;
        for (const value of samples) power += value * value;
        const level = Math.sqrt(power / samples.length);
        if (level >= .008) lastSignal = now;
        levels.push(Math.min(1, .12 + Math.sqrt(level) * 2.6));
        levels.shift();
        bars.forEach((bar, index) => { bar.style.transform = `scaleY(${levels[index]})`; });
        const active = lastSignal > 0 && now - lastSignal < 360;
        meter.classList.toggle("has-signal", active);
        const label = active ? "صدا دریافت می‌شود" : "میکروفون روشن است · در انتظار صدا";
        if (signal.textContent !== label) signal.textContent = label;
      }
      session.frame = requestAnimationFrame(draw);
    }
    session.frame = requestAnimationFrame(draw);
  }

  function flush(session, command) {
    return new Promise((resolve) => {
      let timer;
      const id = session.flushId = (session.flushId || 0) + 1;
      const pending = session.flushes ||= new Map();
      function settle(ok) {
        clearTimeout(timer);
        pending.delete(id);
        resolve(ok);
      }
      pending.set(id, settle);
      timer = setTimeout(() => settle(false), 1500);
      // A detached AudioWorklet port can throw synchronously (for example
      // after a device is disconnected). Finish with the packets already sent.
      try { session.node.port.postMessage({ command, id }); }
      catch { settle(false); }
    });
  }

  async function sendPacket(session, index, packet) {
    let connectionFailures = 0;
    for (let attempt = 0; attempt < 30 && capture === session && !session.discard; attempt += 1) {
      try {
        await request(`/${session.id}/chunks/${index}`, {
          method: "PUT", headers: { "Content-Type": "application/octet-stream" }, body: packet,
        });
        return;
      } catch (error) {
        if (!error.status) connectionFailures += 1;
        if ((error.status && error.status !== 429) || attempt === 29 || connectionFailures >= 3) throw error;
        await new Promise((resolve) => setTimeout(resolve, 320));
      }
    }
  }

  function queuePacket(session, packet) {
    if (session.discard || session.sendError) return;
    if (session.queued >= 9) {
      recordDiagnostic("interrupted", "stream", "slow_operation");
      session.notice = "پردازش از سرعت ضبط عقب افتاد. صدا و متن دریافت‌شده تا اینجا ذخیره می‌شوند.";
      stopCapture(session);
      return;
    }
    const index = session.next++;
    session.queued += 1;
    session.sending = session.sending.then(async () => {
      if (!session.sendError && !session.discard) await sendPacket(session, index, packet);
    }).catch((error) => {
      recordDiagnostic("failed", "stream", error.status ? "http_status" : "network", error.status);
      session.sendError = error.message;
      session.notice = [413, 507].includes(error.status) ? error.message : "دریافت صدا کامل نشد. بخش دریافت‌شده ذخیره می‌شود.";
      stopCapture(session);
    }).finally(() => { session.queued -= 1; });
  }

  function complete(session, state, message, saved = false, pendingTitle = null) {
    if (capture !== session) return;
    capture = null;
    clearTimeout(session.poll);
    releaseAudio(session);
    get("live-recording").hidden = true;
    chooseDevice.hidden = false;
    if (pilot) chooseModel.hidden = false;
    close.disabled = start.disabled = false;
    syncButton();
    preview.textContent = "";
    if (session.discard) {
      confirmed.textContent = "";
      text.hidden = true;
      status.textContent = "ضبط لغو شد.";
    } else {
      status.textContent = message || session.notice || (state === "completed"
        ? "صدا و متن در تاریخچه ذخیره شدند."
        : "ضبط پایان یافت.");
    }
    window.dispatchEvent(new Event("history-changed"));
    publishCapture(session, "idle");
    session.exitFinished?.(session.discard || (state === "completed" && saved && !session.sendError && !session.notice));
    if (session.direct) native.postMessage({ action: "direct-complete", run: session.direct,
      failed: state === "failed" || state === "interrupted" });
    else if (!leaving && !session.discard && saved && (state === "completed" || state === "interrupted")) {
      // Do not wait for a global system poll: another queue may own that poll.
      // On full exit the pending title stays on disk until the next launch.
      window.dispatchEvent(new CustomEvent("ava-live-result", {
        detail: { id: session.id, status: state, pending_title: pendingTitle,
          has_partial_text: state === "interrupted", notice: message || session.notice || "" },
      }));
    }
  }

  async function poll(session) {
    try {
      const data = await request(`/${session.id}?from=${session.parts}`);
      if (capture !== session) return;
      if (data.text.length && !session.discard) {
        const addition = (session.parts ? " " : "") + data.text.join(" ");
        confirmed.append(document.createTextNode(addition));
        if (session.direct) native.postMessage({ action: "direct-text", run: session.direct, text: addition });
      }
      session.parts += data.text.length;
      preview.textContent = !session.discard && data.preview ? (session.parts ? " " : "") + data.preview : "";
      if (session.direct && directPreview) {
        directPreview.textContent = confirmed.textContent + preview.textContent;
        directPreview.hidden = !directPreview.textContent;
      }
      text.hidden = !confirmed.textContent && !preview.textContent;
      const time = Math.floor(data.recorded_seconds);
      get("live-time").textContent = `${digits.format(Math.floor(time / 60))}:${seconds.format(time % 60)}`;
      if (session.model === goya) {
        engine.textContent = Object.hasOwn(engines, data.device) ? engines[data.device] : "";
        engine.hidden = !engine.textContent;
      }
      if (!["queued", "loading_model", "transcribing"].includes(data.status)) {
        complete(session, data.status, data.error, data.saved === true, data.pending_title);
        return;
      }
      session.failures = 0;
    } catch (error) {
      if (capture !== session) return;
      session.failures += 1;
      if (error.status === 404 || session.failures >= 3) {
        recordDiagnostic("interrupted", "stream", error.status ? "http_status" : "network", error.status);
        complete(session, "interrupted", "ارتباط با پردازشگر قطع شد. تاریخچه را برای بخش ذخیره‌شده بررسی کنید.");
        return;
      }
    }
    session.poll = setTimeout(() => poll(session), session.streaming ? 450 : 700);
  }

  async function stopCapture(session, discard = false) {
    if (!session || capture !== session || session.mode === "finishing") return;
    session.mode = "finishing";
    publishCapture(session, "finishing");
    session.discard = discard;
    pause.disabled = finish.disabled = cancel.disabled = true;
    status.textContent = discard ? "در حال لغو ضبط…" : "در حال تمام‌کردن ضبط و ذخیرهٔ نتیجه…";
    signal.textContent = "";
    animateCapture(session, false);
    let drained = true;
    if (session.direct) {
      native.postMessage({ action: "direct-finishing", run: session.direct });
      const pendingFlush = discard ? null : flush(session, "stop");
      session.stream.getTracks().forEach(track => track.stop());
      if (pendingFlush) drained = await pendingFlush;
    } else if (!discard) drained = await flush(session, "stop");
    if (!drained) {
      recordDiagnostic("interrupted", "stream", "capture_error");
      session.notice = "دریافت بخش پایانی صدا تأیید نشد. صدا و متن دریافت‌شده ذخیره می‌شوند.";
    }
    releaseAudio(session);
    if (!discard) await session.sending;
    for (let attempt = 0; attempt < 3 && capture === session; attempt += 1) {
      try {
        await request(`/${session.id}/${discard ? "cancel" : "finish"}`, { method: "POST" });
        return;
      } catch (error) {
        if (attempt === 2) {
          recordDiagnostic("failed", "finish", error.status ? "http_status" : "network", error.status);
          complete(session, "interrupted", error.message);
        }
      }
    }
  }

  open.onclick = () => {
    const opening = card.hidden;
    card.hidden = false;
    open.setAttribute("aria-expanded", "true");
    card.scrollIntoView({ block: "nearest" });
    if (!opening || selecting || capture || start.disabled) return;
    confirmed.textContent = preview.textContent = signal.textContent = "";
    text.hidden = engine.hidden = true;
    get("live-time").textContent = "۰:۰۰";
    if (pilot) {
      chooseModel.hidden = false;
      liveModel.value = "";
      chooseDevice.hidden = true;
      status.textContent = "برای شروع، مدل تبدیل در لحظه را انتخاب کنید.";
      syncButton();
      liveModel.focus();
    } else {
      listMicrophones();
    }
  };
  close.onclick = () => {
    card.hidden = true;
    open.setAttribute("aria-expanded", "false");
    open.focus();
  };
  if (pilot) {
    liveModel.onchange = () => {
      chooseDevice.hidden = true;
      status.textContent = "برای انتخاب میکروفون، با مدل انتخاب‌شده ادامه دهید.";
      syncButton();
    };
    modelNext.onclick = () => {
      if (!selecting && liveModel.value && !modelNext.disabled) listMicrophones();
    };
  }

  async function waitForModel(id) {
    const deadline = performance.now() + 90000;
    while (performance.now() < deadline) {
      const state = await request(`/${id}`);
      if (state.status === "transcribing") return;
      if (!["queued", "loading_model"].includes(state.status)) break;
      await new Promise(resolve => setTimeout(resolve, 250));
    }
    throw new Error("مدل برای ضبط آماده نشد. دوباره تلاش کنید.");
  }

  function beginAudio(preparation) {
    // Resume during the original click, before a local request can consume user activation.
    const Audio = window.AudioContext || window.webkitAudioContext;
    if (!Audio || !navigator.mediaDevices?.getUserMedia) throw new Error("این مرورگر از ضبط زنده پشتیبانی نمی‌کند.");
    try {
      preparation.context = platform === "macos" ? new Audio() : new Audio({ sampleRate: 16000 });
    } catch { preparation.context = new Audio(); }
    const context = preparation.context;
    if (!context.audioWorklet || !(context.sampleRate > 0)) throw new Error("برای ضبط، مرورگر را به‌روز کنید.");
    preparation.ready = withDeadline(Promise.all([context.resume(), context.audioWorklet.addModule("/static/live-processor.js")]),
      8000, "ضبط از این پنجره آغاز نشد. صفحه را فعال کنید و دوباره تلاش کنید.");
    // The local model may still be loading when the audio context rejects.
    preparation.ready.catch(() => {});
  }

  async function prepareAudio(preparation, bufferedStart) {
    async function openMicrophone() {
      const defaults = !preparation.input || preparation.input === "avanevis-default";
      const stream = await navigator.mediaDevices.getUserMedia({ audio: defaults ? { channelCount: 1 } :
        { deviceId: { exact: preparation.input }, channelCount: 1 } });
      if (preparation.controller.signal.aborted) stream.getTracks().forEach(track => track.stop());
      else preparation.stream = stream;
    }
    if (!bufferedStart) await preparation.ready;
    await withDeadline(Promise.all([preparation.ready, openMicrophone()]), 20000,
      "پاسخ میکروفون نرسید. مجوز مرورگر و سیستم را بررسی کنید و دوباره تلاش کنید.");
    if (!preparation.stream?.getAudioTracks().some(track => track.readyState !== "ended")) {
      throw new DOMException("Microphone unavailable", "NotFoundError");
    }
  }

  async function startCapture(direct = null) {
    if (leaving || capture || selecting || start.disabled || (!direct && (chooseDevice.hidden || !device.value))) return false;
    const option = direct ? [...liveModel.options].find(item => item.value === direct.model) : liveModel.selectedOptions[0];
    if (!option || option.disabled || (direct && modelLanguageUnavailable(option))) return false;
    const model = option.value;
    const label = option.textContent.trim();
    start.disabled = close.disabled = true;
    const previousModelControl = chooseModel.hidden;
    chooseModel.hidden = true;
    status.textContent = `در حال آماده‌سازی ${label}…`;
    const preparation = { run: direct?.run, input: direct ? "" : device.value, controller: new AbortController() };
    if (!direct) device.disabled = true;
    const abort = preparation.controller.signal;
    initializing = preparation;
    const interrupted = new Promise((_, reject) => abort.addEventListener("abort", () => reject(abort.reason), { once: true }));
    try {
      beginAudio(preparation);
      const job = request("", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ model, language: model === goya && !direct ? liveLanguage.value : "fa",
          ...(direct ? { direct_application: direct.application } : {}) }),
      }).then(prepared => {
        if (abort.aborted) request(`/${prepared.id}/cancel`, { method: "POST" }).catch(() => {});
        else preparation.id = prepared.id;
        return prepared;
      });
      const prepared = await Promise.race([job, interrupted]);
      const { id } = prepared;
      const packetSeconds = Number(prepared.packet_seconds ?? option.dataset.packetSeconds);
      const streaming = packetSeconds < 4;
      if (streaming && !prepared.buffered_start) await Promise.race([waitForModel(id), interrupted]);
      await Promise.race([prepareAudio(preparation, prepared.buffered_start), interrupted]);
      const { context, stream } = preparation;
      const node = new AudioWorkletNode(context, "avanevis-microphone", {
        processorOptions: { packetSeconds },
      });
      const analyser = context.createAnalyser();
      analyser.fftSize = 256;
      const session = { id, context, stream, node, analyser, model, streaming, label, direct: direct?.run, mode: "recording", next: 0, queued: 0, parts: 0,
        failures: 0, sending: Promise.resolve() };
      capture = session;
      publishCapture(session, "recording");
      node.port.onmessage = ({ data }) => {
        if (Number.isSafeInteger(data?.flushed)) {
          session.flushes?.get(data.flushed)?.(true);
        } else if (data === "flushed") {
          // A cached older processor cannot identify the command. Do not let
          // its late pause acknowledgement accidentally finish a stop.
          return;
        } else if (data instanceof ArrayBuffer && data.byteLength > 0 && data.byteLength % 2 === 0) {
          queuePacket(session, data);
        } else {
          recordDiagnostic("interrupted", "stream", "capture_error");
          session.notice = "دریافت صدا کامل نشد. بخش دریافت‌شده ذخیره می‌شود.";
          stopCapture(session);
        }
      };
      node.onprocessorerror = () => {
        if (capture !== session || session.mode === "finishing") return;
        recordDiagnostic("interrupted", "stream", "capture_error");
        session.notice = "پردازش میکروفون متوقف شد. بخش دریافت‌شده ذخیره می‌شود.";
        stopCapture(session);
      };
      watchMicrophone(session, preparation.input);
      context.createMediaStreamSource(stream).connect(analyser).connect(node).connect(context.destination);
      recordDiagnostic("ready", "capture");
      confirmed.textContent = preview.textContent = "";
      if (direct && directPreview) { directPreview.textContent = ""; directPreview.hidden = true; }
      text.hidden = true;
      get("live-time").textContent = "۰:۰۰";
      engine.hidden = true;
      chooseDevice.hidden = true;
      get("live-recording").hidden = false;
      pause.textContent = "توقف موقت";
      pause.disabled = finish.disabled = cancel.disabled = false;
      status.textContent = `در حال ضبط و تبدیل با ${session.label}…`;
      animateCapture(session, true);
      showMeter(session);
      poll(session);
      return true;
    } catch (error) {
      const cancelled = abort.aborted;
      if (!cancelled) recordDiagnostic("failed", "capture", error?.status ? "http_status" : microphoneReason(error || {}), error?.status);
      if (capture) stopCapture(capture, true);
      else {
        const { id, stream, context } = preparation;
        preparation.controller.abort();
        if (id) request(`/${id}/cancel`, { method: "POST" }).catch(() => {});
        stream?.getTracks().forEach((track) => track.stop());
        if (context && context.state !== "closed") context.close().catch(() => {});
        chooseModel.hidden = previousModelControl;
        start.disabled = close.disabled = false;
      }
      status.textContent = cancelled ? "ضبط متوقف شد." : microphoneError(error);
      if (direct) get("direct-status").textContent = status.textContent;
      return cancelled ? null : false;
    } finally {
      if (!direct) device.disabled = false;
      initializing = null;
    }
  }
  function modelLanguageUnavailable(option) {
    return option.value === goya && !goyaLanguages().fa;
  }
  start.onclick = () => startCapture();

  if (native && directButton) {
    const panel = get("direct-typing");
    const conversion = get("conversion-content");
    const conversionButton = get("open-conversion");
    const enabled = get("direct-enabled");
    const tray = get("direct-tray");
    const hotkey = get("direct-hotkey");
    const keyField = get("direct-key");
    const directStatus = get("direct-status");
    const model = directModel;
    const dialog = get("direct-shortcut-dialog");
    const captureBox = get("direct-shortcut-capture");
    const keyPreview = get("direct-shortcut-preview");
    const keyStatus = get("direct-shortcut-status");
    const keySave = get("direct-shortcut-save");
    const mouseKeys = [1, 4, 2, 5, 6];
    const namedKeys = {
      1: "Mouse Left", 2: "Mouse Right", 4: "Mouse Middle", 5: "Mouse Back", 6: "Mouse Forward",
      8: "Backspace", 9: "Tab", 13: "Enter", 16: "Shift", 17: "Ctrl", 18: "Alt", 19: "Pause",
      20: "Caps Lock", 27: "Esc", 32: "Space", 33: "Page Up", 34: "Page Down", 35: "End",
      36: "Home", 37: "←", 38: "↑", 39: "→", 40: "↓", 44: "Print Screen", 45: "Insert",
      46: "Delete", 91: "Win", 93: "Menu", 106: "Num *", 107: "Num +", 109: "Num −",
      110: "Num .", 111: "Num /", 144: "Num Lock", 145: "Scroll Lock",
      186: ";", 187: "=", 188: ",", 189: "−", 190: ".", 191: "/", 192: "`",
      219: "[", 220: "\\", 221: "]", 222: "'", 226: "Intl \\",
    };
    const keyCodes = {
      Backspace: 8, Tab: 9, Enter: 13, NumpadEnter: 13, Pause: 19, CapsLock: 20, Escape: 27,
      Space: 32, PageUp: 33, PageDown: 34, End: 35, Home: 36, ArrowLeft: 37, ArrowUp: 38,
      ArrowRight: 39, ArrowDown: 40, PrintScreen: 44, Insert: 45, Delete: 46, ContextMenu: 93,
      NumpadMultiply: 106, NumpadAdd: 107, NumpadSubtract: 109, NumpadDecimal: 110,
      NumpadDivide: 111, NumLock: 144, ScrollLock: 145, Semicolon: 186, Equal: 187, Comma: 188,
      Minus: 189, Period: 190, Slash: 191, Backquote: 192, BracketLeft: 219, Backslash: 220,
      BracketRight: 221, Quote: 222, IntlBackslash: 226,
    };
    let settings = { enabled: false, tray: true, hotkey: true, model: "shenava-koochik", keys: [17, 16, 120] };
    let candidate = [];
    let peak = new Set();
    const held = new Map();
    let check = 0;
    let approved = false;

    function keyName(key) {
      if (namedKeys[key]) return namedKeys[key];
      if (key >= 112 && key <= 135) return `F${key - 111}`;
      if (key >= 96 && key <= 105) return `Num ${key - 96}`;
      return String.fromCharCode(key);
    }

    function formatKeys(keys) { return keys.map(keyName).join(" + "); }

    function virtualKey(event) {
      const { code } = event;
      if (!code) return 0;
      if (code.startsWith("Control")) return 17;
      if (code.startsWith("Shift")) return 16;
      if (code.startsWith("Alt")) return 18;
      if (code.startsWith("Meta")) return 91;
      if (/^(Key[A-Z]|Digit[0-9])$/.test(code)) {
        // WebView2 reports the active Windows layout's virtual key for letters and digits.
        const vk = event.keyCode;
        if (vk >= 48 && vk <= 57 || vk >= 65 && vk <= 90) return vk;
        return code.charCodeAt(code.length - 1);
      }
      if (/^Numpad[0-9]$/.test(code)) return 96 + Number(code.slice(-1));
      if (/^F(?:[1-9]|1\d|2[0-4])$/.test(code)) return 111 + Number(code.slice(1));
      return keyCodes[code] || 0;
    }

    function resetCapture() {
      held.clear();
      peak.clear();
      candidate = [];
      approved = false;
      keyPreview.textContent = "—";
      keyStatus.textContent = "";
      keySave.disabled = true;
      check += 1;
    }

    function pressKey(input, key) {
      if (!key || held.has(input)) return;
      if (!held.size) resetCapture();
      held.set(input, key);
      const chord = new Set(held.values());
      if (chord.size >= peak.size) peak = chord;
      keyPreview.textContent = formatKeys([...peak].slice(0, 4));
    }

    function releaseKey(input) {
      if (!held.delete(input) || held.size) return;
      candidate = [...peak];
      if (candidate.length > 4) {
        keyStatus.textContent = "حداکثر چهار کلید را با هم فشار دهید.";
        return;
      }
      keyStatus.textContent = "در حال بررسی میانبر…";
      native.postMessage({ action: "direct-check", keys: candidate, check });
    }

    function discardUnfinishedShortcut() {
      if (dialog.open && held.size) resetCapture();
    }

    function showSection(direct) {
      if (window.showAvaNevisSection) window.showAvaNevisSection(direct ? "direct" : "conversion");
      else { panel.hidden = !direct; conversion.hidden = direct; }
      if (direct) native.postMessage({ action: "direct-settings" });
    }

    function saveSettings(keys = settings.keys) {
      native.postMessage({ action: "direct-save", enabled: enabled.checked, tray: tray.checked,
        hotkey: hotkey.checked, model: model.value || settings.model, keys });
    }

    get("work-modes").hidden = false;
    directButton.hidden = false;
    directButton.onclick = () => showSection(true);
    conversionButton.onclick = () => showSection(false);
    for (const control of [enabled, tray, hotkey, model]) control.onchange = () => saveSettings();
    get("direct-change-key").onclick = () => {
      resetCapture();
      native.postMessage({ action: "direct-capture", active: true });
      dialog.showModal();
      captureBox.focus();
    };
    get("direct-shortcut-cancel").onclick = () => dialog.close();
    keySave.onclick = () => {
      if (!approved || held.size) return;
      dialog.close();
      saveSettings(candidate);
    };
    dialog.addEventListener("close", () => native.postMessage({ action: "direct-capture", active: false }));
    window.AvaNevisHotkeys.getHotkeyManager().register("Escape", event => {
      if (!dialog.open || event.target === captureBox && held.size) return;
      event.preventDefault();
      dialog.close();
    }, { target: dialog, capture: true, preventDefault: false, stopPropagation: false, requireReset: true });
    dialog.addEventListener("keydown", event => {
      if (!dialog.open || event.target !== captureBox || event.defaultPrevented) return;
      if (event.isComposing || event.keyCode === 229 || event.key === "Process") return;
      event.preventDefault();
      if (!event.repeat) pressKey(event.code, virtualKey(event));
    });
    window.addEventListener("keyup", event => {
      if (!dialog.open || !held.has(event.code)) return;
      event.preventDefault();
      releaseKey(event.code);
    });
    captureBox.addEventListener("blur", discardUnfinishedShortcut);
    window.addEventListener("blur", discardUnfinishedShortcut);
    document.addEventListener("visibilitychange", () => {
      if (document.hidden) discardUnfinishedShortcut();
    });
    captureBox.onpointerdown = event => {
      event.preventDefault();
      pressKey(`mouse-${event.button}`, mouseKeys[event.button]);
    };
    window.addEventListener("pointerup", event => {
      if (dialog.open) releaseKey(`mouse-${event.button}`);
    });
    window.addEventListener("pointercancel", discardUnfinishedShortcut);
    captureBox.oncontextmenu = event => event.preventDefault();

    native.addEventListener("message", async ({ data }) => {
      if (data?.action === "direct-settings") {
        settings = data;
        enabled.checked = data.enabled;
        tray.checked = data.tray;
        hotkey.checked = data.hotkey;
        model.value = data.model;
        keyField.textContent = formatKeys(data.keys);
        syncButton();
      } else if (data?.action === "direct-checked" && data.check === check && dialog.open) {
        approved = ["available", "custom"].includes(data.result);
        keySave.disabled = !approved;
        keyStatus.textContent = {
          available: "این میانبر در ویندوز آزاد است.",
          occupied: "این میانبر قبلاً ثبت شده یا برای ویندوز رزرو است. ترکیب دیگری وارد کنید.",
          custom: "ترکیب دریافت شد. ویندوز برای این نوع ترکیب امکان بررسی تداخل سراسری را ندارد.",
          invalid: "یک کلید اصلی وارد کنید. کلیک چپ یا راست را همراه کلید دیگری بزنید.",
        }[data.result] || "";
      } else if (data?.action === "direct-status") {
        directStatus.textContent = data.message;
      } else if (data?.action === "direct-start") {
        const started = await startCapture(data);
        if (started) {
          native.postMessage({ action: "direct-recording", run: data.run });
        } else {
          native.postMessage({ action: "direct-complete", run: data.run, failed: started === false });
        }
      } else if (data?.action === "desktop-stop-live" && capture && !capture.direct) {
        stopCapture(capture);
      } else if (data?.action === "direct-stop") {
        if (capture?.direct === data.run) stopCapture(capture);
        else if (initializing?.run === data.run) initializing.controller.abort();
      }
    });
    native.postMessage({ action: "direct-ready" });
  }

  pause.onclick = async () => {
    const session = capture;
    if (!session) return;
    const resume = session.mode === "paused";
    recordDiagnostic(resume ? "resumed" : "paused", "capture");
    session.mode = resume ? "recording" : "paused";
    publishCapture(session, session.mode);
    for (const track of session.stream.getAudioTracks()) track.enabled = resume;
    animateCapture(session, resume);
    pause.textContent = resume ? "توقف موقت" : "ادامهٔ ضبط";
    status.textContent = resume ? `در حال ضبط و تبدیل با ${session.label}…` : "ضبط موقتاً متوقف شد.";
    if (resume) {
      try {
        session.node.port.postMessage("resume");
        showMeter(session);
      } catch {
        recordDiagnostic("interrupted", "capture", "capture_error");
        session.notice = "ادامهٔ ضبط ممکن نشد. بخش دریافت‌شده ذخیره می‌شود.";
        await stopCapture(session);
      }
    } else {
      pause.disabled = finish.disabled = true;
      meter.classList.remove("has-signal");
      for (const bar of bars) bar.style.transform = "scaleY(.12)";
      signal.textContent = "میکروفون در حالت توقف موقت است.";
      const drained = await flush(session, "pause");
      if (!drained && capture === session && session.mode === "paused") {
        recordDiagnostic("interrupted", "stream", "capture_error");
        session.notice = "توقف موقت ضبط تأیید نشد. بخش دریافت‌شده ذخیره می‌شود.";
        await stopCapture(session);
        return;
      }
      if (capture === session && session.mode === "paused") pause.disabled = finish.disabled = false;
    }
  };
  finish.onclick = () => stopCapture(capture);
  cancel.onclick = async () => {
    const session = capture;
    if (session && await window.confirmAction("صدا و متن این ضبط حذف شوند؟", "لغو ضبط")) stopCapture(session, true);
  };
  window.addEventListener("pagehide", () => {
    if (initializing) {
      if (initializing.id) navigator.sendBeacon(`/api/live/${initializing.id}/cancel`);
      initializing.controller.abort();
    }
    if (capture) {
      navigator.sendBeacon(`/api/live/${capture.id}/${capture.discard ? "cancel" : "finish"}`);
      releaseAudio(capture);
    }
  });
})();
