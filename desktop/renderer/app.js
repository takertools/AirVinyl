/**
 * AirVinyl 桌面版 · 渲染层
 *
 * 延迟优化思路：网络控制包只更新内存中的 state，不直接操作 DOM / audio；
 * 音频速率、转盘推进、读数刷新全部放进 rAF 循环批量执行，读数 DOM 节流。
 */

const $ = (id) => document.getElementById(id);

const audio = $('audio');
const bAudio = $('bAudio');
const discCanvas = $('discCanvas');
const waveCanvas = $('waveCanvas');
const waveBCanvas = $('waveBCanvas');
const discStage = document.querySelector('.disc-stage');
const discEl = document.querySelector('.disc');
const ahotcues = document.querySelector('.ahotcues');

// ---------------- 状态（最新控制量只写这里） ----------------
const state = {
  baseRpm: 33.333,
  mode: 'auto',     // auto=基准自转（标准黑胶）；scratch=手搓（静止制动）
  rate: 0,          // 服务端平滑后的搓动倍率（相对 33⅓）
  omega: 0,         // rad/s 搓动角速度
  rpm: 0,
  zRaw: 0,          // 手机原始 z 轴角速度 rad/s（诊断用）
  angNet: 0,        // 诊断：手机转角净值 ∫wz dt
  angPos: 0,        // 诊断：正向转角累计（正放）
  angNeg: 0,        // 诊断：反向转角累计（倒放，负值）
  rateNet: 0,       // 诊断：读指针位置净值 ∫rate dt
  wzF: 0,           // 诊断：PC 滤波后实时角速度
  bias: 0,          // 诊断：PC 在线估计的零偏 rad/s
  peakWz: 0,        // 诊断：本次 |ω| 峰值（静态）
  dir: '-',
  peer: null,
  packets: 0,
  total: 0,
  playing: false,
  audioReady: false,
  trackName: '',
  debugVisible: false,   // 调试数据是否在设置窗显示
  swapped: false,       // A/B 面板是否左右对调
  hostIp: '',
  diagText: '',
  /** CD 触摸抓盘：手指按住碟片时为 true，按手搓制动语义（静止停住、搓动出正/倒放） */
  touchHeld: false,
};

// 底部 5 条竖推子：bpm(-100..100 速度±8%)、pitch(-12..12 半音声调)、treble/mid/bass(-100..100 EQ)
const fader = { bpm: 0, pitch: 0, treble: 0, mid: 0, bass: 0 };
// 推子合成倍率：BPM 推子 = 速度偏移（±50%）；声调推子不再乘进速度（独立变调、不变速）
function faderRateMul() {
  return 1 + (fader.bpm / 100) * 0.50;
}

// 33⅓ RPM 对应的角速度 rad/s（自转模式基准）
const OMEGA_33 = (2 * Math.PI * 33.3333) / 60;

/**
 * 有效播放量：
 *  - 自转模式：基准 1.0× / Ω33 自转 + 手机搓动叠加，松手回到正常播放
 *  - 手搓模式：直接用手机搓动分量，静止即制动停住
 */
function effective() {
  const mul = faderRateMul();
  // 手搓模式，或 CD 触摸抓住碟片时：直接用搓动分量，静止即制动停住；松手回到自转基准
  if (state.mode === 'scratch' || state.touchHeld) {
    return { rate: state.rate * mul, omega: state.omega };
  }
  return { rate: (1.0 + state.rate) * mul, omega: OMEGA_33 + state.omega };
}

function audioCur() {
  return engineReady && engine ? engine.positionSec : (audio.currentTime || 0);
}
function audioDur() {
  return engineReady && engine ? engine.durationSec : (isFinite(audio.duration) ? audio.duration : 0);
}

let discAngle = 0;
let lastT = performance.now();
let lastDomAt = 0;

// 读数显示平滑：独立于原始控制量，缓慢趋近目标，避免末位数字原地跳动
let dispRate = 0, dispRpm = 0, dispZ = 0;
let lastShownRate = null, lastShownRpm = null, lastShownZ = null;

// playbackRate 写入节流：避免每帧重复赋值给解码器造成压力
let lastRateApplied = 1;
// 倒带位移累积：回拉时攒到阈值再一次性 seek，减少频繁跳转抖动
let seekAccum = 0;
// 搓盘死区（倍率）：低于该值视为静止制动
const SCRATCH_DEAD = 0.012;

// PCM 读指针搓碟引擎（优先）；HTMLAudio 仅作解码失败时的降级
let audioCtx = null;
let engine = null;
let engineReady = false;
// A/B 混音母线：A 引擎 outGain 与 B 路 bGain 都汇入 masterGain 再到 destination；
// crossfader 位置 xf ∈ [-1(全A), 0(居中), +1(全B)]，equal-power 曲线分配两路增益。
let masterGain = null;
let bGain = null;
let trimA = null;   // 保留的串联增益节点（恒 1，预留）
let trimB = null;   // 保留的串联增益节点（恒 1，预留）
let analyserA = null;
let analyserB = null;
let crossfade = 0;
let lastGainA = 1;
let lastGainB = 0;
// crossfader 曲线：type = 'equal'(渐变等功率) | 'linear'(直线·分区硬切)
// curveReverse = 反转开关，对当前 type 左右 A↔B 互换；
// 两份参数各自独立记忆：curveAmtEqual=渐变强度(0..1)；curveAmtLinear=直线硬切触发点(0.001..0.99)
let curveType = 'equal';
let curveReverse = false;
let curveAmtEqual = 0;
let curveAmtLinear = 0.5;
// 当前类型对应的生效参数
const currentAmt = () => (curveType === 'linear' ? curveAmtLinear : curveAmtEqual);
// A 波形包络：高分辨率 min/max 缓冲（仿 Mixxx WaveformBuffer），decodeAudioData 后构建。
// 每列存该段样本的最大正值 max[col] 与最小负值 min[col]（已按全局峰值归一化），
// 绘制时按屏幕 1px 列实时合并对应区间的 min/max，列与列无缝填充成连续山体，
// 放大只改变每屏列合并的样本数，不会退化成稀疏竖条。
let waveEnv = null;
// B 伴奏波形包络（同 A 的 min/max 缓冲，简化全曲显示）
let bWaveEnv = null;
// B 伴奏 WebAudio 播放层：复用已解码 AudioBuffer，seek 直接换偏移，不依赖 <audio> 协议分片
let bBuffer = null;
let bSource = null;
let bOffset = 0;       // 暂停时已播秒数；播放中由 ctx 时间推算
let bStartedAt = 0;    // 本次 source 启动时 audioCtx.currentTime
let bPlaying = false;
let bEndedFired = false;
let bPaused = false;  // 当前曲目已载入但处于暂停态（区别于未载入）
let bHist = [];        // 播放过的曲目 id 序列（上一首回退用）
let bHistIdx = -1;     // 当前指向 bHist 的下标
// 曲目元信息：自动识别的 BPM 与调性 KEY（载入时离线分析得到）
let trackBpm = 0;
let trackKey = '';
let trackOffset = 0; // A 盘 beatgrid 第一拍起点偏移（秒），供 SYNC 相位对齐
// 8 个 HOT CUE 固定区分色：按钮灯光与波形竖线同色，A/B 同索引同色
const CUE_COLORS = ['#ff5252', '#ff9800', '#ffe600', '#66bb6a', '#26c6da', '#42a5f5', '#ab47bc', '#ff6e40'];
// A 盘 HOT CUE 1-8：null=未记；否则为记忆的秒数
const cues = new Array(8).fill(null);
// B 盘 PAD：HOT CUE 记忆点（null=未记）；LOOP 循环档与起点
const bCues = new Array(8).fill(null);
let padMode = 'hotcue';                        // 'hotcue' | 'loop'
const LOOP_BEATS = [1, 2, 4, 8, 16, 24, 36, 48];
let bLoopIdx = -1;                              // 当前激活 LOOP 档下标；-1 未激活
let bLoopStart = 0;                             // 循环起点（秒）
// A 波形按拍缩放：每屏显示的拍数（档越大显示越少=越放大）；无 BPM 时回退时间倍率
// 8 档：全曲 → 64拍 → 32拍 → 16拍 → 8拍 → 4拍 → 2拍 → 1拍
const BEAT_STEPS = [0, 64, 32, 16, 8, 4, 2, 1]; // 0 = 全曲（不按拍）
const TIME_FALLBACK = [1, 2, 4, 8, 16, 32, 64, 128]; // 无 BPM 回退时间倍率
let zoomIdx = 0;
// 当前窗口时长（秒），由按拍或时间档算出，drawWave / seek 共用
let winDur = 0;

function ensureCtx() {
  if (!audioCtx) {
    audioCtx = new (window.AudioContext || window.webkitAudioContext)();
    engine = new window.ScratchEngine(audioCtx);
    // 混音母线：masterGain → destination；A outGain→analyserA、B bGain→analyserB 汇入母线
    masterGain = audioCtx.createGain();
    masterGain.gain.value = 1;
    masterGain.connect(audioCtx.destination);
    analyserA = audioCtx.createAnalyser();
    analyserA.fftSize = 512;
    analyserB = audioCtx.createAnalyser();
    analyserB.fftSize = 512;
    // 预留串联增益节点（恒 1，拓扑保留）
    trimA = audioCtx.createGain();
    trimA.gain.value = 1;
    trimB = audioCtx.createGain();
    trimB.gain.value = 1;
    bGain = audioCtx.createGain();
    bGain.gain.value = 1;
    bGain.connect(trimB);
    trimB.connect(analyserB);
    analyserB.connect(masterGain);
    if (engine.outGain) {
      try { engine.outGain.disconnect(); } catch (_) {}
      engine.outGain.connect(trimA);
      trimA.connect(analyserA);
      analyserA.connect(masterGain);
    }
    applyCrossfade(crossfade);
  }
  if (audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
  if (engine && !engine.node) engine.start();
}

/** 曲线增益：type=equal 渐变等功率 / linear 直线分区硬切；reverse 开关对调左右 A↔B；
 *  equal 的 amt 0等功率→1线性；linear 的 amt 是硬切触发点行程(0.001..0.99)。xf=-1 全A、0 居中、+1 全B。 */
function computeGains(xf, type, reverse, amt) {  const x = clamp(xf, -1, 1);
  let p = (x + 1) / 2;                          // 0 全A → 1 全B
  if (reverse) p = 1 - p;                       // 反转开关：A↔B 互换
  if (type === 'linear') {
    const c = clamp(amt, 0.001, 0.99);          // 硬切触发点（行程百分比）
    return p < c ? { a: 1, b: 0 } : { a: 0, b: 1 };
  }
  const epA = Math.cos(p * Math.PI / 2), epB = Math.sin(p * Math.PI / 2);
  const linA = 1 - p, linB = p;
  const t = clamp(amt, 0, 1);
  return { a: epA + (linA - epA) * t, b: epB + (linB - epB) * t };
}

function applyGains() {
  const { a, b } = computeGains(crossfade, curveType, curveReverse, currentAmt());
  lastGainA = a;
  lastGainB = b;
  if (engine && engine.outGain) engine.outGain.gain.value = a;
  if (bGain) bGain.gain.value = b;
  if (bAudio) bAudio.volume = b;
}

function applyCrossfade(xf) {
  crossfade = clamp(xf, -1, 1);
  applyGains();
  persistCrossfade();
}

/** 设置曲线类型 / 反转开关 / 强度(或触发点)并重算增益；参数按当前类型各自归档。 */
function setCurve(opts) {
  if (opts.type === 'equal' || opts.type === 'linear') curveType = opts.type;
  if (typeof opts.reverse === 'boolean') curveReverse = opts.reverse;
  if (typeof opts.amt === 'number') {
    if (curveType === 'linear') curveAmtLinear = clamp(opts.amt, 0.001, 0.99);
    else curveAmtEqual = clamp(opts.amt, 0, 1);
  }
  applyGains();
  persistCurve();
}

function persistCurve() {
  try {
    localStorage.setItem('airvinyl.curveType', curveType);
    localStorage.setItem('airvinyl.curveReverse', curveReverse ? '1' : '0');
    localStorage.setItem('airvinyl.curveAmtEqual', String(curveAmtEqual));
    localStorage.setItem('airvinyl.curveAmtLinear', String(curveAmtLinear));
  } catch (_) {}
}
function restoreCurve() {
  try {
    // 兼容旧版 curveMode：reverse 档迁移为反转开关
    const oldMode = localStorage.getItem('airvinyl.curveMode');
    if (oldMode === 'equal' || oldMode === 'linear') curveType = oldMode;
    if (oldMode === 'reverse') { curveReverse = true; curveType = 'equal'; }
    const t = localStorage.getItem('airvinyl.curveType');
    if (t === 'equal' || t === 'linear') curveType = t;
    const r = localStorage.getItem('airvinyl.curveReverse');
    if (r !== null) curveReverse = r === '1';
    const oldAmt = Number(localStorage.getItem('airvinyl.curveAmt'));
    const ve = Number(localStorage.getItem('airvinyl.curveAmtEqual'));
    const vl = Number(localStorage.getItem('airvinyl.curveAmtLinear'));
    if (isFinite(ve)) curveAmtEqual = clamp(ve, 0, 1);
    else if (isFinite(oldAmt)) curveAmtEqual = clamp(oldAmt, 0, 1);
    if (isFinite(vl)) curveAmtLinear = clamp(vl, 0.001, 0.99);
  } catch (_) {}
}

// ---------------- 工具 ----------------
const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v);

