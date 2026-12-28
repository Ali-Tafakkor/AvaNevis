// The server renders the saved mode before the first paint. Desktop ports change
// between launches, so this preference belongs to the profile, not localStorage.
(() => {
  const root = document.documentElement;
  const system = matchMedia("(prefers-color-scheme: dark)");
  const meta = document.querySelector('meta[name="theme-color"]');
  let saved = root.dataset.themeMode || "auto";
  let saving = false;
  function paint(mode) {
    const theme = mode === "auto" ? (system.matches ? "dark" : "light") : mode;
    const changed = theme !== root.dataset.theme;
    root.dataset.theme = theme;
    root.dataset.themeMode = mode;
    meta.content = theme === "dark" ? "#112a32" : "#ffffff";
    for (const button of document.querySelectorAll("[data-theme-choice]")) {
      button.setAttribute("aria-pressed", String(mode === button.dataset.themeChoice));
    }
    if (changed) {
      window.chrome?.webview?.postMessage?.("theme-" + theme);
      window.dispatchEvent(new Event("ava-theme"));
    }
  }
  paint(saved);
  system.addEventListener("change", () => paint(root.dataset.themeMode));
  document.addEventListener("DOMContentLoaded", () => {
    paint(saved);
    const status = document.getElementById("theme-status");
    for (const button of document.querySelectorAll("[data-theme-choice]")) {
      button.addEventListener("click", async () => {
        if (root.dataset.themeMode === button.dataset.themeChoice) return;
        paint(button.dataset.themeChoice);
        if (status) status.textContent = "";
        // Keep the preview responsive but serialize writes so the last choice wins.
        if (saving) return;
        saving = true;
        try {
          while (saved !== root.dataset.themeMode) {
            const mode = root.dataset.themeMode;
            try {
              const result = await fetch("/api/theme", {
                method: "POST", headers: {"Content-Type":"application/json"},
                body: JSON.stringify({theme:mode}), keepalive: true
              });
              if (!result.ok || (await result.json()).theme !== mode) throw new Error();
              saved = mode;
            } catch {
              if (root.dataset.themeMode !== mode) continue;
              paint(saved);
              if (status) status.textContent = "ظاهر ذخیره نشد. دوباره تلاش کنید.";
            }
          }
        } finally { saving = false; }
      });
    }
  });
})();