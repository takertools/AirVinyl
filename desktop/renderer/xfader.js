/**
 * 独立 Crossfader 推子悬浮窗 · 渲染
 * 上部横推 crossfader（黑槽 + 金属拨片）；中部可折叠 / 拖拽伸缩的电平响应区
 * （曲线类型：直线分区硬切 / 渐变等功率；反转开关；强度或触发点滑杆；两路电平表）。
 * 订阅主窗上报数据刷新显示；拖动 / 切类型 / 反转 / 调滑杆回发控制量。
 */
const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v);
const GAIN_A = '#ffffff';
const GAIN_B = '#ffffff';

const state = {
  xf: 0, a: 1, b: 0,
  type: 'equal', reverse: false, amt: 0,
  amtEqual: 0, amtLinear: 0.5,
  rmsA: 0, rmsB: 0, playingA: false, playingB: false,
};
// 按当前类型取对应的缓存参数
const currentAmt = () => (state.type === 'linear' ? state.amtLinear : state.amtEqual);

// 与主窗一致的曲线增益：type equal 渐变等功率 / linear 分区硬切；reverse 对调左右
function computeGains(xf, type, reverse, amt) {
  const x = clamp(xf, -1, 1);
  let p = (x + 1) / 2;
  if (reverse) p = 1 - p;
  if (type === 'linear') {
    const c = clamp(amt, 0.001, 0.99);
    return p < c ? { a: 1, b: 0 } : { a: 0, b: 1 };
  }
  const epA = Math.cos(p * Math.PI / 2), epB = Math.sin(p * Math.PI / 2);
  const linA = 1 - p, linB = p;
  const t = clamp(amt, 0, 1);
  return { a: epA + (linA - epA) * t, b: epB + (linB - epB) * t };
}

// --- DOM ---
const xfRail = document.getElementById('xfRail');
const xfKnob = document.getElementById('xfKnob');
const xfReadout = document.getElementById('xfReadout');

const meterBody = document.getElementById('meterBody');
const meterFold = document.getElementById('meterFold');
const meterResizer = document.getElementById('meterResizer');
const canvas = document.getElementById('curveCanvas');
const ctx = canvas.getContext('2d');
const barA = document.getElementById('barA');
const barB = document.getElementById('barB');
const pctA = document.getElementById('pctA');
const pctB = document.getElementById('pctB');

const typeBtns = Array.from(document.querySelectorAll('[data-type]'));
const reverseBtn = document.getElementById('reverseBtn');
const amtSlider = document.getElementById('amtSlider');
const amtVal = document.getElementById('amtVal');
const amtLabel = document.getElementById('amtLabel');

const pinBtn = document.getElementById('pinBtn');
const closeBtn = document.getElementById('closeBtn');

// ---------- 横推 crossfader ----------
function xfFromEvent(e) {
  const r = xfRail.getBoundingClientRect();
  const frac = clamp((e.clientX - r.left) / r.width, 0, 1);
  return frac * 2 - 1; // 0 → -1 全 A；1 → +1 全 B
}
let xfDragging = false;
xfRail.addEventListener('pointerdown', (e) => {
  xfDragging = true;
  xfRail.setPointerCapture(e.pointerId);
  const xf = xfFromEvent(e);
  state.xf = xf;
  window.xfader.sendControl({ xf });
  renderCross();
});
xfRail.addEventListener('pointermove', (e) => {
  if (!xfDragging) return;
  const xf = xfFromEvent(e);
  state.xf = xf;
  window.xfader.sendControl({ xf });
  renderCross();
});
const xfEnd = () => { xfDragging = false; };
xfRail.addEventListener('pointerup', xfEnd);
xfRail.addEventListener('pointercancel', xfEnd);

function renderCross() {
  const pct = ((state.xf + 1) / 2) * 100;
  xfKnob.style.left = `${pct}%`;
  if (state.xf <= -0.99) xfReadout.textContent = '全 A';
  else if (state.xf >= 0.99) xfReadout.textContent = '全 B';
  else if (Math.abs(state.xf) < 0.03) xfReadout.textContent = '居中';
  else xfReadout.textContent = state.xf < 0 ? `偏 A ${Math.round(-state.xf * 100)}%` : `偏 B ${Math.round(state.xf * 100)}%`;
}