function fmtTime(sec) {
  if (!isFinite(sec) || sec < 0) return '00:00';
  const m = Math.floor(sec / 60);
  const s = Math.floor(sec % 60);
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

// ---------------- 转盘绘制 ----------------
// 按可用宽高较小者设定圆盘正方形边长，保证正圆且不溢出裁切
function fitDisc() {
  if (!discStage || !discEl) return;
  const availW = discStage.clientWidth;
  const availH = discStage.clientHeight;
  if (availW === 0 || availH === 0) return;
  const side = Math.max(0, Math.min(availW, availH) - 16); // 四周留余量，不顶满裁切
  const cur = discEl.offsetWidth;
  if (Math.abs(cur - side) > 3) {
    discEl.style.width = side + 'px';
    discEl.style.height = side + 'px';
  }
}

// 紧凑态：主区偏窄（典型为收藏夹打开）时，CUE 转竖排、列表收窄，把宽度让给圆盘
let ahcNarrow = false;
function fitAhotcues() {
  if (!ahotcues) return;
  const discArea = discStage ? discStage.parentElement : null;
  const deckMain = discArea ? discArea.parentElement : null;
  const mainW = deckMain ? deckMain.clientWidth : 9999;
  // 用主区宽度判据（不受紧凑态反哺影响），带滞回避免临界抖动
  if (!ahcNarrow && mainW < 640) ahcNarrow = true;
  else if (ahcNarrow && mainW > 700) ahcNarrow = false;
  ahotcues.classList.toggle('narrow', ahcNarrow);
  if (deckMain) deckMain.classList.toggle('tight', ahcNarrow);
}

function drawDisc() {
  fitDisc();
  fitAhotcues();
  const ctx = discCanvas.getContext('2d');
  const dpr = window.devicePixelRatio || 1;
  const w = discCanvas.clientWidth;
  const h = discCanvas.clientHeight;
  if (w === 0 || h === 0) return;
  if (discCanvas.width !== w * dpr) { discCanvas.width = w * dpr; discCanvas.height = h * dpr; }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);

  const cx = w / 2, cy = h / 2;
  const R = Math.min(w, h) / 2 - 8;

  // 盘体
  ctx.beginPath();
  ctx.arc(cx, cy, R, 0, Math.PI * 2);
  ctx.fillStyle = '#15171a';
  ctx.fill();
  ctx.strokeStyle = '#3a3e45';
  ctx.lineWidth = 1;
  ctx.stroke();

  // 刻纹同心圆
  ctx.strokeStyle = '#26292e';
  for (let r = R * 0.92; r > R * 0.4; r -= R * 0.07) {
    ctx.beginPath();
    ctx.arc(cx, cy, r, 0, Math.PI * 2);
    ctx.stroke();
  }

  // 旋转指示线（指针）：仅载入音频后显示，白色
  if (state.audioReady) {
    ctx.save();
    ctx.translate(cx, cy);
    ctx.rotate(discAngle);
    ctx.beginPath();
    ctx.moveTo(0, 0);
    ctx.lineTo(0, -R * 0.92);
    ctx.strokeStyle = '#ffffff';
    ctx.lineWidth = 2;
    ctx.stroke();
    ctx.restore();
  }

  // 中心标签
  ctx.beginPath();
  ctx.arc(cx, cy, R * 0.32, 0, Math.PI * 2);
  ctx.fillStyle = '#2f3339';
  ctx.fill();
  ctx.strokeStyle = '#4a4f57';
  ctx.stroke();

  // 轴心
  ctx.beginPath();
  ctx.arc(cx, cy, R * 0.05, 0, Math.PI * 2);
  ctx.fillStyle = '#e6e8eb';
  ctx.fill();
}

// ---------------- 波形：Mixxx 风格真实振幅包络 ----------------
// 从解码 AudioBuffer 提取峰值包络，归一化到 0..1（中线对称）
function buildWaveEnv(decoded) {
  const ch0 = decoded.getChannelData(0);
  const ch1 = decoded.numberOfChannels > 1 ? decoded.getChannelData(1) : null;
  const n = ch0.length;
  if (!n) return null;
  const sr = decoded.sampleRate;
  const COL_SAMPLES = 8; // 每包络列覆盖的样本数（高分辨率，缩放后仍有细节）
  const cols = Math.max(1, Math.ceil(n / COL_SAMPLES));
  const min = new Float32Array(cols);
  const max = new Float32Array(cols);
  let gMax = 0;
  for (let c = 0; c < cols; c++) {
    const s = c * COL_SAMPLES;
    const e = Math.min(n, s + COL_SAMPLES);
    let lo = 0, hi = 0;
    for (let i = s; i < e; i++) {
      const v = ch0[i];
      if (v < lo) lo = v;
      if (v > hi) hi = v;
      if (ch1) {
        const v1 = ch1[i];
        if (v1 < lo) lo = v1;
        if (v1 > hi) hi = v1;
      }
    }
    min[c] = lo;
    max[c] = hi;
    if (hi > gMax) gMax = hi;
    if (-lo > gMax) gMax = -lo;
  }
  if (gMax > 0) {
    for (let c = 0; c < cols; c++) { min[c] /= gMax; max[c] /= gMax; }
  }
  return { sampleRate: sr, cols, colSamples: COL_SAMPLES, min, max, n };
}

// ---------------- 离线曲目分析：BPM（能量 onset 自相关）+ 调性（FFT-chroma 模板匹配） ----------------
// 紧接解码在主线程一次性跑，结果填 BPM / KEY 框；纯 JS 无外部依赖。

// 原地 radix-2 复数 FFT（长度需为 2 的幂）
function radix2Fft(re, im) {
  const n = re.length;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) {
      const tr = re[i], ti = im[i];
      re[i] = re[j]; im[i] = im[j]; re[j] = tr; im[j] = ti;
    }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const ang = -2 * Math.PI / len;
    const wr = Math.cos(ang), wi = Math.sin(ang);
    for (let i = 0; i < n; i += len) {
      let cwr = 1, cwi = 0;
      for (let j = 0; j < len / 2; j++) {
        const ur = re[i + j], ui = im[i + j];
        const vr = re[i + j + len / 2] * cwr - im[i + j + len / 2] * cwi;
        const vi = re[i + j + len / 2] * cwi + im[i + j + len / 2] * cwr;
        re[i + j] = ur + vr; im[i + j] = ui + vi;
        re[i + j + len / 2] = ur - vr; im[i + j + len / 2] = ui - vi;
        const nwr = cwr * wr - cwi * wi, nwi = cwr * wi + cwi * wr;
        cwr = nwr; cwi = nwi;
      }
    }
  }
}

const PITCH_NAMES = ['C', 'C#', 'D', 'D#', 'E', 'F', 'F#', 'G', 'G#', 'A', 'A#', 'B'];

// 调性名移调：key 形如 "C#"(大调) / "c#m"(小调)，semitones 为半音数（可负），返回转调后调性名
function transposeKey(key, semitones) {
  if (!key) return '—';
  if (!semitones) return key;
  const minor = /m$/.test(key);
  const root = minor ? key.slice(0, -1) : key;
  const name = root.charAt(0).toUpperCase() + root.slice(1);
  const i = PITCH_NAMES.indexOf(name);
  if (i < 0) return key;
  const ni = (((i + semitones) % 12) + 12) % 12;
  const out = PITCH_NAMES[ni];
  return minor ? out.toLowerCase() + 'm' : out;
}
// 解析调性根音为 0-11 音级，失败返回 -1
function keyIndex(key) {
  if (!key) return -1;
  const minor = /m$/.test(key);
  const root = minor ? key.slice(0, -1) : key;
  const name = root.charAt(0).toUpperCase() + root.slice(1);
  return PITCH_NAMES.indexOf(name);
}
// Krumhansl-SchmuckLER 大/小调轮廓模板
const MAJOR_PROFILE = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88];
const MINOR_PROFILE = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17];

// 由降采样单声道估计调性，返回 "C#" 形式大调 / "am" 形式小调，失败返回 ''
function estimateKey(mono, sr) {
  const N = 2048, HOP = 1024;
  const chroma = new Float32Array(12);
  const re = new Float32Array(N), im = new Float32Array(N);
  const frames = Math.max(1, Math.floor((mono.length - N) / HOP));
  for (let f = 0; f < frames; f++) {
    const off = f * HOP;
    for (let i = 0; i < N; i++) {
      // Hann 窗
      const w = 0.5 * (1 - Math.cos((2 * Math.PI * i) / (N - 1)));
      re[i] = mono[off + i] * w;
      im[i] = 0;
    }
    radix2Fft(re, im);
    for (let k = 1; k < N / 2; k++) {
      const freq = (k * sr) / N;
      if (freq < 40 || freq > 1400) continue;
      const mag = Math.sqrt(re[k] * re[k] + im[k] * im[k]);
      // 低频贝斯根音区(40-250Hz)强权重，中频和声(250-600)弱，高频织体(>600)很弱——突出根音
      let w;
      if (freq < 250) w = 1.0;
      else if (freq < 600) w = 0.35;
      else w = 0.12;
      const semi = Math.round(12 * Math.log2(freq / 440));
      const cls = ((semi % 12) + 12) % 12;
      chroma[cls] += mag * w;
    }
  }
  // 归一化 chroma
  let cmax = 0;
  for (let i = 0; i < 12; i++) if (chroma[i] > cmax) cmax = chroma[i];
  if (cmax <= 0) return '';
  for (let i = 0; i < 12; i++) chroma[i] /= cmax;

  // 与 12 个移调的大/小调模板做相关，取最高
  let best = { score: -Infinity, key: '', minor: false };
  const correlate = (prof, shift, minor) => {
    let dp = 0, ma = 0, mb = 0, sa = 0, sb = 0, cnt = 0;
    for (let i = 0; i < 12; i++) {
      const a = chroma[i], b = prof[(i - shift + 12) % 12];
      dp += a * b; ma += a; mb += b; sa += a * a; sb += b * b; cnt++;
    }
    const denom = Math.sqrt(Math.max(1e-9, (sa - ma * ma / cnt) * (sb - mb * mb / cnt)));
    return (dp - ma * mb / cnt) / denom;
  };
  for (let shift = 0; shift < 12; shift++) {
    const ms = correlate(MAJOR_PROFILE, shift, false);
    if (ms > best.score) best = { score: ms, key: PITCH_NAMES[shift], minor: false };
    const mns = correlate(MINOR_PROFILE, shift, true);
    if (mns > best.score) best = { score: mns, key: PITCH_NAMES[shift], minor: true };
  }
  if (best.score <= 0) return '';
  return best.minor ? best.key.toLowerCase() + 'm' : best.key;
}

// 整曲分析：返回 { bpm, key }
function analyzeTrack(decoded) {
  const ch0 = decoded.getChannelData(0);
  const sr = decoded.sampleRate;
  const targetSr = 8000;
  const down = Math.max(1, Math.floor(sr / targetSr));
  const n = Math.floor(ch0.length / down);
  if (n < targetSr * 2) return { bpm: 0, key: '' };
  const mono = new Float32Array(n);
  for (let i = 0; i < n; i++) mono[i] = ch0[i * down];

  // ---- BPM：帧能量 onset flux + lag 自相关 ----
  const frame = 512, hop = 256;
  const fl = Math.max(1, Math.floor((n - frame) / hop) + 1);
  const energy = new Float32Array(fl);
  for (let f = 0; f < fl; f++) {
    let s = 0; const off = f * hop;
    for (let i = 0; i < frame; i++) { const v = mono[off + i]; s += v * v; }
    energy[f] = s / frame;
  }
  const flux = new Float32Array(fl);
  for (let f = 1; f < fl; f++) flux[f] = Math.max(0, energy[f] - energy[f - 1]);
  let fmax = 0;
  for (let f = 0; f < fl; f++) if (flux[f] > fmax) fmax = flux[f];
  if (fmax > 0) for (let f = 0; f < fl; f++) flux[f] /= fmax;
  const hopSec = hop / targetSr;
  const lagMin = Math.max(1, Math.round(60 / 180 / hopSec));
  const lagMax = Math.round(60 / 55 / hopSec);
  // 每个 lag 的自相关分（能量 onset 互相关）
  const lagScore = new Float32Array(lagMax + 1);
  for (let lag = lagMin; lag <= lagMax; lag++) {
    let score = 0, cnt = 0;
    for (let f = lag; f < fl; f++) { score += flux[f] * flux[f - lag]; cnt++; }
    lagScore[lag] = score / Math.max(1, cnt);
  }
  // 倍频族评分：基本 BPM 扫 88..150，把每个候选的谐波族（1×、2/3、3/2、4/3、3/4、1/2、2×）
  // 对应 lag 的分数累加，族和最高者胜出——避免被孤立的 4/3 或 3/2 倍频峰（如 108 误成 144）带偏。
  const MEMBERS = [1, 2 / 3, 3 / 2, 4 / 3, 3 / 4, 1 / 2, 2];
  let bestBpm = 0, bestFam = -1;
  for (let b = 88; b <= 150; b += 0.5) {
    let fam = 0;
    for (const m of MEMBERS) {
      const tb = b * m;
      if (tb < 55 || tb > 210) continue;
      const lag = Math.round(60 / (tb * hopSec));
      if (lag >= lagMin && lag <= lagMax) fam += lagScore[lag];
    }
    if (fam > bestFam) { bestFam = fam; bestBpm = b; }
  }
  // 邻近 lag 抛物线细化到亚 BPM 精度
  let refined = bestBpm;
  const lagB = Math.round(60 / (bestBpm * hopSec));
  if (lagB > lagMin && lagB < lagMax) {
    const y0 = lagScore[lagB - 1], y1 = lagScore[lagB], y2 = lagScore[lagB + 1];
    const denom = 2 * (y0 - 2 * y1 + y2);
    if (Math.abs(denom) > 1e-9) {
      const lagF = lagB + (y0 - y2) / denom;
      const cand = 60 / (lagF * hopSec);
      if (cand > 70 && cand < 180) refined = cand;
    }
  }
  const bpm = refined > 0 ? Math.round(refined * 10) / 10 : 0;

  // ---- beatgrid 起点偏移 offset：在一个拍距内细分网格零点 τ，取 onset 命中能量最强者 ----
  // 消除前奏/静音导致“文件 0 秒≠第一拍”的固定错位，供 SYNC 相位对齐使用
  let offset = 0;
  if (bpm > 0) {
    const beatFrames = (60 / bpm) / hopSec;
    const STEPS = 24;
    let bestScore = -1, bestTau = 0;
    for (let s = 0; s < STEPS; s++) {
      const tau = (s / STEPS) * beatFrames;
      let score = 0;
      for (let k = 0; ; k++) {
        const gf = Math.round(tau + k * beatFrames);
        if (gf >= fl) break;
        if (gf < 0) continue;
        let acc = 0;
        for (let w = -1; w <= 1; w++) { const j = gf + w; if (j >= 0 && j < fl) acc += flux[j]; }
        score += acc;
      }
      if (score > bestScore) { bestScore = score; bestTau = tau; }
    }
    offset = bestTau * hopSec;
  }

  const key = estimateKey(mono, targetSr);
  return { bpm, key, offset };
}

