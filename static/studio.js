(() => {
  const search = document.getElementById("history-search");
  if (search) {
    for (const id of ["history-list", "direct-history-list"]) {
      const list = document.getElementById(id);
      if (!list) continue;
      const empty = document.createElement("p");
      empty.className = "filter-empty";
      empty.setAttribute("role", "status");
      empty.textContent = "موردی با این مشخصات پیدا نشد.";
      list.after(empty);
      const sync = () => {
        empty.hidden = !list.childElementCount || Boolean(list.querySelector("li:not([hidden])"));
      };
      new MutationObserver(sync).observe(list, { childList:true, attributes:true, subtree:true, attributeFilter:["hidden"] });
      sync();
    }
  }
  document.addEventListener("keydown", event => {
    if (event.defaultPrevented || event.isComposing || event.altKey || !(event.ctrlKey || event.metaKey)) return;
    if (document.querySelector("dialog[open]")) return;
    if (event.code === "Comma" && window.openSettingsSection) {
      event.preventDefault();
      window.openSettingsSection("models");
    } else if (event.code === "KeyF" && search?.getClientRects().length) {
      event.preventDefault();
      search.focus();
      search.select();
    }
  });
})();