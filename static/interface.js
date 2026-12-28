(() => {
  const help = document.querySelector("#help-dialog");
  document.querySelector("#open-help").addEventListener("click", () => help.showModal());

  const drawer = document.querySelector("#models");
  if (drawer) {
    function openModels() {
      if (!drawer.open) drawer.showModal();
    }
    for (const button of document.querySelectorAll("[data-open-models]")) {
      button.addEventListener("click", openModels);
    }
    function openLegacyModelLink() {
      if (location.hash !== "#models") return;
      const url = new URL(location.href);
      url.hash = "";
      history.replaceState(history.state, "", url);
      openModels();
    }
    window.addEventListener("hashchange", openLegacyModelLink);
    openLegacyModelLink();

    function onBackdrop(event) {
      if (event.target !== drawer) return false;
      const rect = drawer.getBoundingClientRect();
      return event.clientX < rect.left || event.clientX > rect.right
        || event.clientY < rect.top || event.clientY > rect.bottom;
    }
    let pressedBackdrop = false;
    drawer.addEventListener("pointerdown", (event) => { pressedBackdrop = onBackdrop(event); });
    drawer.addEventListener("click", (event) => {
      if (pressedBackdrop && onBackdrop(event)) drawer.close();
      pressedBackdrop = false;
    });
  }

  const confirmation = document.querySelector("#confirm-dialog");
  window.confirmAction = (message, label) => new Promise((resolve) => {
    if (confirmation.open) {
      resolve(false);
      return;
    }
    confirmation.returnValue = "";
    confirmation.querySelector("#confirm-text").textContent = message;
    confirmation.querySelector("#confirm-submit").textContent = label;
    confirmation.addEventListener("close", () => resolve(confirmation.returnValue === "confirm"), { once: true });
    try { confirmation.showModal(); }
    catch { resolve(false); }
  });
})();