// ---------- 类型按钮 + 反转开关 + 滑杆 ----------
function syncCtl() {
  typeBtns.forEach((b) => b.classList.toggle('active', b.dataset.type === state.type));
  reverseBtn.classList.toggle('active', state.reverse);
  // 直线=触发点（1%–99%）；渐变=强度（0–100%）
  const isLinear = state.type === 'linear';
  amtLabel.textContent = isLinear ? '触发点' : '强度';
  amtSlider.min = isLinear ? '1' : '0';
  amtSlider.max = isLinear ? '99' : '100';
  amtSlider.value = Math.round(state.amt * 100);
  amtVal.textContent = `${Math.round(state.amt * 100)}%`;
}
typeBtns.forEach((btn) => {
  btn.addEventListener('click', () => {
    state.type = btn.dataset.type;
    // 切到对应类型时恢复该类型各自记忆的参数（不强制回中）
    state.amt = currentAmt();
    window.xfader.sendControl({ type: state.type, amt: state.amt });
    syncCtl();
    drawCurve();
  });
});
reverseBtn.addEventListener('click', () => {
  state.reverse = !state.reverse;
  window.xfader.sendControl({ reverse: state.reverse });
  syncCtl();
  drawCurve();
});
amtSlider.addEventListener('input', () => {
  state.amt = clamp(Number(amtSlider.value) / 100, 0, 1);
  if (state.type === 'linear') state.amtLinear = state.amt;
  else state.amtEqual = state.amt;
  window.xfader.sendControl({ amt: state.amt });
  amtVal.textContent = `${Math.round(state.amt * 100)}%`;
  drawCurve();
});

// ---------- 电平区：折叠 + 拖拽伸缩 ----------
meterFold.addEventListener('click', () => {
  const collapsed = meterBody.classList.toggle('collapsed');
  meterFold.textContent = collapsed ? '▸' : '▾';
});

let resizing = false;
let resStartY = 0, resStartH = 0;
meterResizer.addEventListener('pointerdown', (e) => {
  resizing = true;
  meterResizer.setPointerCapture(e.pointerId);
  resStartY = e.clientY;
  resStartH = meterBody.offsetHeight;
});
meterResizer.addEventListener('pointermove', (e) => {
  if (!resizing) return;
  const next = clamp(resStartH + (resStartY - e.clientY), 64, 300);
  meterBody.style.height = `${next}px`;
  resizeCanvas();
});
const resEnd = () => { resizing = false; };
meterResizer.addEventListener('pointerup', resEnd);
meterResizer.addEventListener('pointercancel', resEnd);

// ---------- 曲线 + 电平表 ----------
function resizeCanvas() {
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth;
  const h = canvas.clientHeight;
  if (!w || !h) return;
  canvas.width = Math.round(w * dpr);
  canvas.height = Math.round(h * dpr);
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
}
window.addEventListener('resize', resizeCanvas);

function xfToX(xf, w, pad) { return pad + ((xf + 1) / 2) * (w - pad * 2); }
function gainToY(g, h, pad) { return h - pad - g * (h - pad * 2); }

