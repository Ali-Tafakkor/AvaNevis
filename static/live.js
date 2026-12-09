(() => {
  const get = (id) => document.getElementById(id);
  const liveModel = get("live-model");
  const fileModel = get("model");
  const open = get("open-live");
  const card = get("live-card");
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
  const digits = new Intl.NumberFormat("fa-IR", { useGrouping: false });
  const seconds = new Intl.NumberFormat("fa-IR", { minimumIntegerDigits: 2 });
  let capture = null;
  let selecting = false;

  const bars = Array.from({ length: 40 }, () => meter.appendChild(document.createElement("i")));

  function syncButton() {
    const available = [];
    for (const option of liveModel.options) {
      const fileOption = fileModel.querySelector(`option[value="${option.value}"]`);
      const installed = document.querySelector(`[data-installed="${option.value}"]:not([hidden])`);
      option.disabled = !fileOption || (fileOption.disabled && !installed);
      if (!option.disabled) available.push(option);
    }
    if (liveModel.selectedOptions[0]?.disabled || !liveModel.value) liveModel.value = available[0]?.value || "";
    get("live-model-control").hidden = available.length < 2;
    open.disabled = !available.length;
    get("live-model-hint").hidden = !open.disabled;
  }

  window.addEventListener("models-changed", syncButton);
  new MutationObserver(syncButton).observe(fileModel, { subtree: true, attributeFilter: ["disabled"] });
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

  function microphoneError(error) {
    if (error.name === "NotAllowedError" || error.name === "SecurityError") return "دسترسی میکروفون داده نشد. مجوز را در تنظیمات حریم خصوصی ویندوز بررسی کنید و دوباره تلاش کنید.";
    if (error.name === "NotFoundError" || error.name === "OverconstrainedError") return "میکروفون پیدا نشد. اتصال آن را بررسی کنید و دوباره انتخاب کنید.";
    if (error.name === "NotReadableError") return "میکروفون در دسترس نیست. آن را از برنامهٔ دیگر آزاد کنید یا میکروفون دیگری انتخاب کنید.";
    return error.message || "راه‌اندازی میکروفون ممکن نشد.";
  }

  async function listMicrophones() {
    const media = navigator.mediaDevices;
    let probe;
    get("live-device-controls").hidden = true;
    selecting = true;
    close.disabled = true;
    status.textContent = "در انتظار اجازهٔ دسترسی به میکروفون…";
    try {
      if (!media?.getUserMedia) throw new Error("دسترسی میکروفون در این پنجره در دسترس نیست.");
      probe = await media.getUserMedia({ audio: true });
      const inputs = (await media.enumerateDevices()).filter((item) => item.kind === "audioinput" && item.deviceId);
      const preferred = device.value;
      device.replaceChildren(...inputs.map((input, index) => new Option(input.label || `میکروفون ${digits.format(index + 1)}`, input.deviceId)));
      if (!inputs.length) throw new Error("میکروفونی برای انتخاب پیدا نشد.");
      if (inputs.some((input) => input.deviceId === preferred)) device.value = preferred;
      get("live-device-controls").hidden = false;
      status.textContent = "میکروفون موردنظر را انتخاب کنید و «شروع ضبط» را بزنید.";
      device.focus();
    } catch (error) {
      status.textContent = microphoneError(error);
    } finally {
      probe?.getTracks().forEach((track) => track.stop());
      selecting = close.disabled = false;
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
    document.body.classList.toggle("is-shenava-live-transcribing", active && !session.streaming);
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
      session.notice = "پردازش از سرعت ضبط عقب افتاد. صدا و متن دریافت‌شده تا اینجا ذخیره می‌شوند.";
      stopCapture(session);
      return;
    }
    const index = session.next++;
    session.queued += 1;
    session.sending = session.sending.then(async () => {
      if (!session.sendError && !session.discard) await sendPacket(session, index, packet);
    }).catch((error) => {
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
    get("live-device-controls").hidden = false;
    close.disabled = start.disabled = false;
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
      if (!["queued", "loading_model", "transcribing"].includes(data.status)) {
        complete(session, data.status, data.error);
        return;
      }
      session.failures = 0;
    } catch (error) {
      if (capture !== session) return;
      session.failures += 1;
      if (error.status === 404 || session.failures >= 3) {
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
        if (attempt === 2) complete(session, "interrupted", error.message);
      }
    }
  }

  open.onclick = () => {
    card.hidden = false;
    open.setAttribute("aria-expanded", "true");
    card.scrollIntoView({ block: "nearest" });
    if (!selecting && !capture && !start.disabled) listMicrophones();
  };
  close.onclick = () => {
    card.hidden = true;
    open.setAttribute("aria-expanded", "false");
    open.focus();
  };
  start.onclick = async () => {
    if (capture || !device.value || open.disabled) return;
    const option = liveModel.selectedOptions[0];
    if (!option || option.disabled) return;
    const streaming = option.dataset.streaming === "true";
    const label = option.textContent.trim();
    start.disabled = close.disabled = true;
    let context;
    let stream;
    try {
      context = new AudioContext({ sampleRate: 16000 });
      await context.resume();
      if (context.sampleRate !== 16000 || !context.audioWorklet) throw new Error("این پنجره از ضبط ۱۶ کیلوهرتزی پشتیبانی نمی‌کند.");
      stream = await navigator.mediaDevices.getUserMedia({ audio: { deviceId: { exact: device.value }, channelCount: 1 } });
      await context.audioWorklet.addModule("/static/live-processor.js");
      const node = new AudioWorkletNode(context, "avanevis-microphone", {
        processorOptions: { packetSeconds: streaming ? .56 : 4 },
      });
      const analyser = context.createAnalyser();
      analyser.fftSize = 256;
      const { id } = await request("", {
        method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ model: option.value }),
      });
      const session = { id, context, stream, node, analyser, streaming, label, mode: "recording", next: 0, queued: 0, parts: 0,
        failures: 0, sending: Promise.resolve() };
      capture = session;
      node.port.onmessage = ({ data }) => {
        if (data === "flushed") session.flushed?.();
        else queuePacket(session, data);
      };
      for (const track of stream.getAudioTracks()) track.addEventListener("ended", () => {
        session.notice = "میکروفون قطع شد. بخش دریافت‌شده ذخیره می‌شود.";
        stopCapture(session);
      });
      context.createMediaStreamSource(stream).connect(analyser).connect(node).connect(context.destination);
      confirmed.textContent = preview.textContent = "";
      text.hidden = true;
      get("live-time").textContent = "۰:۰۰";
      get("live-device-controls").hidden = true;
      get("live-recording").hidden = false;
      pause.textContent = "توقف موقت";
      pause.disabled = finish.disabled = cancel.disabled = false;
      status.textContent = `در حال ضبط و تبدیل با ${session.label}…`;
      animateCapture(session, true);
      showMeter(session);
      poll(session);
    } catch (error) {
      if (capture) stopCapture(capture, true);
      else {
        stream?.getTracks().forEach((track) => track.stop());
        if (context && context.state !== "closed") context.close().catch(() => {});
        start.disabled = close.disabled = false;
      }
      status.textContent = microphoneError(error);
    }
  };

  pause.onclick = async () => {
    const session = capture;
    if (!session) return;
    const resume = session.mode === "paused";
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
