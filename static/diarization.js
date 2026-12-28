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
  const redo = $("#speaker-redo");
  const limit = $("#speaker-limit");
  const resultLimit = $("#speaker-result-limit");
  const library = $("#speaker-library");
  const splitDialog = $("#speaker-split");
  const assigned = $("#speaker-assignment");
  const selection = new Set();
  for (const list of [limit, resultLimit]) {
    list.add(new Option("خودکار", "0"));
    list.add(new Option("فقط یک گوینده", "1"));
    for (let i = 2; i <= 8; ++i) list.add(new Option("حداکثر " + persianDigits.format(i) + " نفر", String(i)));
  }
  limit.onchange = syncForm;
  resultLimit.onchange = () => { if (current) renderStatus(current); };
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
    window.openSettingsSection("models");
    $("#diarization-package").scrollIntoView({ block: "nearest" });
    $("#diarization-package summary").focus();
  }
  $("#diarization-setup").onclick = setup.onclick = openSetup;

  function syncForm() {
    const supported = elements.model.value === "tinyasr-en-fa" && elements.language.value === "fa";
    const single = limit.value === "1";
    $("#speaker-limit-label").hidden = !supported;
    limit.disabled = uploading;
    enable.disabled = !supported || (!installed() && !single) || uploading;
    if (!supported || (!installed() && !single)) enable.checked = false;
    $("#diarization-hint").textContent = !supported ? "برای فایل فارسی با مدل گویا در دسترس است."
      : single ? "برای سخنرانی یک نفر، همهٔ واژه‌ها با یک نام و زمان‌بندی نمایش داده می‌شوند."
      : installed() && limit.value !== "0" ? "صداهای بیش از سقف انتخابی در بخش بازبینی باقی می‌مانند."
      : installed() ? "صحبت هر نفر را با نام و زمان شروع نشان بده."
        : "برای فعال‌کردن این گزینه، بستهٔ ۱۴۷٫۳ مگابایتی را از تنظیمات نصب کنید.";
    $("#diarization-setup").hidden = !supported || installed() || single;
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
    elements.copy.textContent = next === "conversation" ? "کپی کل گفت‌وگو" : "کپی کل متن";
    elements.copyFallback.hidden = true;
    if (!current) return;
    elements.copy.disabled = next === "conversation"
      ? !text(current.id) : !elements.transcript.value.trim();
  }

  function renderStatus(job) {
    const result = job.diarization;
    const ready = result?.status === "completed";
    const active = isActive(job);
    const eligible = Boolean(job.diarization_mode && job.media_available && !ready && !active);
    panel.hidden = !(eligible || result);
    $("#speaker-views").hidden = !ready;
    rawDownloadLabel.hidden = conversationDownloads.hidden = !ready;
    const single = resultLimit.value === "1";
    $("#speaker-result-limit-label").hidden = !eligible;
    start.hidden = !eligible || (!installed() && !single);
    setup.hidden = !eligible || installed() || single;
    const standalone = !batchId || batchId !== job.batch_id;
    progress.hidden = cancel.hidden = !active || !standalone;
    progress.value = result?.progress || 0;
    cancel.disabled = Boolean(result?.stage.startsWith("در حال لغو"));
    const message = result?.error ? `${result.stage}. ${result.error}`
      : active && standalone ? result.stage
        : eligible && !installed() && !single ? "برای تفکیک، ابتدا بستهٔ ۱۴۷٫۳ مگابایتی را نصب کنید."
          : eligible && job.diarization_mode === "retranscribe"
            ? "این نتیجه برای تفکیک به اجرای دوبارهٔ گویا نیاز دارد."
            : eligible && Number(resultLimit.value) > 1 ? "صداهای بیشتر از سقف انتخابی برای بازبینی علامت می‌خورند." : "";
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
    if (current?.id !== job.id) resultLimit.value = String(job.speaker_limit || 0);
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
        body: JSON.stringify({ retranscribe: job.diarization_mode === "retranscribe", speaker_limit: Number(resultLimit.value) }),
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

  function statistics(conversation) {
    const people = activeNames(conversation).map(person => ({ ...person, words: 0, seconds: 0, clips: [], samples: [] }));
    const byId = new Map(people.map(person => [person.id, person]));
    const lookup = id => byId.get(effectiveSpeaker(conversation, id));
    for (const row of conversation.rows) {
      const person = lookup(row.speaker);
      if (!person) continue;
      person.words += row.text.trim().split(/\s+/u).filter(Boolean).length;
      if (row.text.trim() && !row.flags.includes("overlap") && !row.flags.includes("reassigned")) person.samples.push(row);
    }
    for (const turn of conversation.turns || []) lookup(turn.speaker)?.clips.push(turn);
    for (const person of people) {
      let last = 0;
      for (const clip of person.clips.sort((a,b) => a.start-b.start)) {
        person.seconds += Math.max(0, clip.end - Math.max(last, clip.start));
        last = Math.max(last, clip.end);
      }
      const rank = (a,b) => (b.end-b.start) - (a.end-a.start);
      const best = person.samples.sort(rank).concat(person.clips.sort(rank));
      const choices = [];
      for (const clip of best) {
        if (clip.end <= clip.start || choices.some(c => Math.abs(c.start - clip.start) < 4)) continue;
        choices.push(clip);
        if (choices.length === 3) break;
      }
      person.samples = choices;
    }
    return people;
  }

  function updateSelection() {
    $("#speaker-selection").hidden = !selection.size;
    $("#speaker-selected-count").textContent = persianDigits.format(selection.size) + " ردیف انتخاب شد";
  }
  $("#speaker-unselect").onclick = () => {
    selection.clear();
    rows.querySelectorAll(".speaker-row-actions input").forEach(el => { el.checked = false; });
    updateSelection();
  };
  $("#speaker-assign").onclick = () => {
    if (!selection.size) return;
    const edits = Object.fromEntries([...selection].map(id => [id, { speaker: assigned.value || null }]));
    perform({ kind: "rows", rows: edits }, feedback);
  };

  const keep = $("#speaker-keep");
  const cards = $("#speaker-cards");
  const libraryMessage = $("#speaker-library-feedback");
  let stopSample;
  function previewSample(clip, button) {
    const player = elements.video.hidden ? elements.audio : elements.video;
    const playing = button.getAttribute("aria-pressed") === "true";
    stopSample?.();
    if (playing || player.hidden) return;
    const original = button.textContent;
    const done = () => {
      clearInterval(timer);
      player.removeEventListener("pause", done);
      player.pause();
      button.textContent = original;
      button.setAttribute("aria-pressed", "false");
      stopSample = null;
    };
    const timer = setInterval(() => {
      if (player.currentTime >= Math.min(clip.end + .1, clip.start + 5)) done();
    }, 70);
    stopSample = done;
    player.addEventListener("pause", done);
    button.textContent = "توقف";
    button.setAttribute("aria-pressed", "true");
    player.currentTime = Math.max(0, clip.start - .08);
    player.play().catch(() => {
      if (stopSample === done) done();
      setMessage(libraryMessage, "پخش نمونه ممکن نشد.");
    });
  }

  const chosen = () => [...cards.querySelectorAll("input:checked")].map(input => input.value);
  function previewMerge() {
    const selected = chosen();
    $("#speaker-selected-people").textContent = selected.length ?
      persianDigits.format(selected.length) + " نفر انتخاب شدند" : "";
    $("#speaker-bulk").hidden = selected.length < 2;
    const previous = keep.value;
    keep.replaceChildren();
    const all = states.get(current.id).data.conversation.speakers;
    for (const id of selected) keep.add(new Option(all.find(person => person.id === id).name, id));
    if (selected.includes(previous)) keep.value = previous;
    const others = all.filter(person => selected.includes(person.id) && person.id !== keep.value);
    $("#speaker-merge-preview").textContent = others.length ?
      "«" + others.map(p => p.name).join("»، «") + "» با نام «" + keep.selectedOptions[0].textContent + "» نمایش داده می‌شوند. متن و زمان‌ها حفظ می‌شوند." : "";
  }
  keep.onchange = previewMerge;
  async function openLibrary(preselected = []) {
    const job = current;
    const state = states.get(job.id);
    try {
      await flush(state);
      if (current !== job || view !== "conversation" || library.open) return;
      cards.replaceChildren();
      setMessage(libraryMessage, "");
      $("#speaker-add-name").value = "";
      const people = statistics(state.data.conversation);
      const total = people.reduce((sum, p) => sum+p.seconds, 0);
      $("#speaker-check-all").hidden = people.length < 2;
      let extra = false;
      for (const person of people.sort((a,b) => Boolean(b.words || b.manual)-Boolean(a.words || a.manual))) {
        if (!extra && !person.words && !person.manual) {
          extra = true;
          cards.append(node("strong", "صداهای بدون واژه · نیازمند بررسی"));
        }
        const card = node("div", "", "speaker-card");
        card.style.setProperty("--speaker-tone", tone(person.id));
        const label = node("label");
        const box = node("input");
        box.type = "checkbox";
        box.value = person.id;
        box.checked = preselected.includes(person.id);
        box.onchange = previewMerge;
        label.append(box, " ", node("bdi", person.name));
        const details = [persianDigits.format(person.words) + " واژه"];
        if (person.seconds) {
          details.push("مدت صدا ‎" + clock(person.seconds) + "‎", persianDigits.format(person.seconds*100/total) + "٪ از زمان گویندگان");
        }
        card.append(label, node("small", details.join(" · ")));
        const preview = node("div", "", "speaker-tools");
        if (job.media_available) person.samples.forEach((clip, idx) => {
          const play = node("button", "▶ نمونهٔ " + persianDigits.format(idx+1), "text-button");
          play.type = "button";
          play.setAttribute("aria-pressed", "false");
          play.title = clock(clip.start);
          play.onclick = () => previewSample(clip, play);
          preview.append(play);
        });
        card.append(preview);
        cards.append(card);
      }
      previewMerge();
      library.showModal();
    } catch (error) { setMessage(feedback, error.message); }
  }
  $("#speaker-manage").onclick = () => openLibrary();
  $("#speaker-check-all").onclick = () => {
    const boxes = cards.querySelectorAll("input");
    const check = chosen().length < boxes.length;
    boxes.forEach(box => { box.checked = check; });
    previewMerge();
  };
  $("#speaker-library-close").onclick = () => library.close();
  library.addEventListener("close", () => stopSample?.());
  $("#speaker-combine").onclick = () => {
    const speakers = chosen().filter(id => id !== keep.value);
    if (speakers.length && keep.value) perform({ kind: "merge", speakers, target: keep.value }, libraryMessage);
  };
  $("#speaker-add-form").onsubmit = event => {
    event.preventDefault();
    perform({ kind: "add", name: $("#speaker-add-name").value }, libraryMessage);
  };

  async function splitRow(state, row) {
    const cut = $("#speaker-cut");
    const message = $("#speaker-split-feedback");
    try {
      await flush(state);
      const response = await fetch(path(state.id) + "?row_words=" + encodeURIComponent(row.id), { cache: "no-store" });
      if (!response.ok) throw new Error("زمان‌بندی کلمات در دسترس نیست.");
      const { words, revision } = await response.json();
      if (current?.id !== state.id || view !== "conversation" || splitDialog.open) return;
      if (revision !== state.data.revision) throw new Error("گفت‌وگو تغییر کرده است. آن را دوباره باز کنید.");
      const join = list => list.map((w, i) => (i === 0 || w.join ? "" : " ") + w.text).join("");
      if (join(words) !== state.data.conversation.rows.find(r => r.id === row.id).text)
        throw new Error("جداسازی در مرز کلمه فقط روی ردیف با متن اصلی ممکن است.");
      setMessage(message, "");
      cut.replaceChildren();
      words.slice(1).forEach((w, i) => cut.add(new Option(persianDigits.format(i+2) + " · " + w.text, String(i+1))));
      cut.onchange = () => {
        $("#speaker-split-before").textContent = join(words.slice(0, Number(cut.value)));
        $("#speaker-split-after").textContent = join(words.slice(Number(cut.value)));
      };
      cut.onchange();
      $("#speaker-split-apply").onclick = () => perform({ kind: "split", row: row.id, offset: Number(cut.value) }, message);
      splitDialog.showModal();
    } catch (error) { setMessage(feedback, error.message); }
  }
  $("#speaker-split-close").onclick = () => splitDialog.close();

  function render(state) {
    if (current?.id !== state.id || view !== "conversation") return;
    const { conversation, plain_detached: detached } = state.data;
    $("#conversation-detached").hidden = !detached;
    selection.clear();
    updateSelection();
    renderPeople(conversation);
    const fragment = document.createDocumentFragment();
    rows.replaceChildren();
    for (const row of conversation.rows) {
      if (filter.checked && !requiresReview(state, row)) continue;
      const article = node("article", "", "speaker-row");
      article.dataset.row = row.id;
      fragment.append(article);
      renderRow(state, conversation, row, article);
    }
    if (!fragment.childElementCount) {
      fragment.append(node("p", filter.checked && conversation.rows.length
        ? "ردیف نیازمند بازبینی باقی نمانده است." : "متنی برای نمایش در گفت‌وگو وجود ندارد.", "field-hint"));
    }
    rows.append(fragment);
    updateReviewCount(state);
  }

  function renderPeople(conversation) {
    undo.hidden = !(conversation.can_undo ?? conversation.merges.length);
    redo.hidden = !conversation.can_redo;
    names.replaceChildren();
    options(assigned, conversation);
    const people = statistics(conversation);
    const named = people.filter(p => p.words);
    const extra = people.filter(p => !p.words && !p.manual);
    $("#speaker-summary").textContent = persianDigits.format(named.length) + " گوینده در متن" +
      (extra.length ? " · " + persianDigits.format(extra.length) + " صدای بدون واژه در مدیریت گویندگان" : "") +
      (conversation.speaker_limit > 1 ? " · سقف اولیه " + persianDigits.format(conversation.speaker_limit) + " نفر" : "");
    const suggestions = $("#speaker-suggestions");
    suggestions.replaceChildren();
    for (const pair of conversation.suggestions || []) {
      const first = named.find(p => p.id === pair.first);
      const second = named.find(p => p.id === pair.second);
      if (!first || !second) continue;
      const compare = node("button", "شنیدن و مقایسه", "text-button");
      compare.type = "button";
      compare.onclick = () => openLibrary([first.id, second.id]);
      const different = node("button", "دو نفر متفاوت‌اند", "text-button");
      different.type = "button";
      different.onclick = () => perform({ kind: "dismiss", pair }, feedback);
      suggestions.append(node("span", "صدای «" + first.name + "» و «" + second.name + "» شبیه است."), compare, different);
    }
    suggestions.hidden = !suggestions.childElementCount;
    for (const person of people.filter(p => p.words || p.manual)) {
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
  }

  function renderRow(state, conversation, row, article) {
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
      const actions = node("div", "", "speaker-row-actions");
      const mark = node("label");
      const checkbox = node("input");
      checkbox.type = "checkbox";
      checkbox.onchange = () => {
        if (checkbox.checked) selection.add(row.id); else selection.delete(row.id);
        updateSelection();
      };
      mark.append(checkbox, " انتخاب");
      actions.append(mark);
      if (conversation.can_split && row.word_count > 1) {
        const split = node("button", "تقسیم جمله", "text-button");
        split.type = "button";
        split.onclick = () => splitRow(state, row);
        actions.append(split);
      }
      controls.append(actions);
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
        const reason = row.flags.includes("limit") ? "بیش از سقف انتخابی"
          : row.flags.includes("reassigned") ? "بازبینی خودکار انتساب"
          : row.flags.includes("overlap") ? "هم‌پوشانی صداها"
          : row.flags.includes("unassigned") ? "گوینده نامشخص" : "انتساب نامطمئن";
        label.append(check, ` ${reason} · بررسی شد`);
        check.onchange = () => patchRow(state, row.id, { reviewed: check.checked }, 0);
        article.append(label);
      }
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
            if (!requiresReview(state, row)) {
              rows.querySelector(`[data-row="${CSS.escape(id)}"]`)?.remove();
              selection.delete(id);
              updateSelection();
            }
          }
          updateReviewCount(state);
          renderPeople(state.data.conversation);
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
      updateResultActions(current);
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
      if (library.open) library.close();
      if (splitDialog.open) splitDialog.close();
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
  redo.onclick = () => perform({ kind: "redo" }, feedback);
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
    saveAll: async () => {
      if ((manager.open && managerName.value !==
          states.get(current?.id)?.data.conversation.speakers.find(p => p.id === activeSpeaker)?.name) ||
          (library.open && $("#speaker-add-name").value.trim())) {
        throw new Error("نام گوینده هنوز ثبت نشده است. ابتدا آن را ذخیره کنید یا پنجرهٔ ویرایش را ببندید.");
      }
      await Promise.all([...states.values()].map(flush));
    },
    text,
    forget(id) {
      clearTimeout(states.get(id)?.timer);
      states.delete(id);
    },
  };
}