// 当前缩放窗口时长（秒）：档 0 全曲；有 BPM 按拍（每屏拍数），无 BPM 回退时间倍率
function currentWinDur() {
  const dur = audioDur();
  if (dur <= 0) return 0;
  if (zoomIdx === 0) return dur;
  if (trackBpm > 0) return BEAT_STEPS[zoomIdx] * (60 / trackBpm);
  return dur / TIME_FALLBACK[zoomIdx];
}

function drawWave() {
  const ctx = waveCanvas.getContext('2d');
  const dpr = window.devicePixelRatio || 1;
  const w = waveCanvas.clientWidth;
  const h = waveCanvas.clientHeight;
  if (w === 0 || h === 0) return;
  if (waveCanvas.width !== w * dpr) { waveCanvas.width = w * dpr; waveCanvas.height = h * dpr; }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);

  const mid = h / 2;
  // 中心基线
  ctx.strokeStyle = '#3a3e45';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, mid);
  ctx.lineTo(w, mid);
  ctx.stroke();

  if (!waveEnv) {
    // 未载入：淡占位刻度
    ctx.fillStyle = '#26292e';
    const bars = 72, bw = w / bars;
    for (let i = 0; i < bars; i++) {
      const seed = Math.abs(Math.sin(i * 12.9898) * 43758.5453) % 1;
      const bh = h * (0.05 + seed * 0.08);
      ctx.fillRect(i * bw + 1, (h - bh) / 2, Math.max(1, bw - 2), bh);
    }
    return;
  }

  const dur = audioDur();
  const cur = audioCur();
  // 窗口：档0全曲；有 BPM 按拍固定窗口（每屏 N 拍），无 BPM 回退时间倍率；以当前播放位置居中
  const winDur = currentWinDur();
  const winStart = clamp(cur - winDur / 2, 0, Math.max(0, dur - winDur));
  const winEnd = Math.min(dur, winStart + winDur);
  const N = waveEnv.cols;
  const perColSec = waveEnv.colSamples / waveEnv.sampleRate; // 每个包络列覆盖的秒数
  const ampMax = h * 0.46;
  // 播放游标在窗口内的相对 x
  const playX = dur > 0 ? clamp((cur - winStart) / winDur, 0, 1) * w : 0;

  // Mixxx 走带配色：按振幅分层模拟低/中/高音频段彩色；已播段整体压暗
  const colorFor = (amp, played) => {
    if (played) {
      if (amp > 0.8) return '#7a4632';   // 已播高峰：暗红棕
      if (amp > 0.55) return '#6b5c33';   // 已播中高：暗金黄
      if (amp > 0.25) return '#3d5544';   // 已播中：暗青绿
      return '#2c333a';                    // 已播低：暗蓝灰
    }
    if (amp > 0.8) return '#ff7a45';      // 高峰：橙红
    if (amp > 0.55) return '#ffd24a';     // 中高：金黄
    if (amp > 0.25) return '#6fd08c';     // 中：青绿
    return '#4a5560';                      // 低：暗蓝灰
  };

  // 仿 Mixxx：按屏幕 1px 列实时合并该时间区间内包络列的 min(负)/max(正)，
  // 从负峰填到正峰、列宽 1px 相邻无缝，形成连续山体；缩放只改变每列合并的样本数。
  const { min: envMin, max: envMax } = waveEnv;
  for (let x = 0; x < w; x++) {
    const t0 = winStart + (x / w) * winDur;
    const t1 = winStart + ((x + 1) / w) * winDur;
    const c0 = clamp(Math.floor(t0 / perColSec), 0, N - 1);
    const c1 = clamp(Math.ceil(t1 / perColSec) - 1, 0, N - 1);
    let mn = 0, mx = 0;
    for (let c = c0; c <= c1; c++) {
      if (envMin[c] < mn) mn = envMin[c];
      if (envMax[c] > mx) mx = envMax[c];
    }
    const amp = Math.max(mx, -mn); // 用于分层着色的峰幅
    const played = t0 <= cur;
    ctx.fillStyle = colorFor(amp, played);
    ctx.fillRect(x, mid + mn * ampMax, 1, (mx - mn) * ampMax);
  }

  // 节拍网格（beatgrid）：有 BPM 时按真实拍距，每拍细白线、每 4 拍（小节）加粗；无 BPM 按 4 秒占位
  const beatDur = trackBpm > 0 ? 60 / trackBpm : 4;
  ctx.lineWidth = 1;
  ctx.beginPath();
  let bt = Math.ceil(winStart / beatDur) * beatDur;
  let bar = Math.round(bt / beatDur);
  for (; bt < winEnd; bt += beatDur, bar++) {
    const bx = (bt - winStart) / winDur * w;
    const strong = (bar % 4 === 0);
    ctx.strokeStyle = strong ? 'rgba(255,255,255,0.28)' : 'rgba(255,255,255,0.10)';
    ctx.lineWidth = strong ? 1.5 : 1;
    ctx.moveTo(bx, 0);
    ctx.lineTo(bx, h);
  }
  ctx.stroke();

  // 起始 CUE 标记（CUE 0）：窗口内可见时画红色小竖线
  if (0 >= winStart && 0 <= winEnd) {
    const cx = (0 - winStart) / winDur * w;
    ctx.fillStyle = '#ff4d4d';
    ctx.fillRect(cx - 1, 0, 2, h);
  }

  // 已记 HOT CUE：窗口内可见画对应色竖线（与按钮灯光同色）
  if (winDur > 0) {
    cues.forEach((t, i) => {
      if (t == null || t < winStart || t > winEnd) return;
      const cx = (t - winStart) / winDur * w;
      ctx.fillStyle = CUE_COLORS[i];
      ctx.fillRect(cx - 1, 0, 2, h);
    });
  }

  // 播放游标（白色竖线，Mixxx 走带指针）
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(playX - 1, 0, 2, h);
}

// ---------------- B 波形占位基线（功能后接） ----------------
function drawBlankWave(canvas) {
  if (!canvas) return;
  const ctx = canvas.getContext('2d');
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth, h = canvas.clientHeight;
  if (w === 0 || h === 0) return;
  if (canvas.width !== w * dpr) { canvas.width = w * dpr; canvas.height = h * dpr; }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);

  ctx.strokeStyle = '#2f3339';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, h / 2);
  ctx.lineTo(w, h / 2);
  ctx.stroke();

  ctx.fillStyle = '#26292e';
  const bars = 72;
  const bw = w / bars;
  for (let i = 0; i < bars; i++) {
    const seed = Math.abs(Math.sin(i * 12.9898) * 43758.5453) % 1;
    const bh = h * (0.06 + seed * 0.12);
    ctx.fillRect(i * bw + 1, (h - bh) / 2, Math.max(1, bw - 2), bh);
  }
}

// B 伴奏当前曲目 / 时长 / 缩放窗口时长（与 A 同口径：档0全曲，有 BPM 按拍，否则时间倍率）
function bTrack() { return tracks.find((x) => x.id === currentBId) || null; }
function bCurSec() {
  if (bBuffer) {
    if (bPlaying && bSource) return clamp(bOffset + (audioCtx.currentTime - bStartedAt), 0, bBuffer.duration);
    return bOffset;
  }
  return bAudio ? (bAudio.currentTime || 0) : 0;
}
function bDur() {
  if (bBuffer) return bBuffer.duration;
  if (bAudio && isFinite(bAudio.duration) && bAudio.duration > 0) return bAudio.duration;
  return bWaveEnv ? bWaveEnv.n / bWaveEnv.sampleRate : 0;
}
function bWinDur() {
  const dur = bDur();
  if (dur <= 0) return 0;
  if (bZoomIdx === 0) return dur;
  const t = bTrack();
  const bpm = t && t.bpm;
  if (bpm > 0) return BEAT_STEPS[bZoomIdx] * (60 / bpm);
  return dur / TIME_FALLBACK[bZoomIdx];
}

// ---- B WebAudio 播放控制（复用解码 buffer，seek 直接换偏移） ----
function bStopSource() {
  if (bSource) {
    try { bSource.onended = null; bSource.stop(); } catch (_) {}
    try { bSource.disconnect(); } catch (_) {}
    bSource = null;
  }
}
function bStartSource(sec) {
  if (!bBuffer) return;
  ensureCtx();
  bStopSource();
  bSource = audioCtx.createBufferSource();
  bSource.buffer = bBuffer;
  bOffset = clamp(sec, 0, bBuffer.duration);
  bStartedAt = audioCtx.currentTime;
  bEndedFired = false;
  bSource.onended = () => {
    if (!bEndedFired && bPlaying) {
      bEndedFired = true;
      bPlaying = false;
      bOffset = bBuffer.duration;
      bOnNaturalEnd();
    }
  };
  bSource.connect(bGain || audioCtx.destination);
  bSource.start(0, bOffset);
  bPlaying = true;
  bPaused = false;
}
function bPause() {
  if (bPlaying) { bOffset = bCurSec(); bStopSource(); bPlaying = false; bPaused = true; }
}
function bResume() { if (bBuffer) bStartSource(bOffset); }
function bSeek(sec) {
  const dur = bDur();
  if (dur <= 0) return;
  const s = clamp(sec, 0, dur);
  if (bBuffer) {
    if (bPlaying) bStartSource(s); else bOffset = s;
  } else if (bAudio) {
    bAudio.currentTime = s;
  }
}
// B 当前拍长（秒）：有识别 BPM 用真实拍长，否则按 120 BPM 兜底
function bBeatSec() {
  const t = bTrack(); const bpm = t && t.bpm;
  return bpm > 0 ? 60 / bpm : 0.5;
}
// LOOP：同一时刻只激活一个档；再按当前档退出，按其他档换长度并以当前位置为新起点
function toggleLoop(i) {
  if (bLoopIdx === i) { exitLoop(); return; }
  if (bDur() <= 0) return;
  bLoopIdx = i;
  bLoopStart = bCurSec();
}
function exitLoop() { bLoopIdx = -1; bLoopStart = 0; }
// 每帧检测：播到循环段末尾即回起点（不改变起点，只回绕）
function bLoopTick() {
  if (bLoopIdx < 0 || !bPlaying) return;
  const len = LOOP_BEATS[bLoopIdx] * bBeatSec();
  if (len <= 0) return;
  if (bCurSec() >= bLoopStart + len) bSeek(bLoopStart);
}
function bOnNaturalEnd() {
  const wp = $('waveBProgress'); if (wp) wp.style.width = '0%';
  const row = document.querySelector(`#bList .pl-row[data-id="${CSS.escape(currentBId || '')}"]`);
  const fill = row && row.querySelector('.row-progress-fill');
  if (fill) fill.style.width = '0%';
  bNextOnEnded();
}
function updateBTransport() {
  if (!currentBId) return;
  bLoopTick();
  const cur = bCurSec(), dur = bDur();
  const ct = $('curTimeB'); if (ct) ct.textContent = fmtTime(cur);
  const r = $('remainB'); if (r) r.textContent = dur > 0 ? fmtTime(Math.max(0, dur - cur)) : '00:00';
  const wp = $('waveBProgress'); if (wp && dur > 0) wp.style.width = (cur / dur) * 100 + '%';
  const row = document.querySelector(`#bList .pl-row[data-id="${CSS.escape(currentBId || '')}"]`);
  const fill = row && row.querySelector('.row-progress-fill');
  if (fill) fill.style.width = dur > 0 ? (cur / dur) * 100 + '%' : '0%';
  syncBPauseIcon();
}

