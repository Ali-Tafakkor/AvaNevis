(() => {
  const get = (id) => document.getElementById(id);
  const liveModel = get("live-model");
  const fileModel = get("model");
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

  const bars = Array.from({ length: 40 }, () => meter.appendChild(document.createElement("i")));

  function syncButton() {
    const available = [];
    for (const option of liveModel.options) {
      if (!option.value) continue;
      const fileOption = fileModel.querySelector(`option[value="${option.value}"]`);
      const installed = document.querySelector(`[data-installed="${option.value}"]:not([hidden])`);
      option.disabled = !fileOption || (fileOption.disabled && !installed);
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
    open.disabled = !available.length;
    get("live-model-hint").hidden = !open.disabled;
  }

  function syncLanguage() {
    const show = liveModel.value === goya;
    get("live-language-control").hidden = !show;
    if (!show) return;
    const languages = JSON.parse(fileModel.querySelector(`option[value="${goya}"]`).dataset.goyaLanguages || "{}");
    for (const option of liveLanguage.options) option.disabled = !languages[option.value];
    if (liveLanguage.selectedOptions[0]?.disabled || !liveLanguage.value) {
      liveLanguage.value = [...liveLanguage.options].find(option => !option.disabled)?.value || "";
    }
  }

  window.addEventListener("models-changed", syncButton);
  new MutationObserver(syncButton).observe(fileModel, { subtree: true, attributeFilter: ["disabled", "data-goya-languages"] });
  syncButton();

  async function request(path, options = {}) {
    const response = await fetch(`/api/live${path}`, { cache: "no-store", signal: AbortSignal.timeout(8000), ...options });
    if (!response.ok) {
      const data = await response.json().catch(() => ({}));
      const error = new Error(data.error || "ارتباط با بخش ضبط آوانویس برقرار نشد.");
      error.status = response.status;
      throw error;
    }
    return response.status === 204 ? null : response.json();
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

  function microphoneError(error) {
    if (error.name === "NotAllowedError" || error.name === "SecurityError") return "دسترسی میکروفون داده نشد. مجوز را در تنظیمات حریم خصوصی ویندوز بررسی کنید و دوباره تلاش کنید.";
    if (error.name === "NotFoundError" || error.name === "OverconstrainedError") return "میکروفون پیدا نشد. اتصال آن را بررسی کنید و دوباره انتخاب کنید.";
    if (error.name === "NotReadableError") return "میکروفون در دسترس نیست. آن را از برنامهٔ دیگر آزاد کنید یا میکروفون دیگری انتخاب کنید.";
    return error.message || "راه‌اندازی میکروفون ممکن نشد.";
  }

  async function listMicrophones() {
    const media = navigator.mediaDevices;
    let probe;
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
      probe = await media.getUserMedia({ audio: true });
      const inputs = (await media.enumerateDevices()).filter((item) => item.kind === "audioinput" && item.deviceId);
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
      probe?.getTracks().forEach((track) => track.stop());
      selecting = close.disabled = false;
      liveModel.disabled = false;
      syncButton();
    }
  }

  function releaseAudio(session) {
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
      const timer = setTimeout(resolve, 1500);
      session.flushed = () => { clearTimeout(timer); resolve(); };
      session.node.port.postMessage(command);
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
      session.notice = error.status === 413 ? error.message : "دریافت صدا کامل نشد. بخش دریافت‌شده ذخیره می‌شود.";
      stopCapture(session);
    }).finally(() => { session.queued -= 1; });
  }

  function complete(session, state, message) {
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
  }

  async function poll(session) {
    try {
      const data = await request(`/${session.id}?from=${session.parts}`);
      if (capture !== session) return;
      if (data.text.length && !session.discard) {
        confirmed.append(document.createTextNode((session.parts ? " " : "") + data.text.join(" ")));
      }
      session.parts += data.text.length;
      preview.textContent = !session.discard && data.preview ? (session.parts ? " " : "") + data.preview : "";
      text.hidden = !confirmed.textContent && !preview.textContent;
      const time = Math.floor(data.recorded_seconds);
      get("live-time").textContent = `${digits.format(Math.floor(time / 60))}:${seconds.format(time % 60)}`;
      if (session.model === goya) {
        engine.textContent = Object.hasOwn(engines, data.device) ? engines[data.device] : "";
        engine.hidden = !engine.textContent;
      }
      if (!["queued", "loading_model", "transcribing"].includes(data.status)) {
        complete(session, data.status, data.error);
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
    session.discard = discard;
    pause.disabled = finish.disabled = cancel.disabled = true;
    status.textContent = discard ? "در حال لغو ضبط…" : "در حال تمام‌کردن ضبط و ذخیرهٔ نتیجه…";
    signal.textContent = "";
    animateCapture(session, false);
    if (!discard) await flush(session, "stop");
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
    throw new Error("مدل گویا برای ضبط آماده نشد. دوباره تلاش کنید.");
  }

  start.onclick = async () => {
    if (capture || chooseDevice.hidden || !device.value || open.disabled) return;
    const option = liveModel.selectedOptions[0];
    if (!option || option.disabled) return;
    const model = option.value;
    const packetSeconds = Number(option.dataset.packetSeconds);
    const streaming = packetSeconds < 4;
    const label = option.textContent.trim();
    start.disabled = close.disabled = true;
    const previousModelControl = chooseModel.hidden;
    chooseModel.hidden = true;
    status.textContent = `در حال آماده‌سازی ${label}…`;
    let context;
    let stream;
    let id;
    try {
      context = new AudioContext({ sampleRate: 16000 });
      await context.resume();
      if (context.sampleRate !== 16000 || !context.audioWorklet) throw new Error("این پنجره از ضبط ۱۶ کیلوهرتزی پشتیبانی نمی‌کند.");
      await context.audioWorklet.addModule("/static/live-processor.js");
      const node = new AudioWorkletNode(context, "avanevis-microphone", {
        processorOptions: { packetSeconds },
      });
      const analyser = context.createAnalyser();
      analyser.fftSize = 256;
      ({ id } = await request("", {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ model, language: model === goya ? liveLanguage.value : "fa" }),
      }));
      if (model === goya) await waitForModel(id);
      stream = await navigator.mediaDevices.getUserMedia({ audio: { deviceId: { exact: device.value }, channelCount: 1 } });
      const session = { id, context, stream, node, analyser, model, streaming, label, mode: "recording", next: 0, queued: 0, parts: 0,
        failures: 0, sending: Promise.resolve() };
      capture = session;
      node.port.onmessage = ({ data }) => {
        if (data === "flushed") session.flushed?.();
        else queuePacket(session, data);
      };
      for (const track of stream.getAudioTracks()) track.addEventListener("ended", () => {
        recordDiagnostic("interrupted", "capture", "device_missing");
        session.notice = "میکروفون قطع شد. بخش دریافت‌شده ذخیره می‌شود.";
        stopCapture(session);
      });
      context.createMediaStreamSource(stream).connect(analyser).connect(node).connect(context.destination);
      recordDiagnostic("ready", "capture");
      confirmed.textContent = preview.textContent = "";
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
    } catch (error) {
      recordDiagnostic("failed", "capture", error.status ? "http_status" : microphoneReason(error), error.status);
      if (capture) stopCapture(capture, true);
      else {
        if (id) request(`/${id}/cancel`, { method: "POST" }).catch(() => {});
        stream?.getTracks().forEach((track) => track.stop());
        if (context && context.state !== "closed") context.close().catch(() => {});
        chooseModel.hidden = previousModelControl;
        start.disabled = close.disabled = false;
      }
      status.textContent = microphoneError(error);
    }
  };

  pause.onclick = async () => {
    const session = capture;
    if (!session) return;
    const resume = session.mode === "paused";
    recordDiagnostic(resume ? "resumed" : "paused", "capture");
    session.mode = resume ? "recording" : "paused";
    for (const track of session.stream.getAudioTracks()) track.enabled = resume;
    animateCapture(session, resume);
    pause.textContent = resume ? "توقف موقت" : "ادامهٔ ضبط";
    status.textContent = resume ? `در حال ضبط و تبدیل با ${session.label}…` : "ضبط موقتاً متوقف شد.";
    if (resume) {
      session.node.port.postMessage("resume");
      showMeter(session);
    } else {
      pause.disabled = finish.disabled = true;
      meter.classList.remove("has-signal");
      for (const bar of bars) bar.style.transform = "scaleY(.12)";
      signal.textContent = "میکروفون در حالت توقف موقت است.";
      await flush(session, "pause");
      if (capture === session && session.mode === "paused") pause.disabled = finish.disabled = false;
    }
  };
  finish.onclick = () => stopCapture(capture);
  cancel.onclick = async () => {
    const session = capture;
    if (session && await window.confirmAction("صدا و متن این ضبط حذف شوند؟", "لغو ضبط")) stopCapture(session, true);
  };
  window.addEventListener("pagehide", () => {
    if (capture) {
      navigator.sendBeacon(`/api/live/${capture.id}/${capture.discard ? "cancel" : "finish"}`);
      releaseAudio(capture);
    }
  });
})();
