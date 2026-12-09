(() => {
  'use strict';

  const palette = ['#081A23', '#0E4D55', '#147878', '#5FA69B', '#B8CEC6', '#F0F0EA'];
  const canvas = document.querySelector('.background-wave');
  const context = canvas.getContext('2d', { alpha: false });
  const glowCanvas = document.createElement('canvas');
  const glow = glowCanvas.getContext('2d');
  const backdrop = document.createElement('canvas');
  const backdropContext = backdrop.getContext('2d', { alpha: false });
  if (!context || !glow || !backdropContext) return;
  const light = canvas.dataset.quality === 'light';
  const glowScale = light ? .22 : .45;
  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
  const TAU = Math.PI * 2;
  const samples = light ? 90 : 150;
  const loopDuration = 16000;
  const activeSpeed = 3.7;
  const accelerationMs = 1000;
  const decelerationMs = 2000;
  let width;
  let height;
  let span;
  let pattern;
  let frame;
  let lastFrame;
  let lastPaint;
  let phase = 0;
  let speed = 1;
  let targetSpeed = 1;
  let rampStartSpeed = 1;
  let rampDuration = 0;
  let rampElapsed = 0;

  function makeGrain() {
    const tile = document.createElement('canvas');
    tile.width = tile.height = 192;
    const tileContext = tile.getContext('2d');
    const texture = tileContext.createImageData(tile.width, tile.height);
    let seed = 43;
    for (let index = 0; index < texture.data.length; index += 4) {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      const speck = seed >>> 24;
      texture.data[index] = 240;
      texture.data[index + 1] = 240;
      texture.data[index + 2] = 234;
      texture.data[index + 3] = speck > 164 ? (speck - 164) / 10 : 0;
    }
    tileContext.putImageData(texture, 0, 0);
    return backdropContext.createPattern(tile, 'repeat');
  }

  const grain = makeGrain();

  function recolorPattern(source) {
    const tile = document.createElement('canvas');
    tile.width = source.naturalWidth;
    tile.height = source.naturalHeight;
    const tileContext = tile.getContext('2d');
    tileContext.drawImage(source, 0, 0);
    const pixels = tileContext.getImageData(0, 0, tile.width, tile.height);
    const [dark, light] = palette.slice(0, 2).map((color) => [1, 3, 5].map((offset) => parseInt(color.slice(offset, offset + 2), 16)));
    for (let index = 0; index < pixels.data.length; index += 4) {
      const tone = Math.min(1, Math.max(0, (pixels.data[index + 1] - 22) / 69)) ** 1.5;
      for (let channel = 0; channel < 3; channel++) {
        pixels.data[index + channel] = dark[channel] + (light[channel] - dark[channel]) * tone;
      }
    }
    tileContext.putImageData(pixels, 0, 0);
    const mirrored = document.createElement('canvas');
    mirrored.width = tile.width * 2;
    mirrored.height = tile.height * 2;
    const mirrorContext = mirrored.getContext('2d');
    for (const x of [1, -1]) {
      for (const y of [1, -1]) {
        mirrorContext.setTransform(x, 0, 0, y, x < 0 ? mirrored.width : 0, y < 0 ? mirrored.height : 0);
        mirrorContext.drawImage(tile, 0, 0);
      }
    }
    return backdropContext.createPattern(mirrored, 'repeat');
  }

  function paintBackdrop() {
    backdrop.width = canvas.width;
    backdrop.height = canvas.height;
    backdropContext.setTransform(backdrop.width / width, 0, 0, backdrop.height / height, 0, 0);
    backdropContext.fillStyle = palette[0];
    backdropContext.fillRect(0, 0, width, height);
    if (pattern) {
      const tileSize = Math.min(640, Math.max(320, span * .74));
      const scale = tileSize / ornament.naturalWidth;
      pattern.setTransform(new DOMMatrix().translate(width / 2, (height - ornament.naturalHeight * scale) / 2).scale(scale));
      backdropContext.fillStyle = pattern;
      backdropContext.fillRect(0, 0, width, height);
    }
    backdropContext.fillStyle = grain;
    backdropContext.fillRect(0, 0, width, height);
  }

  function ribbonPoints(phase) {
    const points = [];
    const slope = width > height ? 1.06 : .90;
    for (let index = 0; index <= samples; index++) {
      const progress = index / samples;
      const bend = TAU * (2.9 * progress - .12);
      const drift = Math.sin(TAU * (1.25 * progress - .4) + phase);
      const twist = TAU * (1.95 * progress + .085) + .93 * Math.sin(phase + .6);
      const spread = span * (.073 + .016 * Math.sin(TAU * progress - phase));
      points.push({
        x: width * (.5 + slope * (progress - .5)) + span * (
          .092 * Math.sin(bend + .38 * Math.cos(phase)) + .042 * drift
        ),
        y: height * (1.15 - 1.3 * progress) + span * .031 * Math.cos(bend - phase),
        across: spread * Math.cos(twist),
        along: spread * Math.sin(twist),
        curve: Math.sin(bend + phase),
      });
    }
    return points;
  }

  function trace(points, strand, looseness) {
    const path = new Path2D();
    points.forEach(({ x, y, across, along, curve }, index) => {
      const side = strand * looseness;
      const drawX = x + side * across + side * side * along * .20;
      const drawY = y + side * along * .44 + span * .013 * side * curve;
      if (index === 0) path.moveTo(drawX, drawY);
      else path.lineTo(drawX, drawY);
    });
    return path;
  }

  function shade(stops, target = context) {
    const gradient = target.createLinearGradient(width * .04, height, width * .94, 0);
    for (const [position, color, opacity] of stops) {
      gradient.addColorStop(position, palette[color] + Math.round(opacity * 255).toString(16).padStart(2, '0'));
    }
    return gradient;
  }

  function drawGlow(center) {
    glow.clearRect(0, 0, width + 4, height + 4);
    glow.strokeStyle = palette[0];
    glow.filter = `blur(${span * .016}px)`;
    glow.lineWidth = span * .28;
    glow.stroke(center);
    glow.filter = 'none';
    glow.lineWidth = span * .12;
    glow.stroke(center);
    glow.strokeStyle = shade([[0, 1, .11], [.28, 2, .31], [.65, 2, .28], [1, 1, .12]], glow);
    glow.filter = `blur(${span * .012}px)`;
    glow.lineWidth = span * .145;
    glow.stroke(center);
    glow.strokeStyle = shade([[0, 2, .07], [.28, 2, .18], [.65, 3, .15], [1, 2, .08]], glow);
    glow.filter = `blur(${span * .005}px)`;
    glow.lineWidth = span * .058;
    glow.stroke(center);
    context.drawImage(glowCanvas, 0, 0, width, height);
  }

  function draw(phase) {
    if (!width || !height) return;
    context.drawImage(backdrop, 0, 0, width, height);
    const points = ribbonPoints(phase);
    const center = trace(points, 0, 1);
    const light = .48 + .10 * Math.sin(phase);

    context.lineJoin = 'round';
    context.lineCap = 'round';
    drawGlow(center);

    const distant = shade([[0, 1, .17], [.30, 2, .32], [.62, 3, .23], [1, 1, .17]]);
    context.lineWidth = .72;
    context.strokeStyle = distant;
    for (let index = 0; index < 12; index++) {
      context.stroke(trace(points, index / 5.5 - 1, 1.66));
    }

    const thread = shade([[0, 2, .56], [.23, 3, .72], [light, 4, .86], [.73, 3, .85], [1, 2, .58]]);
    const highlight = shade([[0, 3, .42], [.27, 4, .63], [light, 5, .80], [.78, 4, .74], [1, 3, .47]]);
    const diffusion = shade([[0, 2, .05], [.3, 2, .15], [light, 3, .19], [.78, 2, .13], [1, 2, .05]]);
    const strands = 25;
    for (let index = 0; index < strands; index++) {
      const strand = index / (strands - 1) * 2 - 1;
      const line = trace(points, strand, 1);
      context.globalAlpha = .61 + .39 * (1 - Math.abs(strand));
      context.strokeStyle = diffusion;
      context.lineWidth = 3.2;
      context.stroke(line);
      context.strokeStyle = index % 6 === 2 ? highlight : thread;
      context.lineWidth = index % 6 === 2 ? 1.18 : .84;
      context.stroke(line);
    }
    context.globalAlpha = 1;
  }

  function speedCurveArea(progress) {
    return progress ** 3 * (1 - progress / 2);
  }

  function advanceSpeed(elapsed, target) {
    if (target !== targetSpeed) {
      targetSpeed = target;
      rampStartSpeed = speed;
      rampElapsed = 0;
      rampDuration = target > speed ? accelerationMs : decelerationMs;
    }
    if (rampElapsed >= rampDuration) return speed * elapsed;

    const rampStep = Math.min(elapsed, rampDuration - rampElapsed);
    const from = rampElapsed / rampDuration;
    rampElapsed += rampStep;
    const to = rampElapsed / rampDuration;
    const change = targetSpeed - rampStartSpeed;
    speed = to === 1 ? targetSpeed : rampStartSpeed + change * to * to * (3 - 2 * to);
    return rampStartSpeed * rampStep + change * rampDuration * (speedCurveArea(to) - speedCurveArea(from))
      + targetSpeed * (elapsed - rampStep);
  }

  function animate(now) {
    const elapsed = now - (lastFrame ?? now);
    lastFrame = now;
    const classes = document.body.classList;
    const shenavaActive = classes.contains('is-shenava-live-transcribing') || classes.contains('is-shenava-transcribing');
    const active = classes.contains('is-transcribing') || classes.contains('is-live-transcribing');
    const target = shenavaActive ? 5 : active ? activeSpeed : 1;
    const distance = advanceSpeed(elapsed, target);
    phase = (phase + TAU * distance / loopDuration) % TAU;
    if (lastPaint == null || now - lastPaint >= (light ? 50 : 30)) {
      draw(phase);
      lastPaint = now;
    }
    frame = requestAnimationFrame(animate);
  }

  function resize() {
    width = canvas.clientWidth;
    height = canvas.clientHeight;
    if (!width || !height) return;
    span = Math.min(width, height);
    const density = light ? 1 : Math.min(devicePixelRatio || 1, Math.sqrt(12_000_000 / (width * height)));
    canvas.width = Math.round(width * density);
    canvas.height = Math.round(height * density);
    context.setTransform(canvas.width / width, 0, 0, canvas.height / height, 0, 0);
    glowCanvas.width = Math.ceil(canvas.width * glowScale);
    glowCanvas.height = Math.ceil(canvas.height * glowScale);
    glow.setTransform(glowCanvas.width / width, 0, 0, glowCanvas.height / height, 0, 0);
    glow.lineJoin = 'round';
    glow.lineCap = 'round';
    paintBackdrop();
    draw(reducedMotion.matches ? 0 : phase);
  }

  function updateMotion() {
    cancelAnimationFrame(frame);
    lastFrame = lastPaint = undefined;
    if (document.hidden) return;
    if (reducedMotion.matches) draw(0);
    else frame = requestAnimationFrame(animate);
  }

  const ornament = new Image();
  ornament.addEventListener('load', () => {
    pattern = recolorPattern(ornament);
    paintBackdrop();
    draw(reducedMotion.matches ? 0 : phase);
  });
  ornament.src = canvas.dataset.pattern;
  addEventListener('resize', resize);
  function watchScale() {
    const resolution = matchMedia(`(resolution: ${devicePixelRatio || 1}dppx)`);
    resolution.addEventListener('change', () => {
      resize();
      watchScale();
    }, { once: true });
  }
  watchScale();
  reducedMotion.addEventListener('change', updateMotion);
  document.addEventListener('visibilitychange', updateMotion);
  resize();
  updateMotion();
})();