// B 伴奏波形：缩放窗口内 min/max 包络 + 播放游标 + 已播段压暗
function drawWaveB() {
  const canvas = waveBCanvas;
  if (!canvas) return;
  const ctx = canvas.getContext('2d');
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth, h = canvas.clientHeight;
  if (w === 0 || h === 0) return;
  if (canvas.width !== w * dpr) { canvas.width = w * dpr; canvas.height = h * dpr; }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);

  const mid = h / 2;
  ctx.strokeStyle = '#3a3e45';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, mid);
  ctx.lineTo(w, mid);
  ctx.stroke();

  if (!bWaveEnv) { drawBlankWave(canvas); return; }

  const dur = bDur();
  const cur = bCurSec();
  const winDur = Math.min(bWinDur(), dur);
  const winStart = clamp(cur - winDur / 2, 0, Math.max(0, dur - winDur));
  const N = bWaveEnv.cols;
  const perColSec = bWaveEnv.colSamples / bWaveEnv.sampleRate;
  const ampMax = h * 0.46;
  const { min: envMin, max: envMax } = bWaveEnv;
  const colorFor = (amp, played) => {
    if (played) {
      if (amp > 0.8) return '#7a4632';
      if (amp > 0.55) return '#6b5c33';
      if (amp > 0.25) return '#3d5544';
      return '#2c333a';
    }
    if (amp > 0.8) return '#ff7a45';
    if (amp > 0.55) return '#ffd24a';
    if (amp > 0.25) return '#6fd08c';
    return '#4a5560';
  };

  for (let x = 0; x < w; x++) {
    const t0 = winStart + (x / w) * winDur;
    const t1 = winStart + ((x + 1) / w) * winDur;
    const c0 = clamp(Math.floor(t0 / perColSec), 0, N - 1);
    const c1 = clamp(Math.ceil(t1 / perColSec) - 1, 0, N - 1);
    let mn = 0, mx = 0;
    for (let c = c0; c <= c1; c++) {
      if (envMin[c] < mn) mn = envMin[c];
      if (envMax[c] > mx) mx = envMax[c];
    }
    const amp = Math.max(mx, -mn);
    ctx.fillStyle = colorFor(amp, t0 <= cur);
    ctx.fillRect(x, mid + mn * ampMax, 1, (mx - mn) * ampMax);
  }

  // B 已记 HOT CUE：对应色竖线（与 PAD 灯光同色）
  if (winDur > 0) {
    bCues.forEach((t, i) => {
      if (t == null || t < winStart || t > winStart + winDur) return;
      const cx = (t - winStart) / winDur * w;
      ctx.fillStyle = CUE_COLORS[i];
      ctx.fillRect(cx - 1, 0, 2, h);
    });
  }
  // LOOP 激活：半透明绿色框住循环区间 [起点, 起点+长度]
  if (bLoopIdx >= 0) {
    const len = LOOP_BEATS[bLoopIdx] * bBeatSec();
    const L = bLoopStart, R = bLoopStart + len;
    const lx = clamp((L - winStart) / winDur, 0, 1) * w;
    const rx = clamp((R - winStart) / winDur, 0, 1) * w;
    ctx.fillStyle = 'rgba(102,187,106,0.18)';
    ctx.fillRect(lx, 0, Math.max(1, rx - lx), h);
    ctx.strokeStyle = 'rgba(102,187,106,0.65)';
    ctx.lineWidth = 1;
    ctx.strokeRect(lx + 0.5, 0, Math.max(1, rx - lx - 1), h);
  }

  const playX = winDur > 0 ? clamp((cur - winStart) / winDur, 0, 1) * w : 0;
  ctx.fillStyle = '#ffffff';
  ctx.fillRect(playX - 1, 0, 2, h);
}

// ---------------- 音频应用（唱盘跟手，rAF 内调用） ----------------
// PCM 引擎优先：倍率直接驱动读指针，正放 / 真倒带 / 静止都由引擎处理；
// 引擎解码失败时回退 HTMLAudio（仅正速率，回拉手动 seek）。
function applyAudio(dt) {
  if (!state.audioReady) return;

  // 鼠标拖波形搓碟：拖拽期间按搓动倍率出声，绕过播放/暂停状态，松手由 endScrub 停住
  if (scrub.on && engineReady && engine) {
    engine.setRate(scrub.rate);
    return;
  }

  if (!state.playing) {
    if (engineReady && engine) engine.setRate(0);
    else if (!audio.paused) audio.pause();
    return;
  }

  let r = effective().rate;
  // CD 抓住静止：手指按住且无搓动速度（|z|<静止阈值）时当帧制动停住，
  // 不等服务端平滑归零，避免按下瞬间残留速率继续滑行出声。
  if (state.touchHeld && Math.abs(state.zRaw) < 0.025) r = 0;

  if (engineReady && engine) {
    engine.setRate(r);
    return;
  }

  // ---- 降级：HTMLAudio ----
  if (r > SCRATCH_DEAD) {
    const target = clamp(r, 0.05, 4);
    if (Math.abs(target - lastRateApplied) > 0.02) {
      audio.playbackRate = target;
      lastRateApplied = target;
    }
    seekAccum = 0;
    if (audio.paused) audio.play().catch(() => {});
  } else if (r < -SCRATCH_DEAD) {
    if (!audio.paused) audio.pause();
    seekAccum += r * dt;
    if (Math.abs(seekAccum) >= 0.04) {
      const dur = isFinite(audio.duration) ? audio.duration : Infinity;
      audio.currentTime = clamp(audio.currentTime + seekAccum, 0, dur);
      seekAccum = 0;
    }
  } else {
    if (!audio.paused) audio.pause();
    seekAccum = 0;
  }
}

// ---------------- 读数 DOM（节流 + 显示平滑，末位不跳动） ----------------
function updateReadout() {
  const eff = effective();
  const r = eff.rate;
  const dir = r > 0.05 ? '正放' : r < -0.05 ? '倒放' : '—';
  state.dir = dir;

  // 显示值独立平滑，缓慢趋近目标，不随原始控制量每帧跳变
  dispRate += (r - dispRate) * 0.35;
  const effRpm = (Math.abs(eff.omega) * 60) / (2 * Math.PI);
  dispRpm += (effRpm - dispRpm) * 0.35;
  dispZ += (state.zRaw - dispZ) * 0.35;

  const rateTxt = `${dispRate >= 0 ? '+' : '-'}${Math.abs(dispRate).toFixed(2)}×`;

  // 仅当显示值变化超过门槛才写 DOM，避免末位反复刷新
  if (lastShownRate === null || Math.abs(dispRate - lastShownRate) > 0.005) {
    $('rateValue').textContent = rateTxt;
    lastShownRate = dispRate;
  }
  if (lastShownRpm === null || Math.abs(dispRpm - lastShownRpm) > 0.005) {
    $('rpmValue').textContent = dispRpm.toFixed(2);
    lastShownRpm = dispRpm;
  }
  $('dirValue').textContent = dir;
  if (lastShownZ === null || Math.abs(dispZ - lastShownZ) > 0.005) {
    $('zValue').textContent = dispZ.toFixed(2);
    lastShownZ = dispZ;
  }

  // 诊断累计净值：来回搓应趋近 0。转角偏=手机角速度净偏；位置偏而转角≈0=PC 处理不对称。
  const f = (v) => `${v >= 0 ? '+' : ''}${v.toFixed(2)}`;
  state.diagText = `转角 ${f(state.angNet)} · 位置 ${f(state.rateNet)} · 正 ${f(state.angPos)} 反 ${f(state.angNeg)} · 偏置 ${f(state.bias)} · 峰值ω ${state.peakWz.toFixed(2)}`;

  // 时间 / 波形进度
  if (state.audioReady) {
    const cur = audioCur();
    const dur = audioDur();
    $('curTime').textContent = fmtTime(cur);
    $('duration').textContent = fmtTime(dur);
    if (dur > 0) {
      $('waveProgress').style.width = `${(cur / dur) * 100}%`;
    }
  }
}

function refreshTransportIcon() {
  $('playIcon').innerHTML = state.playing
    ? '<path d="M6 5h4v14H6zM14 5h4v14h-4z"/>'
    : '<path d="M8 5v14l11-7z"/>';
  $('playBtn').classList.toggle('playing', state.playing);
}

/** 未载入曲目时禁用播放按钮 */
function setPlayEnabled(enabled) {
  $('playBtn').disabled = !enabled;
  $('playBtn').classList.toggle('disabled', !enabled);
}

// ---------------- 主循环 ----------------
function tick(now) {
  requestAnimationFrame(tick);
  try {
    const dt = clamp((now - lastT) / 1000, 0.001, 0.05);
    lastT = now;

    discAngle += effective().omega * dt;
    drawDisc();
    drawWave();
    drawWaveB();
    updateBTransport();
    applyAudio(dt);
    reportMeter(now);

    if (now - lastDomAt > 80) {
      updateReadout();
      lastDomAt = now;
    }
  } catch (e) {
    console.warn('tick 帧异常：', e);
  }
}

// ---------------- 网络事件：只写 state ----------------
av.onData((d) => {
  if (!d) return;
  if (typeof d.xf === 'number') applyCrossfade(d.xf);
  // 推子机(role=fader)只更新推子位置，不覆盖搓碟倍率/抓盘制动状态，避免两台手机互相打断
  if (d.role === 'fader') return;
  state.rate = d.rate || 0;
  state.omega = d.omega || 0;
  state.rpm = d.rpm || 0;
  state.zRaw = d.z || 0;
  state.angNet = d.angNet || 0;
  state.angPos = d.angPos || 0;
  state.angNeg = d.angNeg || 0;
  state.rateNet = d.rateNet || 0;
  state.wzF = d.wzF || 0;
  state.bias = d.bias || 0;
  state.peakWz = d.peakWz || 0;
  state.peer = d.peer || state.peer;
  state.packets = d.packets || 0;
  state.total = d.total || state.total;
  // 仅 CD 触摸模式的按住状态进入抓盘制动；Vinyl 陀螺仪模式不抓盘
  state.touchHeld = d.op === 'cd' && !!d.touch;
});

// 独立 Crossfader 悬浮窗下发的控制量：crossfader 位置 / 曲线类型 / 反转开关 / 强度(触发点)
if (av.onXfaderControl) av.onXfaderControl((d) => {
  if (!d) return;
  if (d.hotkey) { dispatchHotkey(d.hotkey, false, d.down !== false); return; }
  if (typeof d.xf === 'number') applyCrossfade(d.xf);
  if (typeof d.type === 'string' || typeof d.reverse === 'boolean' || typeof d.amt === 'number') {
    setCurve({ type: d.type, reverse: d.reverse, amt: d.amt });
  }
});

av.onPlay(() => {
  if (!state.audioReady) return;
  ensureCtx();
  state.playing = !state.playing;
  refreshTransportIcon();
  if (!state.playing) {
    if (engineReady && engine) engine.setRate(0);
    if (!audio.paused) audio.pause();
  } else if (!engineReady) {
    audio.play().catch(() => {});
  }
});

function handleStatus(s) {
  if (!s) return;
  if (s.error) {
    $('trackSub').textContent = '⚠ ' + s.error;
  }

  const peers = s.peers || [];
  const actives = peers.filter((p) => p.active);
  const dot = $('statusDot');
  const text = $('statusText');
  const toggle = $('peerToggle');
  if (actives.length > 0) {
    dot.className = 'dot live';
    text.textContent = `已连接 ${actives.length} 台`;
  } else if (peers.length > 0) {
    dot.className = 'dot online';
    text.textContent = '设备离线…';
  } else {
    dot.className = 'dot';
    text.textContent = '等待手机连接…';
  }
  if (toggle) toggle.hidden = peers.length === 0;
  renderPeerMenu(peers);

  const ips = (s.localIps || []).map((i) => i.addr);
  const pref = ips.find((a) => a.startsWith('192.168')) || ips[0];
  state.hostIp = pref || '';
  const hostEl = $('hostIp');
  if (hostEl) hostEl.textContent = pref ? `本机 ${pref}:9000` : '本机 IP 检测中';

  state.peer = actives[0] ? `${actives[0].addr}:${actives[0].port}` : '暂无设备';
  state.packets = s.packetsTotal || 0;
}

function renderPeerMenu(peers) {
  const menu = $('peerMenu');
  if (!menu) return;
  menu.innerHTML = '';
  if (!peers.length) {
    menu.innerHTML = '<div class="peer-empty">暂无设备</div>';
    return;
  }
  peers.forEach((p) => {
    const row = document.createElement('div');
    row.className = 'peer-row' + (p.active ? '' : ' off');
    const dot = document.createElement('span');
    dot.className = 'dot ' + (p.active ? 'live' : 'online');
    const addr = document.createElement('span');
    addr.className = 'peer-addr';
    addr.textContent = `${p.addr}:${p.port}`;
    const meta = document.createElement('span');
    meta.className = 'peer-meta';
    meta.textContent = p.active ? `${p.packets || 0} 包` : '离线';
    row.append(dot, addr, meta);
    menu.appendChild(row);
  });
}

const peerToggle = $('peerToggle');
const peerMenu = $('peerMenu');
if (peerToggle && peerMenu) {
  peerToggle.addEventListener('click', (e) => {
    e.stopPropagation();
    peerMenu.hidden = !peerMenu.hidden;
  });
  peerMenu.addEventListener('click', (e) => e.stopPropagation());
  document.addEventListener('click', () => { peerMenu.hidden = true; });
}

av.onStatus(handleStatus);

// 设置悬浮窗下发的动作：A/B 对调 / 调试开关 / 打开热键面板
if (av.onSettingsControl) av.onSettingsControl((c) => {
  if (!c) return;
  if (c.hotkey) { dispatchHotkey(c.hotkey, false, c.down !== false); return; }
  if (c.action === 'swap') applySwap(!state.swapped);
  else if (c.action === 'toggle-debug') state.debugVisible = !state.debugVisible;
  else if (c.action === 'hotkeys') openKeysPanel();
});

// ---------------- 播放列表 / 收藏曲库 ----------------
const STORE_KEY = 'airvinyl.tracks.v1';
let tracks = [];            // 曲库条目（持久化）
let sortKey = null;         // 排序字段：name / bpm / key / time
let sortDir = 1;           // 1 升序 / -1 降序
let currentTrackId = null; // 当前载入 A 盘的条目 id（=磁盘路径）
let menuTrackId = null;
let analyzing = false;

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function saveTracks() {
  try {
    const data = tracks.map(({ status, ...rest }) => rest);
    localStorage.setItem(STORE_KEY, JSON.stringify(data));
  } catch (e) { console.warn('保存播放列表失败：', e); }
}

