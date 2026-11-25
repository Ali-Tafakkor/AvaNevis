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
    confirmation.showModal();
  });

  const grain = document.createElement("canvas");
  grain.width = 128;
  grain.height = 128;
  const grainContext = grain.getContext("2d");
  if (grainContext) {
    const pixels = grainContext.createImageData(grain.width, grain.height);
    for (let index = 0; index < pixels.data.length; index += 4) {
      pixels.data[index] = 255;
      pixels.data[index + 1] = 255;
      pixels.data[index + 2] = 255;
      pixels.data[index + 3] = Math.floor(Math.random() ** 3 * 24);
    }
    grainContext.putImageData(pixels, 0, 0);
    document.querySelector(".background-grain").style.backgroundImage = `url(${grain.toDataURL()})`;
  }

  const wave = document.querySelector(".background-wave");
  const context = wave.getContext("2d");
  if (!context) return;
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)");
  let width = 0;
  let height = 0;
  let frame = 0;
  let lastDraw = 0;
  const bands = [
    { level: 0.13, swell: 0.046, count: 2.0, direction: 1 },
    { level: 0.28, swell: 0.062, count: 1.6, direction: -1 },
    { level: 0.45, swell: 0.058, count: 2.3, direction: 1 },
    { level: 0.62, swell: 0.064, count: 1.7, direction: -1 },
    { level: 0.79, swell: 0.068, count: 2.1, direction: 1 },
    { level: 0.94, swell: 0.037, count: 1.9, direction: -1 },
  ];

  function draw(time) {
    if (!width || !height) return;
    const phase = time / 3500;
    context.clearRect(0, 0, width, height);
    for (const [index, band] of bands.entries()) {
      for (let strand = 0; strand < 3; strand++) {
        context.beginPath();
        context.strokeStyle = strand === 1 ? "rgba(192, 230, 253, 0.31)" : "rgba(128, 170, 211, 0.19)";
        context.lineWidth = strand === 1 ? 1.2 : 1;
        for (let x = 0; x <= width + 8; x += 8) {
          const ratio = x / width;
          const envelope = 0.28 + 0.72 * Math.sin(Math.PI * ratio) ** 2;
          const swing = Math.sin(ratio * Math.PI * 2 * band.count - phase * band.direction + index + strand * 0.42)
            + 0.22 * Math.sin(ratio * 29 + phase * 0.65 - index);
          const y = height * (band.level + (strand - 1) * 0.012 + envelope * swing * band.swell);
          if (x === 0) context.moveTo(x, y);
          else context.lineTo(x, y);
        }
        context.stroke();
      }
    }
  }

  function animate(time) {
    if (time - lastDraw >= 30) {
      draw(time);
      lastDraw = time;
    }
    frame = window.requestAnimationFrame(animate);
  }

  function resize() {
    width = wave.clientWidth;
    height = wave.clientHeight;
    if (!width || !height) return;
    const scale = Math.min(window.devicePixelRatio || 1, 1.5);
    wave.width = Math.round(width * scale);
    wave.height = Math.round(height * scale);
    context.setTransform(scale, 0, 0, scale, 0, 0);
    draw(reduced.matches ? 0 : performance.now());
  }

  function updateMotion() {
    window.cancelAnimationFrame(frame);
    if (document.hidden) return;
    if (reduced.matches) draw(0);
    else frame = window.requestAnimationFrame(animate);
  }

  resize();
  updateMotion();
  window.addEventListener("resize", resize);
  reduced.addEventListener("change", updateMotion);
  document.addEventListener("visibilitychange", updateMotion);
})();
