// A bounded, transparent waveform. Only draw while its host is on screen.
(() => {
  const canvas = document.querySelector(".background-wave");
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  const control = document.querySelector("#wave-mode");
  const status = document.querySelector("#wave-status");
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  const lite = canvas.dataset.quality === "light";
  const slot = canvas.parentElement;
  const progress = document.querySelector("#progress-card");
  const live = document.querySelector("#live-card");
  const visible = el => el && !el.closest("[hidden]");
  function place() {
    const target = visible(live) ? live : visible(progress) ? progress : slot;
    if (canvas.parentElement !== target) target.prepend(canvas);
  }
  const state = new MutationObserver(place);
  for (const el of [progress, live, document.querySelector("#workspaces"), document.querySelector("#conversion-content")])
    if (el) state.observe(el, {attributes:true, attributeFilter:["hidden"]});
  place();
  let width, height, phase = 0, speed = 1, frame, last, expensive = 0, slow = false, onscreen = false;
  function draw() {
    if (!width || !height) return;
    ctx.clearRect(0,0,width,height);
    if (canvas.dataset.mode === "off") return;
    const dark = document.documentElement.dataset.theme === "dark";
    const count = lite ? 11 : 22;
    const steps = lite ? 84 : 158;
    const mid = height * .51;
    const sin = Math.sin;
    // The paths meet at the central audio file, leaving a quiet area for its label.
    for (let j = 0; j < count; j++) {
      const t = j / (count - 1);
      const gradient = ctx.createLinearGradient(0,0,width,0);
      const hue = 163 + t * 32;
      gradient.addColorStop(0, "transparent");
      gradient.addColorStop(.17, "hsl("+hue+" 75% "+(dark?65:41)+"%)");
      gradient.addColorStop(.63, "hsl("+(hue+8)+" 72% "+(dark?62:42)+"%)");
      gradient.addColorStop(1, "transparent");
      ctx.strokeStyle = gradient;
      ctx.globalAlpha = .23 + t * .38;
      ctx.lineWidth = .85;
      ctx.beginPath();
      for (let i=0; i<=steps; i++) {
        const x=i/steps, u=x-.5;
        const amp = Math.exp(-((Math.abs(u)-.205)**2)/.024);
        const wave = sin(17*u - t*1.9 + .55*sin(phase) + .42)
          + .47*sin(32*u + t*1.6 - phase) + .32*sin(48*u + t*2.7 + phase*.7);
        const y=mid + height*amp*(.196*wave + .22*(t-.5));
        if (!i) ctx.moveTo(0,y); else ctx.lineTo(x*width,y);
      }
      ctx.stroke();
    }
  }
  function resize() {
    width=canvas.clientWidth; height=canvas.clientHeight;
    if (!width || !height) return;
    const dpr=lite ? 1 : Math.min(devicePixelRatio || 1,2);
    canvas.width=Math.round(width*dpr); canvas.height=Math.round(height*dpr);
    ctx.setTransform(dpr,0,0,dpr,0,0);
    draw();
  }
  function step(now) {
    const dt = last ? now-last : 50;
    frame=requestAnimationFrame(step);
    if (dt < (lite ? 65 : 38)) return;
    last=now;
    const flags=document.body.classList;
    const fast=flags.contains("is-shenava-transcribing") || flags.contains("is-shenava-live-transcribing");
    const active=flags.contains("is-transcribing") || flags.contains("is-live-transcribing");
    const target=fast ? 5 : active ? 3.7 : 1;
    const amount=Math.min(100,dt)*4/(target>speed ? 1000 : 2000);
    speed+=Math.max(-amount,Math.min(target-speed,amount));
    phase=(phase+Math.min(dt,100)*speed*Math.PI/8000)%(2*Math.PI);
    const start=performance.now();
    draw();
    expensive = performance.now()-start>14 ? expensive+1 : Math.max(0,expensive-1);
    if (expensive>8) { slow=true; sync(); }
  }
  function sync() {
    cancelAnimationFrame(frame);
    last=0;
    const motion=canvas.dataset.mode==="off" ? "off" : reduced.matches ? "reduced" : slow ? "slow" : "active";
    canvas.dataset.motion=motion;
    if (status) status.textContent=({off:"موج خاموش است.", reduced:"به‌دلیل تنظیم کاهش حرکت دستگاه، موج ثابت است.", slow:"برای جلوگیری از کندی، موج در این نشست ثابت است."})[motion] || "";
    if (!onscreen || document.hidden) return;
    resize();
    if (motion==="active") frame=requestAnimationFrame(step);
  }
  control?.addEventListener("change", async () => {
    control.disabled=true;
    try {
      const result=await fetch("/api/hardware/wave", {method:"PUT", headers:{"Content-Type":"application/json"}, body:JSON.stringify({wave:control.value})});
      if (!result.ok) throw new Error();
      canvas.dataset.mode=control.value;
      slow=false; expensive=0;
      sync();
    } catch {
      control.value=canvas.dataset.mode;
      status.textContent="تنظیم موج ذخیره نشد. دوباره تلاش کنید.";
    } finally { control.disabled=false; }
  });
  new ResizeObserver(resize).observe(canvas);
  new IntersectionObserver(([entry])=> { onscreen=entry.isIntersecting; sync(); }).observe(canvas);
  reduced.addEventListener("change",sync);
  document.addEventListener("visibilitychange",sync);
  window.addEventListener("ava-theme",draw);
  sync();
})();