function loadTracks() {
  try {
    const raw = localStorage.getItem(STORE_KEY);
    if (!raw) return;
    const arr = JSON.parse(raw);
    if (!Array.isArray(arr)) return;
    tracks = arr.map((t) => ({
      id: t.id || t.path, name: t.name, path: t.path, url: t.url,
      bpm: t.bpm || 0, key: t.key || '', duration: t.duration || 0,
      rating: t.rating || 0, favorite: !!t.favorite, cover: t.cover || null,
      deck: t.deck || 'A',
      offset: typeof t.offset === 'number' ? t.offset : 0,
      cuesA: Array.isArray(t.cuesA) ? t.cuesA.slice() : null,
      cuesB: Array.isArray(t.cuesB) ? t.cuesB.slice() : null,
    }));
  } catch (e) { console.warn('读取播放列表失败：', e); }
}

function addEntries(entries, deck = 'A') {
  let added = 0;
  for (const e of entries) {
    if (!e || !e.path) continue;
    // 同一文件可分别进入 A / B 两套独立记录，仅同盘同路径去重
    if (tracks.some((t) => t.path === e.path && t.deck === deck)) continue;
    tracks.push({
      id: e.path + '#' + deck,
      name: e.name.replace(/\.[^.]+$/, ''),
      path: e.path, url: e.url,
      bpm: 0, key: '', duration: 0,
      rating: 0, favorite: false, cover: null,
      deck,
      status: 'analyzing',
    });
    added++;
  }
  if (added) { saveTracks(); renderList(); pumpAnalyzer(); }
}

async function analyzeEntry(t) {
  try {
    ensureCtx();
    const raw = await av.readAudio(t.path);
    const decoded = await audioCtx.decodeAudioData(raw);
    const { bpm, key, offset } = analyzeTrack(decoded);
    t.bpm = bpm; t.key = key; t.offset = offset || 0; t.duration = decoded.duration;
  } catch (e) {
    console.warn('曲目识别失败：', t.name, e && e.message);
    if (!t.duration) t.duration = -1; // -1 = 识别失败，不再重试
  }
  t.status = 'ready';
  saveTracks(); renderList();
}

async function pumpAnalyzer() {
  if (analyzing) return;
  const next = tracks.find((t) => t.duration === 0);
  if (!next) return;
  analyzing = true;
  await analyzeEntry(next);
  analyzing = false;
  pumpAnalyzer();
}

// favTab：fx=效果(A收藏) / bk=伴奏(B收藏)
let favTab = 'fx';

function visibleTracks({ favOnly = false, deck = null } = {}) {
  let items = tracks.filter((t) => {
    if (favOnly && !t.favorite) return false;
    if (deck && t.deck !== deck) return false;
    return true;
  });
  if (!sortKey) return items;
  const comparators = {
    name: (a, b) => a.name.localeCompare(b.name, 'zh'),
    bpm: (a, b) => (a.bpm || 0) - (b.bpm || 0),
    key: (a, b) => String(a.key || '').localeCompare(String(b.key || '')),
    time: (a, b) => (a.duration || 0) - (b.duration || 0),
  };
  const cmp = comparators[sortKey];
  return items.sort((a, b) => cmp(a, b) * sortDir);
}

function buildRow(t, view = '') {
  const row = document.createElement('div');
  const isBPlaying = t.id === currentBId;
  row.className = 'pl-row'
    + (t.id === currentTrackId ? ' active' : '')
    + (isBPlaying ? ' playing' : '');
  row.dataset.id = t.id;
  row.dataset.view = view;
  const pending = t.duration === 0;
  const bpm = pending ? '…' : (t.bpm ? t.bpm.toFixed(1) : '--');
  const key = pending ? '…' : (t.key || '--');
  const time = t.duration > 0 ? fmtTime(t.duration) : '--:--';
  const cover = t.cover
    ? `<img class="row-cover" src="${t.cover}" alt="">`
    : `<div class="row-cover row-cover-ph">♪</div>`;
  const fav = t.favorite ? '<span class="row-fav">★</span>' : '';
  const rate = t.rating ? `<span class="row-rating">${'★'.repeat(t.rating)}</span>` : '';
  const playIcon = isBPlaying
    ? (bPlaying
        ? '<span class="now-playing-icon" title="正在播放">▶</span>'
        : (bPaused ? '<span class="now-playing-icon paused" title="已暂停">❚❚</span>' : ''))
    : '';
  row.innerHTML =
    `${cover}` +
    `<div class="row-main">${playIcon}<span class="col-name" title="${escapeHtml(t.name)}">${escapeHtml(t.name)}</span>${rate}</div>` +
    `<span class="col-bpm">${bpm}</span>` +
    `<span class="col-key">${key}</span>` +
    `<span class="col-time">${time}${fav}</span>` +
    `<div class="row-progress"><div class="row-progress-fill"></div></div>`;
  row.addEventListener('dblclick', () => {
    if (view.includes('B')) loadTrackB(t.id);
    else loadTrackById(t.id);
  });
  row.addEventListener('contextmenu', (e) => { e.preventDefault(); openMenu(e, t.id); });
  return row;
}

function renderQueue() {
  const list = $('aList');
  if (!list) return;
  // 表头排序箭头
  document.querySelectorAll('.col-sortable').forEach((h) => {
    if (!h.dataset.label) h.dataset.label = h.textContent;
    h.classList.toggle('sorted', h.dataset.sort === sortKey);
    h.textContent = h.dataset.sort === sortKey
      ? h.dataset.label + (sortDir > 0 ? ' ▲' : ' ▼')
      : h.dataset.label;
  });
  const items = visibleTracks({ deck: 'A' });
  if (!items.length) {
    list.innerHTML = '<div class="pl-empty">暂无音乐 · 点「载入曲目」多选或「载入文件夹」批量添加</div>';
    return;
  }
  list.innerHTML = '';
  for (const t of items) list.appendChild(buildRow(t, 'A'));
}

// B 伴奏队列：渲染到 bList
function renderB() {
  const list = $('bList');
  if (!list) return;
  const items = visibleTracks({ deck: 'B' });
  if (!items.length) {
    list.innerHTML = '<div class="pl-empty">暂无伴奏 · 点「载入伴奏」选择或「载入文件夹」批量添加</div>';
    return;
  }
  list.innerHTML = '';
  for (const t of items) list.appendChild(buildRow(t, 'B'));
}

function renderFav() {
  const list = $('favList');
  if (!list) return;
  const items = visibleTracks({ favOnly: true, deck: favTab === 'fx' ? 'A' : 'B' });
  if (!items.length) {
    list.innerHTML = favTab === 'fx'
      ? '<div class="pl-empty">暂无效果收藏 · 在 A 盘曲目右键收藏</div>'
      : '<div class="pl-empty">暂无伴奏收藏 · 在 B 盘曲目右键收藏</div>';
    return;
  }
  list.innerHTML = '';
  for (const t of items) list.appendChild(buildRow(t, favTab === 'fx' ? 'fav-A' : 'fav-B'));
}

function renderList() { renderQueue(); renderB(); renderFav(); }

function loadTrackById(id) {
  const t = tracks.find((x) => x.id === id);
  if (!t) return;
  currentTrackId = id;
  loadTrack({ name: t.name, path: t.path, url: t.url }, false);
  renderList();
}

// B 伴奏：简单播放器（不接搓碟引擎），载入 bAudio 并更新封面名区
let currentBId = null;
async function loadTrackB(id) {
  const t = tracks.find((x) => x.id === id);
  if (!t) return;
  currentBId = id;
  // 记录播放历史（上一首回退用）；回看已存在的曲目不重复入栈
  if (bHistIdx < 0 || bHist[bHistIdx] !== id) {
    bHist = bHist.slice(0, bHistIdx + 1);
    bHist.push(id);
    bHistIdx = bHist.length - 1;
  }
  bWaveEnv = null;
  bBuffer = null;
  bOffset = 0;
  bPlaying = false;
  bPaused = false;
  bCues.fill(null);
  if (Array.isArray(t.cuesB)) {
    for (let i = 0; i < 8; i++) bCues[i] = typeof t.cuesB[i] === 'number' ? t.cuesB[i] : null;
  }
  exitLoop();
  bStopSource();
  if (bAudio) { bAudio.pause(); bAudio.removeAttribute('src'); try { bAudio.load(); } catch (_) {} }
  bZoomIdx = 0;
  updateBZoom();
  const art = document.querySelector('.cover-b .cover-art');
  if (art) {
    if (t.cover) {
      art.style.backgroundImage = `url(${t.cover})`;
      art.style.backgroundSize = 'cover';
      art.style.backgroundPosition = 'center';
      art.textContent = '';
    } else {
      art.style.backgroundImage = '';
      art.textContent = '封面';
    }
  }
  const cn = document.querySelector('.cover-b .cover-name');
  const cs = document.querySelector('.cover-b .cover-sub');
  if (cn) cn.textContent = t.name;
  if (cs) {
    const bpmEl = cs.querySelector('.cs-bpm');
    const keyEl = cs.querySelector('.cs-key');
    const timeEl = cs.querySelector('.cs-time');
    if (bpmEl) bpmEl.textContent = `BPM ${t.bpm ? t.bpm.toFixed(1) : '--'}`;
    if (keyEl) keyEl.textContent = `KEY ${t.key || '--'}`;
    if (timeEl) timeEl.textContent = t.duration > 0 ? fmtTime(t.duration) : '--:--';
  }
  renderList();
  // 全量异步读取+解码（readFile/decodeAudioData 均在后台，不卡界面）；
  // 本地压缩音频容器需完整，残缺首段会被误判为整首播完而触发自动切歌，故不做首段起播
  try {
    ensureCtx();
    const fullRaw = await av.readAudio(t.path);
    const decoded = await audioCtx.decodeAudioData(fullRaw);
    mountBBuffer(decoded, t);
  } catch (e) {
    console.warn('B 解码失败，回退 audio 元素：', e && e.message);
    if (bAudio) { bAudio.src = t.url; try { bAudio.load(); } catch (_) {} bAudio.play().catch(() => {}); }
    renderB();
  }
}

// 装载 B 解码结果：建波形包络、补 offset；refill=后台全量补齐后重挂载并按原位置续播
function mountBBuffer(decoded, t, refill) {
  const keep = bPlaying ? bOffset : 0;
  bBuffer = decoded;
  bWaveEnv = buildWaveEnv(decoded);
  if (typeof t.offset !== 'number' || !isFinite(t.offset)) {
    try { const r = analyzeTrack(decoded); t.offset = r.offset || 0; saveTracks(); } catch (_) {}
  }
  if (refill && bPlaying) { bStopSource(); bStartSource(keep); }
  else if (!refill) { bStartSource(0); }
  drawWaveB();
  renderB();
  refreshPads();
}

function openMenu(e, id) {
  menuTrackId = id;
  const t = tracks.find((x) => x.id === id);
  const menu = $('ctxMenu');
  const label = menu.querySelector('.ctx-fav-label');
  if (label) label.textContent = t && t.favorite ? '取消收藏' : '收藏';
  const stars = menu.querySelectorAll('#ctxStars .ctx-star');
  stars.forEach((s, i) => s.classList.toggle('active', t && i < t.rating));
  const row = e.currentTarget;
  const isFavView = row && typeof row.dataset.view === 'string' && row.dataset.view.startsWith('fav');
  const removeEl = menu.querySelector('[data-act="remove"]');
  if (removeEl) removeEl.style.display = isFavView ? 'none' : '';
  menu.classList.remove('hidden');
  menu.style.left = Math.min(e.clientX, window.innerWidth - 190) + 'px';
  menu.style.top = Math.min(e.clientY, window.innerHeight - 300) + 'px';
}

function closeMenu() {
  $('ctxMenu').classList.add('hidden');
  menuTrackId = null;
}

async function pickAndSetCover(t) {
  const res = await av.pickCover();
  if (!res) return;
  t.cover = await shrinkCover(res.dataUrl);
  saveTracks(); renderList();
}

function shrinkCover(dataUrl) {
  return new Promise((resolve) => {
    const img = new Image();
    img.onload = () => {
      const size = 200;
      const scale = Math.min(size / img.width, size / img.height);
      const c = document.createElement('canvas');
      c.width = Math.max(1, Math.round(img.width * scale));
      c.height = Math.max(1, Math.round(img.height * scale));
      c.getContext('2d').drawImage(img, 0, 0, c.width, c.height);
      resolve(c.toDataURL('image/jpeg', 0.85));
    };
    img.onerror = () => resolve(dataUrl);
    img.src = dataUrl;
  });
}

// ---------------- 曲目载入 ----------------
// 拼接两段 ArrayBuffer（渐进载入：首段 + 剩余）
function concatArrayBuffer(a, b) {
  const out = new Uint8Array(a.byteLength + b.byteLength);
  out.set(new Uint8Array(a), 0);
  out.set(new Uint8Array(b), a.byteLength);
  return out.buffer;
}

// 装载解码结果到 PCM 引擎：建波形包络、离线识别 BPM/KEY、置就绪；refill=后台全量补齐后重挂载
function mountEngine(decoded, refill) {
  engine.load(decoded);
  waveEnv = buildWaveEnv(decoded);
  try {
    const { bpm, key, offset } = analyzeTrack(decoded);
    trackBpm = bpm;
    trackKey = key;
    trackOffset = offset || 0;
    refreshMetaReadout();
  } catch (anErr) { console.warn('BPM/KEY 分析失败：', anErr); }
  engineReady = true;
  state.audioReady = true;
  // 预先挂接引擎输出节点（AudioContext 可能仍 suspended，待手势 resume 后即出声）
  ensureCtx();
  // PCM 引擎通路成立：暂停并静音 HTMLAudio 旁路，杜绝同一曲目两路叠加（重音）
  try { audio.pause(); audio.muted = true; } catch (_) {}
  setPlayEnabled(true);
  $('trackSub').textContent = `${fmtTime(engine.durationSec)} · 就绪`;
}

