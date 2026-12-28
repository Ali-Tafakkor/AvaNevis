// The tabs share a single editor. Unmounting releases its audio player, but
// never cancels a server job or removes a history item.
function createWorkspaces() {
  const tabs = $("#workspace-tabs"), picker = $("#workspace-picker");
  const opener = $("#open-workspaces"), reader = $("#workspace-panel");
  const docs = new Map(), positions = new Map();
  const archive = $("#batch-archive");
  let active, section = "conversion", sequence = 0, noticeTimer, transition = 0;
  let lastView, writing = Promise.resolve(), archiveRequest, archiveTimer;
  const valid = id => typeof id === "string" && /^[a-f0-9]{32}$/.test(id);

  function notice(message) {
    clearTimeout(noticeTimer);
    const el = $("#workspace-notice");
    setMessage(el, message);
    noticeTimer = setTimeout(() => setMessage(el,""), 4800);
  }

  function remember() {
    const current = section === "workspaces" && active;
    const value = {batch: current?.batch || null, job: current?.job || null};
    const url = new URL(location.href);
    for (const [key,id] of Object.entries(value)) {
      if (id) url.searchParams.set(key,id);
      else url.searchParams.delete(key);
    }
    // Keep only identifiers in browser history. No transcript, title or local path.
    const state = {open:[...docs.values()].map(({batch,job})=>({batch,job}))};
    try { history.replaceState(state,"",url); } catch { /* private browser */ }
    if (!opener) return;
    const body = JSON.stringify(value);
    if (lastView === body) return;
    lastView = body;
    writing = writing.then(async () => {
      if (lastView !== body) return;
      const response = await fetch("/api/workspace", {
        method:"PUT", headers:{"Content-Type":"application/json"}, body, keepalive:true
      });
      if (!response.ok) throw new Error();
    }).catch(() => {
      if (lastView === body) lastView = null;
    });
  }

  function showSection(next) {
    if (next === "workspaces" && !active) next = "conversion";
    const switching = section !== next;
    if (switching) {
      if (active && section === "workspaces") active.pageY = scrollY;
      for (const player of document.querySelectorAll("main audio, main video")) player.pause();
    }
    section = next;
    for (const [key,id,button] of [
      ["conversion","conversion-content","open-conversion"], ["direct","direct-typing","open-direct-typing"],
      ["history","history-page","open-history"], ["workspaces","workspaces","open-workspaces"]
    ]) {
      const area = document.getElementById(id);
      if (area) area.hidden = next !== key;
      document.getElementById(button)?.setAttribute("aria-pressed", String(next === key));
    }
    if (switching) window.scrollTo(0, next === "workspaces" && active ? active.pageY || 0 : 0);
    if (section === "history") window.dispatchEvent(new Event("history-view-open"));
    else window.dispatchEvent(new Event("typing-view-hidden"));
    if (next === "workspaces") {
      reader.setAttribute("aria-labelledby",active.button.id);
      reveal(active);
    }
    remember();
  }

  function reveal(doc) {
    if (section !== "workspaces") return;
    const edge = tabs.getBoundingClientRect(), box = doc.node.getBoundingClientRect();
    if (box.left < edge.left) tabs.scrollLeft += box.left - edge.left - 4;
    else if (box.right > edge.right) tabs.scrollLeft += box.right - edge.right + 4;
  }
  function overflow() {
    picker.parentElement.hidden = docs.size < 2 || tabs.scrollWidth <= tabs.clientWidth + 2;
  }
  new ResizeObserver(() => {
    overflow();
    if (active) reveal(active);
  }).observe(tabs);

  function update(doc) {
    const count = doc.count || 1, title = doc.title || (doc.batch ? "صف تبدیل" : "فایل");
    const label = count > 1 ? title + " و " + persianDigits.format(count-1) + " فایل دیگر" : title;
    const full = label + (doc.busy ? " · در حال پردازش" : "");
    doc.node.dataset.kind = count>1 ? "batch" : "file";
    doc.node.dataset.busy = String(Boolean(doc.busy));
    doc.node.querySelector("bdi").textContent = title;
    doc.node.querySelector(".tab-total").textContent = count>1 ? persianDigits.format(count) : "";
    doc.button.title = doc.option.textContent = full;
    doc.button.setAttribute("aria-label",full);
    doc.close.title = doc.busy ? "بستن زبانه و ادامه پردازش" : "بستن زبانه بدون حذف فایل";
    doc.close.setAttribute("aria-label","بستن زبانه " + label);
    overflow();
  }

  function sync() {
    if (opener) {
      opener.hidden = !docs.size;
      $("#open-count").textContent = persianDigits.format(docs.size);
    }
    for (const doc of docs.values()) {
      const selected = doc === active;
      doc.button.setAttribute("aria-selected",String(selected));
      doc.close.tabIndex = doc.button.tabIndex = selected ? 0 : -1;
      doc.option.selected = selected;
    }
    overflow();
  }
  function make(batch, job, title) {
    const key = batch ? "batch:"+batch : "job:"+job;
    if (docs.has(key)) return docs.get(key);
    const node = $("#tab-template").content.firstElementChild.cloneNode(true);
    const button = node.querySelector("[role=tab]"), close = node.querySelector(".close-tab");
    const option = new Option("",key);
    picker.add(option);
    button.id = "file-tab-" + (++sequence);
    const doc = {key,batch,job,title,node,button,close,option,members:new Set()};
    docs.set(key,doc);
    button.onclick = () => select(doc);
    close.onclick = () => dismiss(doc);
    button.onkeydown = event => {
      const list = [...docs.values()], i = list.indexOf(doc);
      const keys = {ArrowLeft:(i+1)%list.length, ArrowRight:(i+list.length-1)%list.length, Home:0, End:list.length-1};
      if (Object.hasOwn(keys,event.key)) {
        event.preventDefault();
        const target = list[keys[event.key]];
        target.button.focus({preventScroll:true});
        reveal(target);
      } else if (event.key === "Delete") {
        event.preventDefault();
        dismiss(doc);
      }
    };
    tabs.append(node);
    update(doc);
    sync();
    return doc;
  }

  function capture() {
    if (!active || !displayedResult) return;
    const player = [elements.audio,elements.video].find(el=>el && !el.hidden);
    positions.set(displayedResult.id,{
      time:player?.currentTime || 0, scroll:elements.transcript.scrollTop,
      cursor:elements.transcript.selectionStart, conversation:speakerReview?.inConversation(),
      filter:$("#speaker-filter")?.checked
    });
  }

  async function saveBeforeSwitch() {
    const id = displayedResult?.id;
    if (!id) return;
    await saveTranscript(id);
    await speakerReview?.save(id);
  }

  function restore(job) {
    const state = positions.get(job.id);
    if (!state) return;
    const player = [elements.audio,elements.video].find(el=>el && !el.hidden);
    if (player && state.time) player.currentTime = state.time;
    elements.transcript.setSelectionRange(state.cursor,state.cursor);
    elements.transcript.scrollTop = state.scroll;
    if (state.conversation && !$("#speaker-views")?.hidden) {
      $("#speaker-filter").checked = state.filter;
      $("#view-conversation").click();
    }
  }

  async function select(doc, batch = null, job = doc.job, focus = true, force = false) {
    if (!doc || !docs.has(doc.key)) return;
    const token = ++transition;
    if (doc !== active || job !== active.job || force) {
      try { await saveBeforeSwitch(); }
      catch (error) { notice(error.message); sync(); return; }
      if (token !== transition || !docs.has(doc.key)) return;
      capture();
      active = doc;
      active.job = job;
      setMessage($("#workspace-error"),"");
      showSection("workspaces");
      sync();
      openBatch(doc.batch, batch, job);
      refreshArchive();
      window.scrollTo(0,0);
    } else showSection("workspaces");
    if (focus && !$("dialog[open]")) doc.button.focus({preventScroll:true});
    reveal(doc);
  }

  function drop(doc) {
    docs.delete(doc.key);
    doc.node.remove();
    doc.option.remove();
    if (doc.job) positions.delete(doc.job);
    for (const id of doc.members) positions.delete(id);
  }

  async function dismiss(doc, deleted = false) {
    if (!doc || !docs.has(doc.key)) return;
    if (doc !== active) {
      drop(doc); sync(); remember(); if (active) reveal(active);
      if (section === "workspaces") active?.button.focus({preventScroll:true});
    } else {
      const token = ++transition;
      if (!deleted) {
        try { await saveBeforeSwitch(); }
        catch(error) { setMessage($("#workspace-error"),error.message); return; }
      }
      if (token !== transition) return;
      const list = [...docs.values()], i = list.indexOf(doc);
      const neighbor = list[i+1] || list[i-1];
      drop(doc);
      active = neighbor;
      sync();
      if (neighbor) {
        openBatch(neighbor.batch, null, neighbor.job);
        if (section === "workspaces") {
          reader.setAttribute("aria-labelledby",neighbor.button.id);
          neighbor.button.focus({preventScroll:true});
          reveal(neighbor);
          window.scrollTo(0,0);
        }
        remember();
      } else {
        openBatch(null);
        if (section === "workspaces") {
          showSection("conversion");
          if (!$("#live-card") || $("#live-card").hidden) elements.drop.focus({preventScroll:true});
          else $("#open-conversion")?.focus();
        } else remember();
      }
    }
    if (doc.busy && !deleted) notice("پردازش ادامه دارد. صف را از «تاریخچه» دوباره باز کنید.");
  }

  function openJob(job) {
    const title = job.title || job.history_title || job.original_name;
    const existing = [...docs.values()].find(doc => doc.job === job.id || doc.members.has(job.id) ||
      (job.batch_id && doc.batch === job.batch_id));
    return select(existing || make(null, job.id, title),null,job.id);
  }

  function openQueue(id, data = null, title = null) {
    const doc = make(id, null, title || data?.jobs?.[0]?.original_name);
    return select(doc,data);
  }

  async function retryQueue(batch,id) {
    const source = active;
    const queue = make(batch,id,source?.title);
    await select(queue,null,id,true,true);
    if (source && source !== queue && active === queue && !source.batch && source.job === id)
      await dismiss(source,true);
  }

  function choose(job) {
    if (!active) return;
    active.job = job.id;
    if (!active.batch || active.count === 1) {
      active.title = job.history_title || job.title || job.original_name || active.title;
      update(active);
    }
    remember();
  }

  function queueInfo(batch, busy) {
    if (batch.id !== active?.batch || !batch.jobs.length) return;
    active.members = new Set(batch.jobs.map(job => job.id));
    const first = batch.jobs[0];
    const title = first.history_title || first.original_name;
    if (busy === active.busy && active.count === batch.jobs.length && title === active.title) return;
    Object.assign(active, {title, busy, count:batch.jobs.length});
    update(active);
  }

  function rename(id,title) {
    for (const doc of docs.values()) {
      if ((doc.job === id && (!doc.batch || doc.count===1)) || doc.members.values().next().value === id) {
        doc.title = title;
        update(doc);
      }
    }
    const row = queueRows.get(id)?.closest("li").querySelector("strong");
    if (row) row.title = row.textContent = title;
  }

  async function removedJob(id,batch) {
    positions.delete(id);
    for (const doc of [...docs.values()]) {
      if (doc.job !== id && (!batch || doc.batch !== batch) && !doc.members.has(id)) continue;
      if (!doc.batch || (doc.members.size === 1 && doc.members.has(id))) {
        await dismiss(doc,true);
      } else {
        doc.members.delete(id);
        if (doc.job === id) doc.job = null;
        if (doc === active) {
          openBatch(doc.batch,null,doc.job);
          remember();
        }
      }
    }
    refreshArchive();
  }

  function queueFilter() {
    if (!archive) return;
    const normalize = s => s.toLowerCase().replace(/ي/g,"ی").replace(/ك/g,"ک");
    const q = normalize($("#history-search").value.trim());
    const rows = $("#archive-rows");
    archive.hidden = !["all","file"].includes($("#history-filter").value);
    for (const row of rows.children) row.hidden = !normalize(row.textContent).includes(q);
    if (rows.childElementCount) $("#archive-status").textContent = rows.querySelector("li:not([hidden])") ? "" : "صفی پیدا نشد.";
  }

  async function refreshArchive() {
    if (!archive) return;
    clearTimeout(archiveTimer);
    const list = $("#archive-rows"), status = $("#archive-status");
    const visible = archive.open && section === "history";
    if (!visible && ![...docs.values()].some(d => d.batch && d !== active && (d.busy || !d.title))) return;
    archiveRequest?.abort();
    const request = archiveRequest = new AbortController();
    try {
      if (visible && !list.children.length) status.textContent = "در حال دریافت صف‌ها…";
      const r = await fetch("/api/batches", {signal:request.signal,cache:"no-store"});
      if (!r.ok) throw new Error();
      const rows = await r.json();
      if (request.signal.aborted) return;
      const keep = new Set();
      let cursor = list.firstElementChild;
      for (const row of rows) {
        const doc = docs.get("batch:"+row.id);
        if (doc && doc !== active) {
          Object.assign(doc, {title:row.title,count:row.count,busy:row.active>0});
          update(doc);
        }
        if (!visible) continue;
        keep.add(row.id);
        let item = document.getElementById("archive-"+row.id);
        if (!item) {
          item = document.createElement("li");
          item.className = "queue-row";
          item.id = "archive-"+row.id;
          const link=document.createElement("button");
          link.className="text-button history-title";
          link.type="button";
          link.dir="auto";
          link.onclick=()=>openQueue(row.id,null,link.textContent);
          item.append(link,document.createElement("small"));
        }
        item.firstChild.textContent = row.title;
        const date = new Date(row.created_at);
        const info = Number.isFinite(date.getTime()) ? date.toLocaleDateString("fa-IR") + " · " : "";
        item.lastChild.textContent = info + persianDigits.format(row.done) + " از " + persianDigits.format(row.count) + " فایل تبدیل شد" + (row.active ? " · در حال پردازش" : "");
        if (item !== cursor) list.insertBefore(item, cursor);
        cursor = item.nextElementSibling;
      }
      if (visible) {
        for (const item of [...list.children]) if (!keep.has(item.id.slice(8))) item.remove();
        status.textContent=rows.length ? "" : "هنوز صفی برای تبدیل فایل ایجاد نشده است.";
        queueFilter();
      }
      elements.lastBatch.hidden = !rows.length;
      if (rows.length) elements.lastBatch.href = "?batch="+rows[0].id;
      if (rows.some(row=>row.active)) archiveTimer=setTimeout(refreshArchive,3000);
    } catch {
      if (!request.signal.aborted && visible) status.textContent="صف‌ها دریافت نشدند. این بخش را دوباره باز کنید.";
    }
  }

  async function restoreLabels() {
    // A page reload restores only IDs. Fetch the labels in one metadata request
    // without loading the text or media of inactive documents.
    const missing = [...docs.values()].filter(d => d !== active && !d.batch && !d.title);
    if (!missing.length || !opener) return;
    try {
      const response = await fetch("/api/history", {cache:"no-store"});
      if (!response.ok) return;
      const titles = new Map((await response.json()).map(j => [j.id,j.title || j.original_name]));
      for (const doc of missing) {
        if (docs.get(doc.key) !== doc || doc === active || doc.title || !titles.has(doc.job)) continue;
        doc.title = titles.get(doc.job);
        update(doc);
      }
      if (active) reveal(active);
    } catch { /* Selecting a tab will load its title along with the result. */ }
  }

  function restoreAddress() {
    const params=new URLSearchParams(location.search);
    const batch=valid(params.get("batch")) ? params.get("batch") : null;
    const job=valid(params.get("job")) ? params.get("job") : null;
    const saved=history.state?.open;
    if (Array.isArray(saved)) {
      for (const item of saved) {
        const b=valid(item?.batch) ? item.batch : null, j=valid(item?.job) ? item.job : null;
        if (b || j) make(b,j);
      }
    }
    active = batch || job ? make(batch,job) : docs.values().next().value;
    sync();
    if (batch || job) showSection("workspaces");
    else showSection("conversion");
    openBatch(active?.batch || null,null,active?.job || null);
    if (docs.size > 1) {
      restoreLabels();
      refreshArchive();
    }
  }

  opener?.addEventListener("click", () => { if (active) showSection("workspaces"); });
  picker.onchange = () => select(docs.get(picker.value));
  elements.lastBatch.onclick = event => {
    if (event.ctrlKey || event.metaKey || event.shiftKey) return;
    event.preventDefault();
    const id = new URL(elements.lastBatch.href).searchParams.get("batch");
    if (valid(id)) openQueue(id);
  };
  if (archive) {
    archive.ontoggle = refreshArchive;
    $("#history-search").addEventListener("input",queueFilter);
    $("#history-filter").addEventListener("change",queueFilter);
    window.addEventListener("history-view-open",refreshArchive);
    window.addEventListener("history-changed",refreshArchive);
  }
  return {
    showSection, openQueue, openJob, retryQueue, queueInfo, choose, rename, capture, restore, notice, removedJob,
    restoreAddress, saveBeforeSwitch, refreshArchive, get active(){return active;},
    closeBatch(id) { return dismiss(docs.get("batch:"+id),true); },
    saved:() => writing,
  };
}