function drawCurve() {
  const w = canvas.clientWidth;
  const h = canvas.clientHeight;
  if (!w || !h) return;
  const padX = 26, padY = 18;
  ctx.clearRect(0, 0, w, h);

  const midX = xfToX(0, w, padX);
  ctx.strokeStyle = 'rgba(255,255,255,0.14)';
  ctx.setLineDash([4, 4]);
  ctx.beginPath();
  ctx.moveTo(midX, padY);
  ctx.lineTo(midX, h - padY);
  ctx.stroke();
  ctx.setLineDash([]);

  ctx.fillStyle = GAIN_A;
  ctx.font = '11px sans-serif';
  ctx.textAlign = 'left';
  ctx.fillText('A', 6, padY + 4);
  ctx.fillStyle = GAIN_B;
  ctx.textAlign = 'right';
  ctx.fillText('B', w - 6, padY + 4);

  const N = 64;
  const drawCurveFn = (color, key, dashed) => {
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    if (dashed) ctx.setLineDash([5, 4]); else ctx.setLineDash([]);
    ctx.beginPath();
    for (let i = 0; i <= N; i++) {
      const xf = -1 + (2 * i) / N;
      const g = computeGains(xf, state.type, state.reverse, state.amt)[key];
      const x = xfToX(xf, w, padX);
      const y = gainToY(g, h, padY);
      if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    }
    ctx.stroke();
    ctx.setLineDash([]);
  };
  drawCurveFn(GAIN_A, 'a', false);
  drawCurveFn(GAIN_B, 'b', true);

  const px = xfToX(state.xf, w, padX);
  ctx.strokeStyle = 'rgba(255,255,255,0.85)';
  ctx.lineWidth = 1.5;
  ctx.beginPath();
  ctx.moveTo(px, padY);
  ctx.lineTo(px, h - padY);
  ctx.stroke();

  const ya = gainToY(state.a, h, padY);
  const yb = gainToY(state.b, h, padY);
  ctx.fillStyle = GAIN_A;
  ctx.beginPath(); ctx.arc(px, ya, 5, 0, Math.PI * 2); ctx.fill();
  ctx.fillStyle = GAIN_B;
  ctx.beginPath(); ctx.arc(px, yb, 5, 0, Math.PI * 2); ctx.fill();
}

function renderLevels() {
  const gA = state.a;
  const gB = state.b;
  const levelA = state.playingA ? gA * clamp(state.rmsA * 3, 0, 1) : gA;
  const levelB = state.playingB ? gB * clamp(state.rmsB * 3, 0, 1) : gB;
  barA.style.width = `${clamp(levelA, 0, 1) * 100}%`;
  barB.style.width = `${clamp(levelB, 0, 1) * 100}%`;
  pctA.textContent = `${Math.round(gA * 100)}%`;
  pctB.textContent = `${Math.round(gB * 100)}%`;
}

function render() {
  renderCross();
  renderLevels();
  drawCurve();
}

// ---------- 键盘事件回传主窗（焦点在悬浮窗时热键仍作用于主窗混音） ----------
if (window.xfader) {
  window.addEventListener('keydown', (e) => {
    if (e.code === 'Escape' || e.ctrlKey || e.metaKey || e.altKey) return;
    window.xfader.sendControl({ hotkey: e.code, down: true });
  });
  window.addEventListener('keyup', (e) => {
    if (e.code === 'Escape' || e.ctrlKey || e.metaKey || e.altKey) return;
    window.xfader.sendControl({ hotkey: e.code, down: false });
  });
}

// ---------- 数据订阅 + 窗口按钮 ----------
if (window.xfader) {
  window.xfader.onData((d) => {
    if (!d) return;
    if (typeof d.xf === 'number') state.xf = d.xf;
    if (typeof d.a === 'number') state.a = d.a;
    if (typeof d.b === 'number') state.b = d.b;
    if (d.type === 'equal' || d.type === 'linear') state.type = d.type;
    if (typeof d.reverse === 'boolean') state.reverse = d.reverse;
    if (typeof d.amtEqual === 'number') state.amtEqual = d.amtEqual;
    if (typeof d.amtLinear === 'number') state.amtLinear = d.amtLinear;
    if (typeof d.amt === 'number') {
      state.amt = d.amt;
      if (state.type === 'linear') state.amtLinear = d.amt;
      else state.amtEqual = d.amt;
    }
    if (typeof d.rmsA === 'number') state.rmsA = d.rmsA;
    if (typeof d.rmsB === 'number') state.rmsB = d.rmsB;
    if (typeof d.playingA === 'boolean') state.playingA = d.playingA;
    if (typeof d.playingB === 'boolean') state.playingB = d.playingB;
    syncCtl();
    render();
  });
  closeBtn.addEventListener('click', () => window.xfader.close());
  pinBtn.addEventListener('click', async () => {
    const pinned = await window.xfader.togglePin();
    pinBtn.classList.toggle('pinned', !!pinned);
  });
}

resizeCanvas();
syncCtl();
requestAnimationFrame(() => { resizeCanvas(); render(); });