async function loadEngine(f) {
  engineReady = false;
  try {
    if (!audioCtx) {
      audioCtx = new (window.AudioContext || window.webkitAudioContext)();
      engine = new window.ScratchEngine(audioCtx);
    }
    // 全量异步读取+解码（后台进行，不卡界面）；本地压缩音频需完整容器，不做残缺首段起播
    const fullRaw = f.path
      ? await av.readAudio(f.path)
      : await (await fetch(f.url)).arrayBuffer();
    const decoded = await audioCtx.decodeAudioData(fullRaw);
    mountEngine(decoded);
  } catch (e) {
    console.warn('PCM 引擎解码失败，回退 HTMLAudio：', e && e.name, e && e.message);
    engineReady = false;
    try { audio.muted = false; } catch (_) {}
  }
}

function loadTrack(f, autoplay) {
  // 切换新曲目：复位播放状态，先禁用播放按钮，待 canplay 再启用
  state.playing = !!autoplay;
  state.audioReady = false;
  waveEnv = null;
  trackBpm = 0;
  trackKey = '';
  trackOffset = 0;
  zoomIdx = 0;
  // 复位 BPM / 声调推子到中位，拨片与读数同步归零
  document.querySelectorAll('.v-fader').forEach((box) => {
    const k = box.dataset.fader;
    if (k === 'bpm' || k === 'pitch') setFader(box, 0);
  });
  // 新曲目清空全部 HOT CUE 记忆点，再从该条目持久化记录恢复（重开软件仍在）
  cues.fill(null);
  const aEntry = tracks.find((x) => x.id === currentTrackId);
  if (aEntry && Array.isArray(aEntry.cuesA)) {
    for (let i = 0; i < 8; i++) cues[i] = typeof aEntry.cuesA[i] === 'number' ? aEntry.cuesA[i] : null;
  }
  refreshCueButtons();
  // 清掉残留的鼠标拖拽搓动状态
  scrub.on = false; scrub.moved = false; scrub.rate = 0;
  applyPitch();
  $('bpmValue').textContent = '--.-';
  $('keyValue').textContent = '—';
  if (typeof updateZoomBtns === 'function') updateZoomBtns();
  seekAccum = 0;
  refreshTransportIcon();
  setPlayEnabled(false);
  audio.muted = false;
  audio.src = f.url;
  loadEngine(f);
  state.trackName = f.name;
  $('trackTitle').textContent = f.name;
  $('trackSub').textContent = '载入中…';
}

$('openBtn').addEventListener('click', async () => {
  const entries = await av.pickFiles();
  if (entries && entries.length) addEntries(entries);
});

$('openFolderBtn').addEventListener('click', async () => {
  const entries = await av.pickFolder();
  if (entries && entries.length) addEntries(entries);
});

// 表头点击排序：首次升序，再点切换升降序
document.querySelectorAll('.col-sortable').forEach((h) => {
  h.addEventListener('click', () => {
    const k = h.dataset.sort;
    if (sortKey === k) sortDir = -sortDir;
    else { sortKey = k; sortDir = 1; }
    renderList();
  });
});

// 收藏夹独立侧栏：顶栏按钮开关，状态记忆
const favPanel = $('favPanel');
const favBtn = $('favBtn');
const favToggle = $('favToggle');
function applyFavOpen(open) {
  if (favPanel) favPanel.classList.toggle('open', open);
  if (favBtn) favBtn.classList.toggle('active', open);
  try { localStorage.setItem('airvinyl.fav.open', open ? '1' : '0'); } catch (e) {}
  // 侧栏开合改变双盘可用宽度，下一帧重算圆盘尺寸并重绘波形
  requestAnimationFrame(() => { fitDisc(); drawDisc(); drawWave(); drawWaveB(); });
}
if (favBtn) favBtn.addEventListener('click', () => applyFavOpen(!favPanel.classList.contains('open')));
if (favToggle) favToggle.addEventListener('click', () => applyFavOpen(false));
applyFavOpen(localStorage.getItem('airvinyl.fav.open') === '1');

// A/B 模块左右对调：状态记入 state，由设置悬浮窗回显；顶栏齿轮按钮打开设置窗
const stageEl = document.querySelector('.stage');
const settingsBtn = $('settingsBtn');
function applySwap(swapped) {
  state.swapped = swapped;
  if (stageEl) stageEl.classList.toggle('swapped', swapped);
  try { localStorage.setItem('airvinyl.swap', swapped ? '1' : '0'); } catch (e) {}
  requestAnimationFrame(() => { fitDisc(); drawDisc(); drawWave(); drawWaveB(); });
}
if (settingsBtn) settingsBtn.addEventListener('click', () => av.openSettings());
// 记忆上次左右朝向，重启后保持
applySwap(localStorage.getItem('airvinyl.swap') === '1');

// 收藏夹「效果 / 伴奏」菜单切换
document.querySelectorAll('.fav-tab').forEach((btn) => {
  btn.addEventListener('click', () => {
    favTab = btn.dataset.favtab;
    document.querySelectorAll('.fav-tab').forEach((b) => b.classList.toggle('active', b === btn));
    renderFav();
  });
});

// B 伴奏：选择本地歌曲入 B 队列
const openBBtn = $('openBBtn');
if (openBBtn) openBBtn.addEventListener('click', async () => {
  const entries = await av.pickFiles();
  if (entries && entries.length) addEntries(entries, 'B');
});
const openBFolderBtn = $('openBFolderBtn');
if (openBFolderBtn) openBFolderBtn.addEventListener('click', async () => {
  const entries = await av.pickFolder();
  if (entries && entries.length) addEntries(entries, 'B');
});

// B 伴奏：计时/进度由 rAF 的 updateBTransport 统一刷新；<audio> 仅解码失败时作后备
if (bAudio) {
  bAudio.addEventListener('ended', () => { bOnNaturalEnd(); });
}

// 播放模式：order 顺序 / loop 单曲循环 / shuffle 随机
let bPmode = 'order';
document.querySelectorAll('.play-modes .pm-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    bPmode = btn.dataset.pmode;
    document.querySelectorAll('.play-modes .pm-btn').forEach((b) => b.classList.toggle('active', b === btn));
  });
});

function bQueueTracks() { return tracks.filter((t) => t.deck === 'B'); }

// 下一首：顺序/单曲 → 列表下一首（末尾回第一首）；随机 → 列表任意一首
function bPickNext() {
  const list = bQueueTracks();
  if (!list.length) return;
  const idx = list.findIndex((t) => t.id === currentBId);
  let next;
  if (bPmode === 'shuffle') {
    next = list[Math.floor(Math.random() * list.length)];
  } else {
    next = (idx >= 0 && idx < list.length - 1) ? list[idx + 1] : list[0];
  }
  if (next && next.id !== currentBId) loadTrackB(next.id);
}

// 上一首：无论何种模式，都回到历史中上一首播放过的曲目
function bPrev() {
  if (bHistIdx > 0) {
    bHistIdx--;
    const id = bHist[bHistIdx];
    if (id) loadTrackB(id);
  }
}

const B_PAUSE_SVG = '<path d="M7 5h3v14H7zM14 5h3v14h-3z" fill="currentColor"/>';
const B_PLAY_SVG = '<path d="M8 5v14l11-7z" fill="currentColor"/>';
function syncBPauseIcon() {
  const ic = $('bPauseIcon');
  if (ic) ic.innerHTML = bPlaying ? B_PAUSE_SVG : B_PLAY_SVG;
}
function bTogglePause() {
  if (!currentBId) return;
  if (bBuffer) {
    if (bPlaying) bPause(); else bResume();
  } else if (bAudio) {
    if (bAudio.paused) bAudio.play().catch(() => {}); else bAudio.pause();
  }
  syncBPauseIcon();
  renderB();
}

const bPrevBtn = $('bPrevBtn');
const bPauseBtn = $('bPauseBtn');
const bNextBtn = $('bNextBtn');
if (bPrevBtn) bPrevBtn.addEventListener('click', bPrev);
if (bPauseBtn) bPauseBtn.addEventListener('click', bTogglePause);
if (bNextBtn) bNextBtn.addEventListener('click', bPickNext);

function bNextOnEnded() {
  const list = bQueueTracks();
  if (!list.length) return;
  if (bPmode === 'loop') {
    if (bBuffer) bStartSource(0);
    else if (bAudio) { bAudio.currentTime = 0; bAudio.play().catch(() => {}); }
    return;
  }
  bPickNext();
}

// B 波形缩放：8 档（全曲 → 按拍/时间倍率聚焦局部），+ 放大 − 缩小
let bZoomIdx = 0;
const B_ZOOM_STEPS = BEAT_STEPS.length;
const zBIn = $('zoomBIn');
const zBOut = $('zoomBOut');
function updateBZoom() {
  if (zBIn) zBIn.disabled = bZoomIdx >= B_ZOOM_STEPS - 1;
  if (zBOut) zBOut.disabled = bZoomIdx <= 0;
}
if (zBIn) zBIn.addEventListener('click', () => {
  bZoomIdx = Math.min(bZoomIdx + 1, B_ZOOM_STEPS - 1);
  updateBZoom(); drawWaveB();
});
if (zBOut) zBOut.addEventListener('click', () => {
  bZoomIdx = Math.max(bZoomIdx - 1, 0);
  updateBZoom(); drawWaveB();
});
updateBZoom();

// B 波形：单击定位到对应位置（与缩放窗口同口径）
const waveBEl = document.querySelector('.wave-b');
if (waveBEl) {
  waveBEl.addEventListener('click', (e) => {
    if (!currentBId) return;
    const dur = bDur();
    if (dur <= 0) return;
    const r = waveBEl.getBoundingClientRect();
    const frac = clamp((e.clientX - r.left) / r.width, 0, 1);
    const winDur = Math.min(bWinDur(), dur);
    const cur = bCurSec();
    const winStart = clamp(cur - winDur / 2, 0, Math.max(0, dur - winDur));
    bSeek(winStart + frac * winDur);
    drawWaveB();
  });
}

// 右键菜单动作委托
$('ctxMenu').addEventListener('click', async (e) => {
  const item = e.target.closest('.ctx-item, .ctx-star');
  if (!item) return;
  const t = tracks.find((x) => x.id === menuTrackId);
  if (!t) { closeMenu(); return; }
  const act = item.dataset.act;
  if (act === 'load') loadTrackById(t.id);
  else if (act === 'fav') { t.favorite = !t.favorite; saveTracks(); renderList(); }
  else if (act === 'rate') { t.rating = Number(item.dataset.val) || 0; saveTracks(); renderList(); }
  else if (act === 'folder') av.openInFolder(t.path);
  else if (act === 'cover') await pickAndSetCover(t);
  else if (act === 'remove') {
    tracks = tracks.filter((x) => x.id !== t.id);
    if (currentTrackId === t.id) currentTrackId = null;
    if (currentBId === t.id) {
      currentBId = null;
      bStopSource(); bBuffer = null; bPlaying = false; bPaused = false; bOffset = 0;
      if (bAudio) { bAudio.pause(); bAudio.removeAttribute('src'); bAudio.load(); }
    }
    bHist = bHist.filter((x) => x !== t.id);
    bHistIdx = currentBId ? bHist.indexOf(currentBId) : -1;
    saveTracks(); renderList();
  }
  closeMenu();
});
document.addEventListener('click', (e) => { if (!e.target.closest('#ctxMenu')) closeMenu(); });
document.addEventListener('scroll', () => closeMenu(), true);
document.addEventListener('blur', closeMenu);

// 跳转到指定秒（PCM 引擎优先，降级 HTMLAudio）
function seekTo(sec) {
  const dur = audioDur();
  if (dur <= 0) return;
  const s = clamp(sec, 0, dur);
  if (engineReady && engine) engine.seekSec(s);
  else if (state.audioReady) audio.currentTime = s;
  drawWave();
}

// 指针 x → 当前缩放窗口内对应的绝对秒（与 drawWave 窗口同口径）
function waveFracToSec(clientX) {
  const el = document.querySelector('.wave-a');
  const r = el.getBoundingClientRect();
  const frac = clamp((clientX - r.left) / r.width, 0, 1);
  const dur = audioDur();
  if (dur <= 0) return 0;
  const winDur = currentWinDur();
  const cur = audioCur();
  const winStart = clamp(cur - winDur / 2, 0, Math.max(0, dur - winDur));
  return winStart + frac * winDur;
}

