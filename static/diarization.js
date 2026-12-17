"use strict";

function createSpeakerReview() {
  const option = $(".speaker-option");
  if (!option) return null;
  const enable = $("#enable-diarization");
  const panel = $("#diarization-result");
  const status = $("#diarization-status");
  const progress = $("#diarization-progress");
  const start = $("#diarization-start");
  const cancel = $("#diarization-cancel");
  const setup = $("#diarization-result-setup");
  const plain = $("#view-plain");
  const dialogue = $("#view-conversation");
  const rawDownloadLabel = $("#plain-download-label");
  const conversationDownloads = $("#conversation-downloads");
  const names = $("#speaker-names");
  const rows = $("#speaker-rows");
  const filter = $("#speaker-filter");
  const undo = $("#speaker-undo");
  const feedback = $("#conversation-feedback");
  const manager = $("#speaker-manager");
  const managerFeedback = $("#speaker-manager-feedback");
  const managerName = $("#speaker-name");
  const target = $("#speaker-target");
  const merge = $("#speaker-merge");
  const confirm = $("#diarization-confirm");
  const states = new Map();
  const colors = ["#92dfcc", "#f6c982", "#a3c6ff", "#d9b8ff", "#f4acb5", "#b8cec6", "#f1beab", "#a7e4f3"];
  let current = null;
  let activeSpeaker = null;
  let view = "plain";
  let timer;

  const path = id => `/api/jobs/${id}/diarization`;
  const isActive = job => ["queued", "running"].includes(job.diarization?.status);
  const installed = () => option.dataset.ready === "true";
  const tone = id => colors[Number(id?.slice(1)) - 1] || "#b8cec6";
  const clock = seconds => {
    const ticks = Math.floor(seconds * 10);
    const h = Math.floor(ticks / 36000);
    const m = Math.floor(ticks / 600) % 60;
    const s = Math.floor(ticks / 10) % 60;
    return [h, m, s].map(value => String(value).padStart(2, "0")).join(":") + "." + ticks % 10;
  };
  const node = (tag, text, className) => {
    const element = document.createElement(tag);
    if (text) element.textContent = text;
    if (className) element.className = className;
    return element;
  };

  function openSetup() {
    $("#diarization-package").open = true;
    const drawer = $("#models");
    if (!drawer.open) drawer.showModal();
    $("#diarization-package").scrollIntoView({ block: "nearest" });
    $("#diarization-package summary").focus();
  }
  $("#diarization-setup").onclick = setup.onclick = openSetup;

  function syncForm() {
    const supported = elements.model.value === "tinyasr-en-fa" && elements.language.value === "fa";
    enable.disabled = !supported || !installed() || uploading;
    if (!supported || !installed()) enable.checked = false;
    $("#diarization-hint").textContent = !supported ? "برای فایل فارسی با مدل گویا در دسترس است."
      : installed() ? "صحبت هر نفر را با نام و زمان شروع نشان بده."
        : "برای فعال‌کردن این گزینه، بستهٔ ۱۴۷٫۳ مگابایتی را از تنظیمات نصب کنید.";
    $("#diarization-setup").hidden = !supported || installed();
  }

  function setReady(ready) {
    option.dataset.ready = String(ready);
    syncForm();
    if (current) renderStatus(current);
  }

  function reset() {
    clearTimeout(timer);
    current = null;
    panel.hidden = true;
    rawDownloadLabel.hidden = conversationDownloads.hidden = true;
    filter.checked = false;
    setView("plain");
  }

  function setView(next) {
    view = next;
    $("#plain-result").hidden = next !== "plain";
    $("#conversation-result").hidden = next !== "conversation";
    plain.setAttribute("aria-pressed", String(next === "plain"));
    dialogue.setAttribute("aria-pressed", String(next === "conversation"));
    elements.copy.textContent = next === "conversation" ? "کپی گفت‌وگو" : "کپی متن";
    elements.copyFallback.hidden = true;
    if (!current) return;
    elements.copy.disabled = next === "conversation"
      ? !text(current.id) : !elements.transcript.value;
  }

  function renderStatus(job) {
    const result = job.diarization;
    const ready = result?.status === "completed";
    const active = isActive(job);
    const eligible = Boolean(job.diarization_mode && job.media_available && !ready && !active);
    panel.hidden = !(eligible || result);
    $("#speaker-views").hidden = !ready;
    rawDownloadLabel.hidden = conversationDownloads.hidden = !ready;
    start.hidden = !eligible || !installed();
    setup.hidden = !eligible || installed();
    const standalone = !batchId || batchId !== job.batch_id;
    progress.hidden = cancel.hidden = !active || !standalone;
    progress.value = result?.progress || 0;
    cancel.disabled = Boolean(result?.stage.startsWith("در حال لغو"));
    const message = result?.error ? `${result.stage}. ${result.error}`
      : active && standalone ? result.stage
        : eligible && !installed() ? "برای تفکیک، ابتدا بستهٔ ۱۴۷٫۳ مگابایتی را نصب کنید."
          : eligible && job.diarization_mode === "retranscribe"
            ? "این نتیجه برای تفکیک به اجرای دوبارهٔ گویا نیاز دارد." : "";
    setMessage(status, message);
    if (eligible) start.textContent = result ? "تلاش دوباره برای تفکیک" : "افزودن تفکیک گویندگان";
  }

  function update(job) {
    if (current?.id !== job.id) return;
    current.diarization = job.diarization;
    renderStatus(current);
  }

  async function poll(job) {
    if (current !== job) return;
    try {
      const response = await fetch(`/api/jobs/${job.id}`, { cache: "no-store" });
      if (!response.ok) throw new Error();
      const result = await response.json();
      if (current !== job) return;
      update(result);
      if (!isActive(result)) return;
    } catch {
      if (current !== job) return;
      setMessage(status, "ارتباط قطع شد. وضعیت تفکیک دوباره بررسی می‌شود.");
    }
    timer = setTimeout(() => poll(job), 900);
  }

  function show(job) {
    current = job;
    renderStatus(job);
    if (isActive(job) && (!batchId || batchId !== job.batch_id)) timer = setTimeout(() => poll(job), 650);
  }

  start.onclick = async () => {
    const job = current;
    if (!job) return;
    if (job.diarization_mode === "retranscribe") {
      confirm.returnValue = "";
      confirm.showModal();
      await new Promise(resolve => confirm.addEventListener("close", resolve, { once: true }));
      if (confirm.returnValue !== "start" || current !== job) return;
    }
    start.disabled = true;
    try {
      await saveTranscript(job.id);
      const response = await fetch(path(job.id), {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ retranscribe: job.diarization_mode === "retranscribe" }),
      });
      const result = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(result.error || "شروع تفکیک انجام نشد.");
      if (current !== job) return;
      if (result.id !== job.id) {
        navigateToBatch(result.batch_id);
      } else {
        update(result);
        if (batchId && batchId === job.batch_id) {
          clearTimeout(pollTimer);
          pollBatch();
        } else if (isActive(job)) {
          clearTimeout(timer);
          poll(job);
        }
      }
    } catch (error) {
      if (current === job) setMessage(status, error.message);
    } finally {
      start.disabled = false;
    }
  };

  cancel.onclick = async () => {
    const job = current;
    cancel.disabled = true;
    try {
      const response = await fetch(`/api/jobs/${job.id}/cancel`, { method: "POST" });
      if (!response.ok) throw new Error();
      update(await response.json());
    } catch {
      if (current === job) {
        cancel.disabled = false;
        setMessage(status, "لغو تفکیک انجام نشد. دوباره تلاش کنید.");
      }
    }
  };

  function effectiveSpeaker(conversation, id) {
    for (const [source, target] of conversation.merges) {
      if (id === source) id = target;
    }
    return id;
  }

  function activeNames(conversation) {
    return conversation.speakers.filter(person => effectiveSpeaker(conversation, person.id) === person.id);
  }

  function options(select, conversation, except = null) {
    select.replaceChildren(new Option(except ? "یک گوینده را انتخاب کنید" : "نامشخص", ""));
    for (const speaker of activeNames(conversation)) {
      if (speaker.id !== except) select.add(new Option(speaker.name, speaker.id));
    }
  }

  function seek(row) {
    const player = elements.video.hidden ? elements.audio : elements.video;
    if (player.hidden) return;
    player.currentTime = row.start;
    player.play().catch(() => setMessage(feedback, "پخش از این زمان انجام نشد."));
  }

  function requiresReview(state, row) {
    return row.flags.length > 0 && !(state.drafts.get(row.id)?.reviewed ?? row.reviewed);
  }

  function updateReviewCount(state) {
    const count = state.data.conversation.rows.filter(row => requiresReview(state, row)).length;
    $("#speaker-review-count").textContent = `(${persianDigits.format(count)})`;
    if (filter.checked && !count && !rows.childElementCount) {
      rows.append(node("p", "ردیف نیازمند بازبینی باقی نمانده است.", "field-hint"));
    }
  }

  function render(state) {
    if (current?.id !== state.id || view !== "conversation") return;
    const { conversation, plain_detached: detached } = state.data;
    $("#conversation-detached").hidden = !detached;
    undo.hidden = !conversation.merges.length;
    names.replaceChildren();
    for (const person of activeNames(conversation)) {
      const button = node("button", person.name, "speaker-name");
      button.type = "button";
      button.dir = "auto";
      button.style.setProperty("--speaker-tone", tone(person.id));
      button.onclick = () => {
        activeSpeaker = person.id;
        managerName.value = person.name;
        options(target, conversation, person.id);
        merge.disabled = true;
        setMessage(managerFeedback, "");
        manager.showModal();
        managerName.select();
      };
      names.append(button);
    }
    rows.replaceChildren();
    const fragment = document.createDocumentFragment();
    for (const row of conversation.rows) {
      if (filter.checked && !requiresReview(state, row)) continue;
      const article = node("article", "", "speaker-row");
      article.dataset.row = row.id;
      const controls = node("div", "", "speaker-row-controls");
      const time = node("button", clock(row.start), "text-button speaker-time");
      time.type = "button";
      time.dir = "ltr";
      time.disabled = !current.media_available;
      time.setAttribute("aria-label", `پخش از ${time.textContent}`);
      time.onclick = () => seek(row);
      const select = node("select");
      select.setAttribute("aria-label", `گوینده در ${time.textContent}`);
      options(select, conversation);
      const draft = state.drafts.get(row.id);
      select.value = effectiveSpeaker(conversation, draft && Object.hasOwn(draft, "speaker") ? draft.speaker : row.speaker) || "";
      select.style.setProperty("--speaker-tone", tone(select.value));
      select.onchange = () => {
        select.style.setProperty("--speaker-tone", tone(select.value));
        patchRow(state, row.id, { speaker: select.value || null }, 0);
      };
      controls.append(time, select);
      const area = node("textarea", "", "transcript speaker-text");
      area.rows = 2;
      area.dir = "auto";
      area.spellcheck = false;
      area.value = draft?.text ?? row.text;
      area.setAttribute("aria-label", `متن در ${time.textContent}`);
      area.oninput = () => patchRow(state, row.id, { text: area.value }, 400);
      article.append(controls, area);
      if (row.flags.length) {
        const label = node("label", "", "speaker-flag");
        const check = node("input");
        check.type = "checkbox";
        check.checked = draft?.reviewed ?? row.reviewed;
        const reason = row.flags.includes("overlap") ? "هم‌پوشانی صداها"
          : row.flags.includes("unassigned") ? "گوینده نامشخص" : "انتساب نامطمئن";
        label.append(check, ` ${reason} · بررسی شد`);
        check.onchange = () => patchRow(state, row.id, { reviewed: check.checked }, 0);
        article.append(label);
      }
      fragment.append(article);
    }
    if (!fragment.childElementCount) {
      fragment.append(node("p", filter.checked && conversation.rows.length
        ? "ردیف نیازمند بازبینی باقی نمانده است." : "متنی برای نمایش در گفت‌وگو وجود ندارد.", "field-hint"));
    }
    rows.append(fragment);
    updateReviewCount(state);
  }

  function patchRow(state, id, fields, delay) {
    state.drafts.set(id, { ...state.drafts.get(id), ...fields });
    clearTimeout(state.timer);
    state.timer = setTimeout(async () => {
      try {
        await flush(state);
        if (current?.id === state.id && view === "conversation") {
          if (filter.checked && Object.hasOwn(fields, "reviewed")) {
            const row = state.data.conversation.rows.find(row => row.id === id);
            if (!requiresReview(state, row)) rows.querySelector(`[data-row="${CSS.escape(id)}"]`)?.remove();
          }
          updateReviewCount(state);
        }
      } catch (error) {
        if (current?.id === state.id) setMessage(feedback, error.message);
      }
    }, delay);
  }

  function accept(state, data) {
    state.data = data;
    if (current?.id !== state.id) return;
    current.edit_revision = data.revision;
    current.transcript = data.transcript;
    const edit = transcriptEdits.get(state.id);
    if (!edit || (edit.saved === edit.value && !edit.request)) {
      transcriptEdits.delete(state.id);
      elements.transcript.value = data.transcript;
    }
    if (view === "conversation") elements.copy.disabled = !text(state.id);
    $("#conversation-detached").hidden = !data.plain_detached;
    setMessage(feedback, "");
  }

  async function write(state, operation) {
    const response = await fetch(path(state.id), {
      method: "PUT", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ revision: state.data.revision, operation }),
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(data.error || "ویرایش گفت‌وگو ذخیره نشد.");
    accept(state, data);
  }

  async function flush(state) {
    clearTimeout(state.timer);
    while (state.request || state.drafts.size) {
      if (!state.request) {
        const edits = new Map(state.drafts);
        state.request = write(state, { kind: "rows", rows: Object.fromEntries(edits) })
          .then(() => {
            for (const [id, value] of edits) if (state.drafts.get(id) === value) state.drafts.delete(id);
          }).finally(() => { state.request = null; });
      }
      await state.request;
    }
  }

  async function perform(operation, errorNode) {
    const state = states.get(current.id);
    try {
      await flush(state);
      if (current?.id !== state.id || view !== "conversation") return;
      if (state.request) await state.request;
      state.request = write(state, operation).finally(() => { state.request = null; });
      await state.request;
      if (manager.open) manager.close();
      render(state);
    } catch (error) {
      if (current?.id === state.id) setMessage(errorNode, error.message);
    }
  }

  target.onchange = () => { merge.disabled = !target.value; };
  $("#speaker-close").onclick = () => manager.close();
  $("#speaker-manager-form").onsubmit = event => {
    event.preventDefault();
    perform({ kind: "rename", speaker: activeSpeaker, name: managerName.value }, managerFeedback);
  };
  merge.onclick = () => perform({ kind: "merge", speaker: activeSpeaker, target: target.value }, managerFeedback);
  undo.onclick = () => perform({ kind: "undo" }, feedback);
  filter.onchange = () => render(states.get(current.id));

  plain.onclick = async () => {
    if (!current || view === "plain") return;
    const job = current;
    try {
      await flush(states.get(job.id));
      if (current === job) setView("plain");
    } catch (error) {
      if (current === job) setMessage(feedback, error.message);
    }
  };
  dialogue.onclick = async () => {
    if (!current || view === "conversation") return;
    const job = current;
    dialogue.disabled = true;
    try {
      await saveTranscript(job.id);
      let state = states.get(job.id);
      if (state) await flush(state);
      const response = await fetch(path(job.id), { cache: "no-store" });
      if (!response.ok) throw new Error("گفت‌وگو دریافت نشد. دوباره تلاش کنید.");
      const data = await response.json();
      if (current !== job) return;
      state ||= { id: job.id, drafts: new Map() };
      states.set(job.id, state);
      accept(state, data);
      setView("conversation");
      render(state);
    } catch (error) {
      if (current === job) setMessage(elements.copyFeedback, error.message);
    } finally {
      dialogue.disabled = false;
    }
  };

  function text(id) {
    const { conversation } = states.get(id).data;
    const names = new Map(conversation.speakers.map(person => [person.id, person.name]));
    const turns = [];
    for (const row of conversation.rows) {
      const line = row.text.trim().replace(/\s*\n\s*/g, " ");
      if (!line) continue;
      const speaker = effectiveSpeaker(conversation, row.speaker);
      const previous = turns.at(-1);
      if (previous && previous.speaker === speaker) {
        previous.text += (row.join ? "" : " ") + line;
      } else {
        turns.push({ speaker, text: line });
      }
    }
    return turns.map(turn => `${names.get(turn.speaker) || "نامشخص"}: ${turn.text}`).join("\n");
  }

  return {
    syncForm, setReady, show, reset, update, isActive,
    enabled: () => enable.checked && !enable.disabled,
    inConversation: () => view === "conversation",
    save(id) {
      const state = states.get(id);
      if (state) return flush(state);
    },
    hasPendingEdits(id) {
      const state = states.get(id);
      return Boolean(state?.request || state?.drafts.size);
    },
    saveAll: () => Promise.all([...states.values()].map(flush)),
    text,
    forget(id) {
      clearTimeout(states.get(id)?.timer);
      states.delete(id);
    },
  };
}
