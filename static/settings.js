(() => {
  const drawer = document.getElementById("models");
  if (!drawer) return;

  const get = id => document.getElementById(id);
  const links = [...drawer.querySelectorAll("[data-settings-section]")];
  const search = get("settings-search");
  const clear = get("settings-clear");
  const results = get("settings-results");
  const matches = get("settings-matches");
  const count = new Intl.NumberFormat("fa-IR");
  const panels = new Map(links.map(link => [link.dataset.settingsSection, link]));
  let current = "models";

  function clearSearch() {
    search.value = "";
    clear.hidden = results.hidden = true;
    drawer.classList.remove("searching");
  }

  function activate(key) {
    const link = panels.get(key);
    if (!link) return;
    clearSearch();
    for (const item of links) {
      item.parentElement.open = item === link;
      if (item === link) item.setAttribute("aria-current", "page");
      else item.removeAttribute("aria-current");
    }
    current = key;
    if (drawer.open) link.scrollIntoView({ block: "nearest", inline: "nearest" });
  }

  // Existing deep links (e.g. the update toast) can still open their native disclosure.
  window.openSettingsSection = key => {
    activate(key);
    if (!drawer.open) drawer.showModal();
    const link = panels.get(current);
    link.scrollIntoView({ block: "nearest", inline: "nearest" });
    get(link.getAttribute("aria-controls")).scrollTop = 0;
  };
  for (const button of document.querySelectorAll("[data-open-models]")) {
    button.addEventListener("click", () => activate("models"));
  }
  links.forEach((link, index) => {
    const key = link.dataset.settingsSection;
    link.addEventListener("click", event => {
      event.preventDefault();
      activate(key);
    });
    link.parentElement.addEventListener("toggle", () => {
      if (link.parentElement.open && current !== key) activate(key);
    });
    link.addEventListener("keydown", event => {
      const offset = { ArrowDown: 1, ArrowUp: -1, ArrowLeft: 1, ArrowRight: -1 }[event.key];
      if (!offset) return;
      event.preventDefault();
      const neighbor = links[(index + offset + links.length) % links.length];
      neighbor.focus();
      activate(neighbor.dataset.settingsSection);
    });
  });
  drawer.addEventListener("close", clearSearch);
  activate("models");

  // Index only authored labels. Never include local paths, errors or report contents.
  const normalize = value => value.toLowerCase().normalize("NFKC").replace(/[يى]/g, "ی")
    .replace(/ك/g, "ک").replace(/[إأآ]/g, "ا").replace(/[ۀة]/g, "ه")
    .replace(/[\u064b-\u065f\u200c\u200dـ]/g, "").replace(/[-_]/g, " ").trim();
  const index = [...drawer.querySelectorAll("[data-setting]")].map(target => {
    const link = target.closest(".settings-category").querySelector("[data-settings-section]");
    const section = link.textContent.trim();
    const label = target.dataset.setting;
    return {
      target, label, section, key: link.dataset.settingsSection,
      title: normalize(label),
      terms: normalize([label, section, target.dataset.keywords].join(" ")).replace(/\s+/g, "")
    };
  });

  function selectResult({key, target}) {
    // A settings rollback can renew a select with the same accessible label.
    if (!target.isConnected && target.id) target = get(target.id);
    if (!target) return;
    activate(key);
    const category = target.closest(".settings-category");
    for (let parent = target; parent !== category; parent = parent.parentElement) {
      if (parent.tagName === "DETAILS") parent.open = true;
    }
    const control = target.matches("button, select") ? target :
      target.querySelector('summary, [aria-pressed="true"], button, select');
    if (!control) target.tabIndex = -1;
    (control || target).focus({preventScroll: true});
    target.scrollIntoView({block: "nearest"});
  }

  function filter() {
    const query = normalize(search.value);
    if (!query) { clearSearch(); return; }
    drawer.classList.add("searching");
    results.hidden = clear.hidden = false;
    const words = query.split(/\s+/);
    const found = index.filter(entry => words.every(word => entry.terms.includes(word)))
      .sort((a, b) => Number(b.title.includes(query)) - Number(a.title.includes(query)));
    get("settings-results-title").textContent = found.length ?
      `${count.format(found.length)} نتیجه در تنظیمات` : "نتیجه‌ای پیدا نشد";
    get("settings-empty").hidden = !!found.length;
    const list = document.createDocumentFragment();
    for (const item of found) {
      const button = document.createElement("button");
      button.type = "button";
      const group = document.createElement("small");
      group.textContent = item.section;
      button.append(item.label, group);
      button.addEventListener("click", () => selectResult(item));
      list.append(button);
    }
    matches.replaceChildren(list);
    results.scrollTop = 0;
  }

  search.addEventListener("input", filter);
  clear.addEventListener("click", () => { clearSearch(); search.focus(); });
  drawer.addEventListener("keydown", event => {
    if (event.isComposing || event.defaultPrevented) return;
    if ((event.ctrlKey || event.metaKey) && event.code === "KeyF") {
      event.preventDefault();
      search.focus();
      search.select();
    } else if (event.key === "Escape" && !results.hidden) {
      event.preventDefault();
      clearSearch();
      search.focus();
    } else if (!results.hidden && event.target === search) {
      if (event.key === "Enter") {
        event.preventDefault();
        matches.firstElementChild?.click();
      }
      if (event.key === "ArrowDown" || event.key === "ArrowUp") {
        event.preventDefault();
        (event.key === "ArrowDown" ? matches.firstElementChild : matches.lastElementChild)?.focus();
      }
    } else if (matches.contains(event.target) && ["ArrowDown", "ArrowUp"].includes(event.key)) {
      event.preventDefault();
      const next = event.key === "ArrowDown" ? event.target.nextElementSibling : event.target.previousElementSibling;
      (next || search).focus();
    }
  });

  drawer.querySelector("[data-go-to-performance]")?.addEventListener("click", () => {
    const item = index.find(entry => entry.target.id === "goya-performance");
    if (item) selectResult(item);
  });
  get("settings-direct")?.addEventListener("click", () => {
    drawer.close();
    get("open-direct-typing").click();
    get("open-direct-typing").focus();
  });

  const list = drawer.querySelector(".model-list");
  function syncGoya() {
    const english = list.querySelector('[data-model="tinyasr-en-fa"]');
    if (!english) return;
    get("goya-english-installed").hidden = english.dataset.ready !== "true";
    if (get("goya-base").value === "tinyasr-fa" && list.querySelector('[data-model="tinyasr-fa"][data-ready="true"]')) {
      list.querySelector('[data-installed="tinyasr-en-fa"]').hidden = false;
    }
  }
  window.addEventListener("models-changed", syncGoya);
  window.addEventListener("goya-base-changed", syncGoya);
  function showInstalled() {
    const installed = [...list.children].filter(row => row.querySelector("[data-installed]:not([hidden])")).length;
    get("settings-model-count").textContent = `${count.format(installed)} از ${count.format(list.children.length)} مدل نصب شده`;
  }
  new MutationObserver(showInstalled).observe(list, {subtree: true, attributes: true, attributeFilter: ["hidden"]});
  showInstalled();

  const permissions = get("permissions-dialog");
  if (permissions) {
    function showLastCheck() {
      get("settings-mic-status").textContent = ({
        granted: "در آخرین بررسی، میکروفون در دسترس بود.",
        denied: "در آخرین بررسی، دسترسی به میکروفون مسدود بود."
      })[permissions.dataset.microphone] || "میکروفون هنوز بررسی نشده است.";
    }
    permissions.addEventListener("close", showLastCheck);
    showLastCheck();
  }
})();