// 波形：单击定位；按住左右拖拽。手搓模式 = 鼠标搓碟（按拖动方向出声，松手停住）；
// 自转模式 = 低增量微调位置（不主动出声）。
const waveEl = document.querySelector('.wave-a');
const scrub = { on: false, moved: false, startX: 0, startSec: 0, lastX: 0, lastT: 0, rate: 0 };
waveEl.addEventListener('pointerdown', (e) => {
  if (!state.audioReady) return;
  ensureCtx(); // 拖拽属用户手势，在此解锁/挂接音频上下文
  scrub.on = true; scrub.moved = false; scrub.rate = 0;
  scrub.startX = e.clientX; scrub.lastX = e.clientX; scrub.lastT = performance.now();
  scrub.startSec = audioCur();
  try { waveEl.setPointerCapture(e.pointerId); } catch (_) {}
});
waveEl.addEventListener('pointermove', (e) => {
  if (!scrub.on || !state.audioReady) return;
  if (Math.abs(e.clientX - scrub.startX) > 4) scrub.moved = true;
  if (!scrub.moved) return;

  const now = performance.now();
  const dt = Math.max(0.016, (now - scrub.lastT) / 1000);
  const vx = (e.clientX - scrub.lastX) / dt;
  scrub.lastX = e.clientX; scrub.lastT = now;
  // 目标搓动速率：右拉倒放(负)、左拉近放(正)；钳制峰值；低于轻拖阈值视为停住
  let target = clamp(-vx * 0.006, -1.5, 1.5);
  if (Math.abs(target) < 0.02) target = 0;
  // 主线程一阶平滑抑制鼠标抖动；读指针只由引擎按速率连续插值推进，不再 seek 硬切，避免跳点破音
  scrub.rate = scrub.rate + (target - scrub.rate) * 0.3;
});
const endScrub = () => {
  scrub.on = false; scrub.rate = 0;
  if (engineReady && engine) engine.setRate(0); // 松手搓碟停住
};
waveEl.addEventListener('pointerup', endScrub);
waveEl.addEventListener('pointercancel', endScrub);
waveEl.addEventListener('click', (e) => {
  if (scrub.moved) { scrub.moved = false; return; } // 拖拽结束，不重复触发点击定位
  if (!state.audioReady) return;
  seekTo(waveFracToSec(e.clientX));
});

// 波形缩放：+ 进一档聚焦局部（按拍：每屏拍数递减），− 退一档；共 8 档
function updateZoomBtns() {
  $('zoomIn').disabled = zoomIdx >= BEAT_STEPS.length - 1;
  $('zoomOut').disabled = zoomIdx <= 0;
}
$('zoomIn').addEventListener('click', () => {
  zoomIdx = Math.min(zoomIdx + 1, BEAT_STEPS.length - 1);
  updateZoomBtns();
  drawWave();
});
$('zoomOut').addEventListener('click', () => {
  zoomIdx = Math.max(zoomIdx - 1, 0);
  updateZoomBtns();
  drawWave();
});
updateZoomBtns();

// ---- 底部 5 条竖推子：BPM速度 / 声调 / 高音 / 中音 / 低音 ----
function applyEQ() {
  if (engineReady && engine && engine.setEQ) engine.setEQ(fader.bass, fader.mid, fader.treble);
}

// 声调推子 → 引擎独立变调（不变速）
function applyPitch() {
  if (engineReady && engine && engine.setPitch) engine.setPitch(fader.pitch);
}

// 实时刷新 BPM / KEY 读数：BPM=识别BPM×速度倍率（BPM推子）；KEY=原调性按声调推子半音转调
function refreshMetaReadout() {
  if (trackBpm > 0) {
    $('bpmValue').textContent = (trackBpm * faderRateMul()).toFixed(1);
  } else {
    $('bpmValue').textContent = '--.-';
  }
  $('keyValue').textContent = transposeKey(trackKey, fader.pitch);
}

function setFader(box, v) {
  const key = box.dataset.fader;
  const rail = box.querySelector('.fader-rail');
  const knob = rail.querySelector('.fader-knob');
  const valEl = box.querySelector('.fader-val');
  const led = box.querySelector('.fader-led');
  const min = Number(rail.dataset.min), max = Number(rail.dataset.max);
  v = Math.round(v);
  v = Math.max(min, Math.min(max, v));
  fader[key] = v;
  const ratio = (v - min) / (max - min);
  knob.style.top = (ratio * 100) + '%';
  valEl.textContent = (v > 0 ? '+' : '') + v;
  if (led) led.classList.toggle('on', v === 0);
  if (key === 'treble' || key === 'mid' || key === 'bass') applyEQ();
  if (key === 'pitch') applyPitch();
  if (key === 'bpm' || key === 'pitch') refreshMetaReadout();
}

document.querySelectorAll('.v-fader').forEach((box) => {
  const rail = box.querySelector('.fader-rail');
  const knob = rail.querySelector('.fader-knob');
  const min = Number(rail.dataset.min), max = Number(rail.dataset.max);
  const applyFromY = (clientY) => {
    const r = rail.getBoundingClientRect();
    let ratio = (clientY - r.top) / r.height;
    ratio = Math.max(0, Math.min(1, ratio));
    const v = Math.round(min + ratio * (max - min));
    setFader(box, v);
  };
  // 点按/拖动竖槽：按下即跳转，随后跟随鼠标纵向拖动
  const start = (e) => {
    e.preventDefault();
    applyFromY(e.clientY);
    let dragging = true;
    const move = (ev) => { if (dragging) applyFromY(ev.clientY); };
    const end = () => { dragging = false; document.removeEventListener('mousemove', move); document.removeEventListener('mouseup', end); };
    document.addEventListener('mousemove', move);
    document.addEventListener('mouseup', end);
  };
  rail.addEventListener('mousedown', start);
  knob.addEventListener('mousedown', start);
  // 推子右侧重置图标：该路竖推回到 0
  const resetBtn = box.querySelector('.fader-reset');
  if (resetBtn) resetBtn.addEventListener('click', () => setFader(box, 0));
  // 初始 0 位点亮绿灯并把拨片放到中位
  const led = box.querySelector('.fader-led');
  if (led) led.classList.add('on');
  setFader(box, fader[box.dataset.fader] || 0);
});

// 节拍相位对齐：把 A 当前拍微调到与 B 同一拍相位（只做小于半拍的前后微调，不做大跳）
function syncBeats() {
  const b = bTrack();
  if (!(trackBpm > 0) || !b || !(b.bpm > 0)) return;
  const dur = audioDur();
  if (dur <= 0) return;
  const aSec = audioCur();
  const bSec = bCurSec();
  const beatA = 60 / trackBpm;
  const beatB = 60 / b.bpm;
  const offA = trackOffset || 0;
  const offB = b.offset || 0;
  // 带偏移网格：B 距其当前拍的拍内相位；A 取自己附近拍号，把相位换成 B 的，消除前奏零点差
  const phiB = (((bSec - offB) % beatB) + beatB) % beatB;
  const nA = Math.round((aSec - offA) / beatA);
  let target = offA + nA * beatA + phiB;
  seekTo(clamp(target, 0, dur));
}
// SYNC：按 B 盘当前曲 BPM 反推速度倍率写入 A，再把两曲拍相位对齐；缺数据则回中位
$('syncBtn').addEventListener('click', () => {
  const box = document.querySelector('.v-fader[data-fader="bpm"]');
  if (!box) return;
  const b = bTrack();
  if (trackBpm > 0 && b && b.bpm > 0) {
    const mul = b.bpm / trackBpm;             // A 匹配 B 所需倍率
    let v = Math.round(200 * (mul - 1));      // 反推推子值（faderRateMul: 1 + v/100*0.50）
    v = Math.max(-100, Math.min(100, v));
    setFader(box, v);
    syncBeats();                              // 速度对齐后，对齐拍相位
  } else {
    setFader(box, 0);
  }
});
// 对KEY：按 B 盘当前曲根音算最近半音差，写入 A 的声调推子；缺数据则回中位
$('keySyncBtn').addEventListener('click', () => {
  const box = document.querySelector('.v-fader[data-fader="pitch"]');
  if (!box) return;
  const b = bTrack();
  const ai = keyIndex(trackKey);
  const bi = b ? keyIndex(b.key) : -1;
  if (ai >= 0 && bi >= 0) {
    let semi = ((bi - ai) % 12 + 12) % 12;
    if (semi > 6) semi -= 12;                 // 取最近移调方向，避免绕远半圈
    semi = Math.max(-12, Math.min(12, semi));
    setFader(box, semi);
  } else {
    setFader(box, 0);
  }
});

// dev：命令行 --dev-audio 自动载入并播放
av.onDevLoad((f) => {
  if (!f || !f.url) return;
  loadTrack(f, true);
});

$('playBtn').addEventListener('click', () => {
  if (!state.audioReady || $('playBtn').disabled) return;
  ensureCtx(); // 用户手势里创建/恢复 AudioContext 并挂接引擎输出
  state.playing = !state.playing;
  refreshTransportIcon();
  if (!state.playing) {
    // 暂停：引擎停转 + 降级音频一并暂停，杜绝残留发声
    if (engineReady && engine) engine.setRate(0);
    if (!audio.paused) audio.pause();
  } else if (!engineReady) {
    audio.play().catch(() => {});
  }
});

audio.addEventListener('loadedmetadata', () => {
  if (isFinite(audio.duration) && audio.duration > 0) {
    $('duration').textContent = fmtTime(audio.duration);
  }
});
audio.addEventListener('canplay', () => {
  state.audioReady = true;
  setPlayEnabled(true);
  $('trackSub').textContent = `${fmtTime(audio.duration)} · 就绪`;
});
audio.addEventListener('ended', () => {
  state.playing = false;
  refreshTransportIcon();
});
audio.addEventListener('error', () => {
  state.audioReady = false;
  setPlayEnabled(false);
  $('trackSub').textContent = '⚠ 无法载入该文件：格式不支持或文件损坏';
});

// ---------------- 基准按钮 ----------------
document.querySelectorAll('.rpm-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.rpm-btn').forEach((b) => b.classList.remove('active'));
    btn.classList.add('active');
    state.baseRpm = Number(btn.dataset.rpm);
  });
});

// ---------------- 搓碟模式切换：自转 / 手搓 ----------------
document.querySelectorAll('.mode-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.mode-btn').forEach((b) => b.classList.remove('active'));
    btn.classList.add('active');
    state.mode = btn.dataset.mode;
  });
});

// ---------------- A 盘 HOT CUE 1-8 ----------------
// 左键：空槽记当前位置；已有位置则跳转。右键：清除该记忆点。
function persistCuesA() {
  const t = tracks.find((x) => x.id === currentTrackId);
  if (t) { t.cuesA = cues.slice(); saveTracks(); }
}
function refreshCueButtons() {
  document.querySelectorAll('.ahc').forEach((btn) => {
    const i = Number(btn.dataset.ahc) - 1;
    const set = cues[i] != null;
    btn.classList.toggle('set', set);
    btn.textContent = set ? fmtTime(cues[i]) : `CUE ${i + 1}`;
    if (set) {
      const c = CUE_COLORS[i];
      btn.style.color = c;
      btn.style.borderColor = c;
      btn.style.background = c + '22';
    } else {
      btn.style.color = '';
      btn.style.borderColor = '';
      btn.style.background = '';
    }
  });
}
document.querySelectorAll('.ahc').forEach((btn) => {
  const i = Number(btn.dataset.ahc) - 1;
  btn.addEventListener('click', () => {
    if (!state.audioReady) return;
    if (cues[i] == null) { cues[i] = audioCur(); persistCuesA(); }
    else seekTo(cues[i]);
    refreshCueButtons();
  });
  btn.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    cues[i] = null;
    persistCuesA();
    refreshCueButtons();
  });
});

// ---------------- B 盘 PAD：HOT CUE 记录/跳转/清除 + LOOP 拍数循环 ----------------
function persistCuesB() {
  const t = tracks.find((x) => x.id === currentBId);
  if (t) { t.cuesB = bCues.slice(); saveTracks(); }
}
function refreshPads() {
  document.querySelectorAll('.pad').forEach((btn) => {
    const i = Number(btn.dataset.pad) - 1;
    btn.classList.remove('set', 'active');
    if (padMode === 'hotcue') {
      const set = bCues[i] != null;
      btn.classList.toggle('set', set);
      btn.textContent = set ? fmtTime(bCues[i]) : `CUE ${i + 1}`;
      btn.title = '左键：记录/跳转 · 右键：清除';
      if (set) {
        const c = CUE_COLORS[i];
        btn.style.color = c; btn.style.borderColor = c; btn.style.background = c + '22';
      } else {
        btn.style.color = ''; btn.style.borderColor = ''; btn.style.background = '';
      }
    } else {
      btn.textContent = LOOP_BEATS[i];
      btn.title = `${LOOP_BEATS[i]} 拍 LOOP`;
      btn.style.color = ''; btn.style.borderColor = ''; btn.style.background = '';
      if (bLoopIdx === i) btn.classList.add('active');
    }
  });
}
document.querySelectorAll('.pad-mode').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.pad-mode').forEach((b) => b.classList.remove('active'));
    btn.classList.add('active');
    padMode = btn.dataset.padmode;
    refreshPads();
  });
});
document.querySelectorAll('.pad').forEach((btn) => {
  const i = Number(btn.dataset.pad) - 1;
  btn.addEventListener('click', () => {
    if (!currentBId) return;
    if (padMode === 'hotcue') {
      if (bCues[i] == null) { bCues[i] = bCurSec(); persistCuesB(); }
      else bSeek(bCues[i]);
    } else {
      toggleLoop(i);
    }
    refreshPads();
  });
  btn.addEventListener('contextmenu', (e) => {
    e.preventDefault();
    if (padMode === 'hotcue') { bCues[i] = null; persistCuesB(); }
    else exitLoop();
    refreshPads();
  });
});

// ---------------- Crossfader 位置持久化（推子本体在独立悬浮窗，主窗只留入口） ----------------
function persistCrossfade() {
  try { localStorage.setItem('airvinyl.crossfade', String(crossfade)); } catch (_) {}
}
function restoreCrossfade() {
  try {
    const v = Number(localStorage.getItem('airvinyl.crossfade'));
    if (isFinite(v)) applyCrossfade(v);
  } catch (_) {}
}

const afXfaderBtn = $('afXfaderBtn');
if (afXfaderBtn) afXfaderBtn.addEventListener('click', () => av.openXfader());

// ---- 两路实时 RMS 采集 + 向独立电平窗上报 ----
function rmsOf(analyser) {
  if (!analyser) return 0;
  const buf = new Uint8Array(analyser.fftSize);
  analyser.getByteTimeDomainData(buf);
  let sum = 0;
  for (let i = 0; i < buf.length; i++) {
    const v = (buf[i] - 128) / 128;
    sum += v * v;
  }
  return Math.sqrt(sum / buf.length);
}
let lastMeterAt = 0;
function reportMeter(now) {
  if (!av.sendXfader) return;
  if (now - lastMeterAt < 100) return;
  lastMeterAt = now;
  av.sendXfader({
    xf: crossfade,
    a: lastGainA,
    b: lastGainB,
    type: curveType,
    reverse: curveReverse,
    amt: currentAmt(),
    amtEqual: curveAmtEqual,
    amtLinear: curveAmtLinear,
    rmsA: rmsOf(analyserA),
    rmsB: rmsOf(analyserB),
    playingA: state.playing,
    playingB: bPlaying,
  });
  if (av.sendSettings) {
    av.sendSettings({
      swapped: state.swapped,
      debugVisible: state.debugVisible,
      hostIp: state.hostIp,
      peer: state.peer,
      packets: state.packets,
      baseRpm: state.baseRpm,
      diagText: state.diagText,
    });
  }
}

// ---------------- 热键映射 ----------------
const HOTKEY_STORE = 'airvinyl.hotkeys.v1';
const HOTKEY_DEFAULTS = {
  'a-play': 'Space',
  'b-play': 'Enter',
  'b-prev': 'Comma',
  'b-next': 'Period',
  'a-zoom-in': 'Equal',
  'a-zoom-out': 'Minus',
  'b-zoom-in': 'BracketLeft',
  'b-zoom-out': 'BracketRight',
  'sync': 'KeyL',
  'keysync': 'KeyK',
  'xf-left': 'KeyZ',
  'xf-center': 'KeyX',
  'xf-right': 'KeyC',
};
for (let i = 0; i < 8; i++) HOTKEY_DEFAULTS[`a-cue-${i + 1}`] = `Digit${i + 1}`;
for (let i = 0; i < 8; i++) HOTKEY_DEFAULTS[`b-pad-${i + 1}`] = ['KeyQ', 'KeyW', 'KeyE', 'KeyR', 'KeyA', 'KeyS', 'KeyD', 'KeyF'][i];

function clickAHC(i) { const b = document.querySelectorAll('.ahc')[i]; if (b) b.click(); }
function clickPad(i) { const b = document.querySelectorAll('.pad')[i]; if (b) b.click(); }

const HOTKEY_ACTIONS = [
  { id: 'a-play', group: 'A 盘', label: '播放 / 暂停', run: () => { const b = $('playBtn'); if (b) b.click(); } },
  { id: 'b-play', group: 'B 盘', label: '播放 / 暂停', run: () => bTogglePause() },
  { id: 'b-prev', group: 'B 盘', label: '上一首', run: () => bPrev() },
  { id: 'b-next', group: 'B 盘', label: '下一首', run: () => bPickNext() },
  { id: 'a-zoom-in', group: 'A 盘', label: '波形放大', run: () => { const b = $('zoomIn'); if (b) b.click(); } },
  { id: 'a-zoom-out', group: 'A 盘', label: '波形缩小', run: () => { const b = $('zoomOut'); if (b) b.click(); } },
  { id: 'b-zoom-in', group: 'B 盘', label: '波形放大', run: () => { const b = $('zoomBIn'); if (b) b.click(); } },
  { id: 'b-zoom-out', group: 'B 盘', label: '波形缩小', run: () => { const b = $('zoomBOut'); if (b) b.click(); } },
  { id: 'sync', group: '混音', label: 'SYNC 对齐 BPM', run: () => { const b = $('syncBtn'); if (b) b.click(); } },
  { id: 'keysync', group: '混音', label: '对 KEY', run: () => { const b = $('keySyncBtn'); if (b) b.click(); } },
  { id: 'xf-left', group: '推子', label: '推到全 A', run: () => applyCrossfade(-1) },
  { id: 'xf-center', group: '推子', label: '回到居中', run: () => applyCrossfade(0) },
  { id: 'xf-right', group: '推子', label: '推到全 B', run: () => applyCrossfade(1) },
];
for (let i = 0; i < 8; i++) HOTKEY_ACTIONS.push({ id: `a-cue-${i + 1}`, group: 'A 盘', label: `CUE ${i + 1}`, run: () => clickAHC(i) });
for (let i = 0; i < 8; i++) HOTKEY_ACTIONS.push({ id: `b-pad-${i + 1}`, group: 'B 盘', label: `PAD ${i + 1}`, run: () => clickPad(i) });

let hotkeyMap = { ...HOTKEY_DEFAULTS };
let bindingActionId = null;
let keysPanelOpen = false;

function loadHotkeys() {
  try {
    const raw = localStorage.getItem(HOTKEY_STORE);
    const user = raw ? JSON.parse(raw) : {};
    hotkeyMap = { ...HOTKEY_DEFAULTS, ...user };
  } catch (_) { hotkeyMap = { ...HOTKEY_DEFAULTS }; }
}
function saveHotkeys() {
  try { localStorage.setItem(HOTKEY_STORE, JSON.stringify(hotkeyMap)); } catch (_) {}
}

function keyLabel(code) {
  if (!code) return '—';
  const map = {
    Space: '空格', Enter: '回车', Comma: ',', Period: '.', Equal: '=', Minus: '-',
    BracketLeft: '[', BracketRight: ']', ArrowLeft: '←', ArrowRight: '→', ArrowUp: '↑', ArrowDown: '↓',
  };
  if (map[code]) return map[code];
  if (code.startsWith('Digit')) return code.slice(5);
  if (code.startsWith('Key')) return code.slice(3);
  return code;
}

const keysPanel = $('keysPanel');
const keysBody = $('keysBody');

function renderKeysPanel() {
  if (!keysBody) return;
  const groups = [...new Set(HOTKEY_ACTIONS.map((a) => a.group))];
  keysBody.innerHTML = '';
  for (const g of groups) {
    const wrap = document.createElement('div');
    wrap.className = 'keys-group';
    const gTitle = document.createElement('div');
    gTitle.className = 'keys-group-title';
    gTitle.textContent = g;
    wrap.appendChild(gTitle);
    for (const act of HOTKEY_ACTIONS.filter((a) => a.group === g)) {
      const row = document.createElement('div');
      row.className = 'keys-row';
      const label = document.createElement('span');
      label.className = 'keys-label';
      label.textContent = act.label;
      const keyEl = document.createElement('button');
      keyEl.className = 'keys-key' + (bindingActionId === act.id ? ' binding' : '');
      keyEl.textContent = bindingActionId === act.id ? '按按键…' : keyLabel(hotkeyMap[act.id]);
      keyEl.addEventListener('click', () => {
        bindingActionId = bindingActionId === act.id ? null : act.id;
        renderKeysPanel();
      });
      const clear = document.createElement('button');
      clear.className = 'keys-clear';
      clear.title = '清除该绑定';
      clear.textContent = '✕';
      clear.addEventListener('click', () => {
        delete hotkeyMap[act.id];
        hotkeyMap[act.id] = HOTKEY_DEFAULTS[act.id] || null;
        saveHotkeys();
        renderKeysPanel();
      });
      row.appendChild(label);
      row.appendChild(keyEl);
      row.appendChild(clear);
      wrap.appendChild(row);
    }
    keysBody.appendChild(wrap);
  }
}

function openKeysPanel() {
  keysPanelOpen = true;
  if (keysPanel) keysPanel.classList.remove('hidden');
  renderKeysPanel();
}
function closeKeysPanel() {
  keysPanelOpen = false;
  bindingActionId = null;
  if (keysPanel) keysPanel.classList.add('hidden');
}

const keysClose = $('keysClose');
if (keysClose) keysClose.addEventListener('click', closeKeysPanel);
const keysReset = $('keysReset');
if (keysReset) keysReset.addEventListener('click', () => {
  hotkeyMap = { ...HOTKEY_DEFAULTS };
  saveHotkeys();
  renderKeysPanel();
});

// 推子三档按住状态：用于「按住一侧为基准，另一侧按住临时切过去，松开回到基准侧」
const XF_SIDE = { 'xf-left': 'left', 'xf-center': 'center', 'xf-right': 'right' };
const xfHeld = { left: false, center: false, right: false };

function xfApplySide(side) {
  if (side === 'left') applyCrossfade(-1);
  else if (side === 'right') applyCrossfade(1);
  else if (side === 'center') applyCrossfade(0);
}

function xfKeyDown(actionId) {
  const side = XF_SIDE[actionId];
  if (!side) return false;
  xfHeld[side] = true;
  xfApplySide(side); // 后按下的一侧临时生效
  return true;
}

function xfKeyUp(actionId) {
  const side = XF_SIDE[actionId];
  if (!side) return false;
  xfHeld[side] = false;
  // 对侧仍按住：回到对侧（基准侧）；否则保留当前位置
  if (side === 'right' && xfHeld.left) applyCrossfade(-1);
  else if (side === 'left' && xfHeld.right) applyCrossfade(1);
  else if (side === 'center') {
    if (xfHeld.left) applyCrossfade(-1);
    else if (xfHeld.right) applyCrossfade(1);
  }
  return true;
}

// 统一派发热键：主窗 document 键盘事件、以及悬浮窗/设置窗回传的按键都走这里
// down=true 按下 / false 松开；推子侧键支持按住临时回切
function dispatchHotkey(code, isRepeat, down = true) {
  if (bindingActionId || keysPanelOpen) return;
  const actionId = Object.keys(hotkeyMap).find((k) => hotkeyMap[k] === code);
  if (!actionId) return;
  if (XF_SIDE[actionId]) {
    if (down) { if (!isRepeat) xfKeyDown(actionId); }
    else xfKeyUp(actionId);
    return;
  }
  const act = HOTKEY_ACTIONS.find((a) => a.id === actionId);
  // 点按型动作（播放/暂停、上下首、缩放、CUE/PAD 等）只在按键按下时触发一次；
  // 松开（down=false）不再执行，避免 keyup 又 toggle 一次导致按住才暂停、松手恢复。
  if (act && !isRepeat && down) act.run();
}

// 窗口失焦时清空按住状态，避免 keyup 丢失导致卡在临时侧
window.addEventListener('blur', () => { xfHeld.left = xfHeld.center = xfHeld.right = false; });

document.addEventListener('keydown', (e) => {
  // 录制绑定中：捕获下一个按键（Esc 取消），不触发功能
  if (bindingActionId) {
    e.preventDefault();
    e.stopPropagation();
    if (e.code === 'Escape') { bindingActionId = null; renderKeysPanel(); return; }
    hotkeyMap[bindingActionId] = e.code;
    saveHotkeys();
    bindingActionId = null;
    renderKeysPanel();
    return;
  }
  if (keysPanelOpen) {
    if (e.code === 'Escape') closeKeysPanel();
    return;
  }
  const actionId = Object.keys(hotkeyMap).find((k) => hotkeyMap[k] === e.code);
  if (!actionId) return;
  e.preventDefault();
  if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
  dispatchHotkey(e.code, e.repeat);
});

document.addEventListener('keyup', (e) => {
  if (bindingActionId || keysPanelOpen) return;
  const actionId = Object.keys(hotkeyMap).find((k) => hotkeyMap[k] === e.code);
  if (!actionId) return;
  dispatchHotkey(e.code, false, false);
});

// ---------------- 启动 ----------------
window.addEventListener('resize', () => { fitDisc(); drawDisc(); drawWave(); drawWaveB(); });
requestAnimationFrame(() => { fitDisc(); drawDisc(); });
drawWave();
drawWaveB();
setPlayEnabled(false);
loadHotkeys();
restoreCurve();
restoreCrossfade();
loadTracks();
renderList();
pumpAnalyzer();
av.getStatus().then(handleStatus).catch(() => {});
requestAnimationFrame(tick);

// 顶栏涂鸦 logo：边界连通域把纯白背景抠成透明（字母内腹白被黑描边封闭，予以保留）
(function brandGlyphMask() {
  const img = document.getElementById('brandGlyph');
  if (!img) return;
  img.addEventListener('load', () => {
    const c = document.createElement('canvas');
    c.width = img.naturalWidth;
    c.height = img.naturalHeight;
    const ctx = c.getContext('2d');
    ctx.drawImage(img, 0, 0);
    const d = ctx.getImageData(0, 0, c.width, c.height);
    const px = d.data, W = c.width, H = c.height, n = W * H;
    const state = new Uint8Array(n); // 0=保留 1=背景
    const q = [];
    const white = (i) => { const o = i * 4; return px[o] >= 235 && px[o + 1] >= 235 && px[o + 2] >= 235; };
    const seed = (i) => { if (state[i] === 0 && white(i)) { state[i] = 1; q.push(i); } };
    for (let x = 0; x < W; x++) { seed(x); seed((H - 1) * W + x); }
    for (let y = 0; y < H; y++) { seed(y * W); seed(y * W + W - 1); }
    while (q.length) {
      const i = q.pop();
      const y = (i / W) | 0, x = i % W;
      const nb = [[x + 1, y], [x - 1, y], [x, y + 1], [x, y - 1]];
      for (const [nx, ny] of nb) {
        if (nx < 0 || nx >= W || ny < 0 || ny >= H) continue;
        const ni = ny * W + nx;
        if (state[ni] === 0 && white(ni)) { state[ni] = 1; q.push(ni); }
      }
    }
    for (let i = 0; i < n; i++) { if (state[i] === 1) px[i * 4 + 3] = 0; }
    ctx.putImageData(d, 0, 0);
    img.src = c.toDataURL('image/png');
  });
})();
