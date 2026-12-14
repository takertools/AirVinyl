/**
 * AirVinyl 桌面版 · 本地服务端
 *
 * 对齐手机 App 现有 DVS 协议（无需任何第三方软件，全部走系统自带网络能力）：
 *   UDP 9000  控制报文 JSON
 *     转速： {"x":..,"y":..,"z":..,"touch":0|1,"deck":1..4,"s":灵敏度}
 *     脉冲： {"play":1,"deck":N}
 *   TCP 8078  连通自检状态页（手机 probeAsync 只判断可达性）
 *   mDNS      在局域网广播 _airvinyl._tcp，供后续手机端自动发现电脑
 *
 * 倍率口径与手机本体一致：基准 33⅓ RPM = 1.0×，Ω33 = 2π·33.3333/60 rad/s，
 * rate = ω·s / Ω33，死区 0.05，限幅 ±4。顺时针为正（正放），逆时针为负（倒放）。
 */

const dgram = require('dgram');
const net = require('net');
const os = require('os');
const fs = require('fs');
const path = require('path');

// 临时诊断：把 CD/Vinyl 抓盘报文与输出倍率落盘，便于定位按住未制动问题（验收后移除）
const CD_DEBUG_LOG = path.join(os.tmpdir(), 'airvinyl_cd_debug.log');
let _lastDebugKey = '';
function debugCd(line, key) {
  if (key === _lastDebugKey) return;
  _lastDebugKey = key;
  try { fs.appendFileSync(CD_DEBUG_LOG, `[${new Date(Date.now()).toISOString()}] ${line}\n`); } catch (_) {}
}

const UDP_PORT = 9000;
const TCP_PROBE_PORT = 8078;

const RPM_BASE = 33.3333;
const OMEGA_33 = (2 * Math.PI * RPM_BASE) / 60;
const MAX_RATE = 4.0;
const IDLE_TIMEOUT_MS = 500;
// 输入角速度低通（先滤波再进状态机，对齐安卓 filteredWz）；tau 越小越跟手
const INPUT_TAU_SEC = 0.008;
// 状态机输出后的平滑：柔化起步 / 反向承认 / 松手的倍率阶跃，tau 越大越柔（略增滞后）
const SMOOTH_TAU_SEC = 0.012;
// UDP 包间隔限幅（秒）：丢包/迟到时不让斜率与超前预测失真
const DT_MIN_SEC = 0.001;
const DT_MAX_SEC = 0.060;
// 输入抗尖峰：快速换向时陀螺仪冲击/网络抖动会产生孤立尖峰（用户实测 ±6~8 突跳），
// 三帧中值 + 相邻帧跳变剔除 + 绝对限幅压掉，避免一下冲成漂移。
const SPIKE_LIMIT = 20.0;     // 输入角速度绝对限幅 rad/s（仅防极端爆值；正常高速不削顶，倍率上限由引擎 ±4 兜底）
const SPIKE_JUMP = 5.0;       // 相邻帧跳变超过该值 rad/s 判为孤立冲击，新值减半衰减
const BIAS_TAU_SEC = 1.5;     // 零偏跟踪时间常数（长：取摆动的直流均值，分离陀螺残偏）
const BIAS_MAX = 0.8;         // 零偏估计上限 rad/s，防把手动慢转误当偏置
const BIAS_LOCK_OMEGA = 0.05; // 偏置只在 |ω| 低于此值（真静止）时跟踪；匀速慢转冻结，不吃转速

// ---- 搓碟防抖状态机常量 ----
// 注意：PC 收到的是网络包（有抖动/丢包），门槛比手机本地本体放宽，避免小动作、
// 缓慢回搓被判 0 造成「断触」；回弹保护只保留最基本的一条。
const STILL_OMEGA = 0.025;      // 静止地板 rad/s
const DEAD_RATE = 0.018;        // 死区倍率
const START_RATE = 0.022;       // 起步门槛
const STOP_RATE = 0.010;        // 停止门槛
const BRAKE_SLOPE = -5.0;       // 急停判定斜率
const BRAKE_HOLD_MS = 60;       // 刹车保护保持（短：只挡急停回弹尾巴，不压正常回搓）
const BRAKE_ALLOW_RATE = 0.030; // 刹车期内放行反向的幅度
const SLOPE_TAU_SEC = 0.020;    // 斜率低通时间常数（加重：压急停瞬间斜率尖峰，防预测过冲）
const LEAD_SEC = 0.030;         // 超前预测时间（收窄：快速甩动后预测残留更小，防漂移）
const LEAD_FULL_OMEGA = 1.0;    // 预测满幅角速度
const LEAD_CLAMP = 0.25;        // 预测项幅度钳幅（倍率/角速度量级）

function clamp(v, lo, hi) {
  return v < lo ? lo : (v > hi ? hi : v);
}

function median3(a, b, c) {
  return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
}

/** 枚举本机所有非内网回环的 IPv4 地址；物理网卡排在虚拟网卡之前，供界面展示与手机填写。 */
function localIPv4() {
  const VIRTUAL = /vmnet|vmware|wsl|hyper-?v|virtual|vethernet|tap-?loopback|docker|vethernet/i;
  const phys = [];
  const virt = [];
  const ifaces = os.networkInterfaces();
  for (const name of Object.keys(ifaces)) {
    for (const it of ifaces[name]) {
      if (it.family === 'IPv4' && !it.internal) {
        const entry = { iface: name, addr: it.address };
        (VIRTUAL.test(name) ? virt : phys).push(entry);
      }
    }
  }
  return phys.concat(virt);
}

class AirVinylServer {
  /**
   * @param {(event: string, payload: object) => void} onEvent 推给渲染层的回调
   */
  constructor(onEvent) {
    this.onEvent = onEvent || (() => {});
    this.udp = null;
    this.tcp = null;
    this.bonjour = null;
    this.published = null;

    /** @type {Map<string, {addr:string, port:number, packets:number, lastSeen:number}>} */
    this.peers = new Map();
    this.packetsTotal = 0;
    this.rate = 0;
    this.omega = 0;
    // 独立 crossfade 通道：由推子机(role=fader)维护，搓碟机的包不再把它冲回居中；离线也保持最后值
    this.xfRemote = 0;
    this.lastDataAt = 0;
    this.lastSampleTs = 0;
    this.mdnsState = 'off';
    this._idleTimer = null;

    // 搓碟防抖状态机状态
    this.wzF = 0;
    this.wzBias = 0;            // 在线估计的陀螺仪 z 轴残偏（静止段慢估，运动时冻结）
    this._rawPrev = 0;          // 抗尖峰：上一帧采纳的输入角速度
    this._rawHist = [];         // 三帧输入历史（中值滤波）
    this.prevWz = 0;
    this.angNet = 0;            // 诊断：手机转角净值 ∫wz dt
    this.angPos = 0;            // 诊断：正向转角累计（正放）
    this.angNeg = 0;            // 诊断：反向转角累计（倒放，负值）
    this.rateNet = 0;           // 诊断：读指针位置净值 ∫rate dt
    this.peakWz = 0;            // 诊断：本次搓动 |滤波后ω| 峰值（静态记录，不用盯实时）
    this.slopeSmoothed = 0;
    this.spinning = false;
    this.playDir = 0;          // 1 正放 / -1 倒放 / 0 静止
    this.revSinceTs = 0;
    this.revPeak = 0;
    this.brakeUntilTs = 0;
  }

  start() {
    this._startUdp();
    this._startTcp();
    this._startMdns();
    this._idleTimer = setInterval(() => this._watchIdle(), 200);
    this._statusTimer = setInterval(() => this._publishStatus(), 2000);
    this._publishStatus();
  }

  stop() {
    if (this._idleTimer) clearInterval(this._idleTimer);
    if (this._statusTimer) clearInterval(this._statusTimer);
    try { this.udp && this.udp.close(); } catch (_) {}
    try { this.tcp && this.tcp.close(); } catch (_) {}
    try { this.published && this.published.stop(); } catch (_) {}
    try { this.bonjour && this.bonjour.destroy(); } catch (_) {}
    this.udp = null;
    this.tcp = null;
  }

  // ---------------------------------------------------------- UDP

  _startUdp() {
    this.udp = dgram.createSocket('udp4');
    this.udp.on('error', (err) => {
      this.onEvent('status', { error: 'UDP 监听失败：' + err.message });
    });
    this.udp.on('message', (buf, rinfo) => this._handleMessage(buf, rinfo));
    this.udp.bind(UDP_PORT, '0.0.0.0');
  }

  _handleMessage(buf, rinfo) {
    let json;
    try {
      json = JSON.parse(buf.toString('utf8'));
    } catch (_) {
      return; // 非 JSON 包忽略
    }

    const key = rinfo.address;
    const isNewPeer = !this.peers.has(key);
    let peer = this.peers.get(key);
    if (!peer) {
      peer = { addr: rinfo.address, port: rinfo.port, packets: 0, lastSeen: 0 };
      this.peers.set(key, peer);
    }
    peer.port = rinfo.port;
    peer.lastSeen = Date.now();
    peer.packets += 1;
    this.packetsTotal += 1;
    if (isNewPeer) { this.angNet = 0; this.angPos = 0; this.angNeg = 0; this.rateNet = 0; this.peakWz = 0; } // 新设备上线，诊断统计从零计

    // 播放 / 暂停脉冲
    if (json.play === 1 || json.play === true) {
      this.onEvent('play', { deck: Number(json.deck) || 1, peer: key });
      this._publishStatus();
      return;
    }

    const now = Date.now();
    let dtSec = this.lastSampleTs ? (now - this.lastSampleTs) / 1000 : 0.016;
    this.lastSampleTs = now;
    dtSec = clamp(dtSec, DT_MIN_SEC, DT_MAX_SEC);

    const z = Number(json.z) || 0;
    const sens = Number(json.s) || 1;
    const touch = json.touch === 1 || json.touch === true;
    const op = typeof json.op === 'string' ? json.op : 'vinyl';
    const src = typeof json.src === 'string' ? json.src : '?';
    const role = typeof json.role === 'string' ? json.role : '';
    const deck = Number(json.deck) || 1;
    // crossfader 位置：-1 全 A、0 居中、+1 全 B（手机横推渐变器）
    const xf = clamp(Number(json.xf) || 0, -1, 1);

    // ---- 角色分流：推子机(role=fader)只更新独立推子通道，不喂搓碟状态机；
    //      搓碟机(role=deck)只喂搓碟状态机，不覆盖推子通道；旧包无角色则兼容旧行为。 ----
    if (role === 'fader') {
      this.xfRemote = xf;
      // 推子机：只下发推子位置，不带 touch/op/z/rate 等搓碟字段，避免覆盖搓碟机的抓盘制动状态
      this.onEvent('data', {
        role: 'fader',
        xf: this.xfRemote, peer: key,
        packets: peer.packets, total: this.packetsTotal,
      });
      if (isNewPeer) this._publishStatus();
      return;
    }
    if (role === 'deck') {
      // 搓碟机：包内 xf 不写入推子通道，避免把推子机推好的位置冲回居中
    } else {
      // 旧版手机无 role 字段：维持兼容，包内 xf 直接生效
      this.xfRemote = xf;
    }

    // 手机外发的 z 未取负；PC 端约定顺时针（正放）为正，这里取负对齐手机本体方向。
    // 抗尖峰：绝对限幅 → 三帧中值 → 输入低通。注意：绝不能"沿用上一帧值"——
    // 高速甩完突然静止时，信号从大值跳回 0 会被误判成孤立尖峰，旧高速值被锁住，
    // 输入永不归零、速率卡死倒转。
    let wzRaw = clamp(-z * sens, -SPIKE_LIMIT, SPIKE_LIMIT);
    const inputStill = Math.abs(wzRaw) < STILL_OMEGA;
    if (inputStill) {
      // 输入确已静止：清空中值历史与上帧残留，滤波值直接拉零，兜底防卡死。
      this._rawHist.length = 0;
      this._rawPrev = 0;
      this.wzF = 0;
    } else {
      this._rawHist.push(wzRaw);
      if (this._rawHist.length > 3) this._rawHist.shift();
      let med = this._rawHist.length === 3
        ? median3(this._rawHist[0], this._rawHist[1], this._rawHist[2])
        : wzRaw;
      // 跳变过大（单帧尖峰）时把新值减半衰减，不回抱旧值；不保持上一帧。
      if (this._rawPrev !== 0 && Math.abs(med - this._rawPrev) > SPIKE_JUMP) {
        med = med * 0.5;
      }
      this._rawPrev = med;
      const kIn = 1 - Math.exp(-dtSec / INPUT_TAU_SEC);
      this.wzF += (med - this.wzF) * kIn;
    }
    // 零偏跟踪：用很长时间常数取 wz 的直流均值当残偏。只在真静止段跟踪（|ω|<BIAS_LOCK_OMEGA），
    // 匀速慢转/大幅甩动都冻结——否则转速会被长常数均值误当零偏扣掉，回搓对称被破坏，
    // 几次来回净累积成高速漂移。限幅防止把持续手动慢转误当零偏。
    const kBias = 1 - Math.exp(-dtSec / BIAS_TAU_SEC);
    if (Math.abs(this.wzF) < BIAS_LOCK_OMEGA) {
      this.wzBias += (this.wzF - this.wzBias) * kBias;
    }
    this.wzBias = clamp(this.wzBias, -BIAS_MAX, BIAS_MAX);
    let wz = this.wzF - this.wzBias;
    if (inputStill) wz = 0; // 静止帧强制零偏不阻挡归零
    const targetRate = this._scratchState(now, dtSec, wz);

    // 状态机输出后的轻平滑：起步/搓动保持柔滑；一旦目标倍率为 0（松手/急停）走更陡的归零时间常数，
    // 不让残留速率缓慢滑行成漂移。
    const zeroTarget = targetRate === 0;
    const tau = zeroTarget ? 0.006 : SMOOTH_TAU_SEC;
    const k = 1 - Math.exp(-dtSec / tau);
    this.rate += (targetRate - this.rate) * k;
    if (Math.abs(this.rate) < 0.005) this.rate = 0;
    this.omega = this.rate * OMEGA_33;
    // 诊断累计按扣偏置前的原始滤波角速度算转角净值（反映手机真实净偏）；位置净值按实际 rate 累计。
    // 净值持久保留，不随空闲复位清零，停住后仍能看清累积结果。
    this.angNet += this.wzF * dtSec;
    if (this.wzF > 0) this.angPos += this.wzF * dtSec; else this.angNeg += this.wzF * dtSec;
    this.rateNet += this.rate * dtSec;
    if (Math.abs(this.wzF) > this.peakWz) this.peakWz = Math.abs(this.wzF);
    this.lastDataAt = now;

    const zBucket = Math.round(Math.abs(z) * 10) / 10;
    debugCd(`src=${src} op=${op} touch=${touch ? 1 : 0} z=${z.toFixed(4)} rate=${this.rate.toFixed(4)} wzF=${this.wzF.toFixed(4)}`,
      `${src}|${op}|${touch ? 1 : 0}|${zBucket}`);

    const rpm = (this.omega * 60) / (2 * Math.PI);

    this.onEvent('data', {
      omega: this.omega,
      z,
      rate: this.rate,
      rpm,
      sens,
      touch,
      op,
      deck,
      role,
      xf: this.xfRemote,
      peer: key,
      packets: peer.packets,
      total: this.packetsTotal,
      angNet: this.angNet,
      angPos: this.angPos,
      angNeg: this.angNeg,
      rateNet: this.rateNet,
      wzF: this.wzF,
      bias: this.wzBias,
      peakWz: this.peakWz,
    });
    // 只有新设备上线才刷新全量状态；连续控制包只发 data，避免每包重排界面
    if (isNewPeer) this._publishStatus();
  }

  /**
   * 搓碟防抖状态机（对齐手机「盘」模式）：静止地板、死区、起步/停止门槛、
   * 反向持续确认、急停刹车保护、斜率超前预测。输入角速度 wz（rad/s，顺时针为正），
   * 输出最终倍率（已限幅 ±MAX_RATE）。
   */
  _scratchState(now, dtSec, wz) {
    dtSec = Math.max(dtSec, 1e-3);

    // 斜率低通 + 超前预测
    const slope = (wz - this.prevWz) / dtSec;
    this.prevWz = wz;
    this.slopeSmoothed += (slope - this.slopeSmoothed) * (1 - Math.exp(-dtSec / SLOPE_TAU_SEC));
    let lead = clamp(this.slopeSmoothed * LEAD_SEC, -LEAD_CLAMP, LEAD_CLAMP);
    const leadScale = Math.min(1, Math.abs(wz) / LEAD_FULL_OMEGA);
    lead *= leadScale;
    let predicted = wz + lead;
    if (wz >= 0 && predicted < 0) predicted = 0;
    if (wz < 0 && predicted > 0) predicted = 0;

    let rate = clamp(predicted / OMEGA_33, -MAX_RATE, MAX_RATE);
    const ar = Math.abs(rate);

    // 急停刹车保护：正转中猛地按住，之后 0.9s 内小幅度倒放压回 0
    if (wz > 0 && this.slopeSmoothed <= BRAKE_SLOPE) {
      this.brakeUntilTs = now + BRAKE_HOLD_MS;
    }
    const braking = this.brakeUntilTs !== 0 && now < this.brakeUntilTs;
    if (braking && rate < 0 && ar < BRAKE_ALLOW_RATE) {
      rate = 0;
      this.spinning = false; this.playDir = 0;
      this.revSinceTs = 0; this.revPeak = 0;
    }

    if (Math.abs(wz) < STILL_OMEGA) {
      rate = 0;
      this.spinning = false; this.playDir = 0;
      this.revSinceTs = 0; this.revPeak = 0;
    } else {
      const want = ar < DEAD_RATE ? 0 : (rate > 0 ? 1 : -1);
      if (want === 0) {
        rate = 0;
        this.spinning = false; this.playDir = 0;
        this.revSinceTs = 0; this.revPeak = 0;
      } else if (this.playDir !== 0 && want !== this.playDir) {
        // 反向：与正向同一起步门槛，幅度够即承认；不再加持续计时，避免回搓被延迟吃掉、
        // 几次来回后位置净累积成漂移。
        if (ar >= START_RATE) {
          this.playDir = want;
          this.revSinceTs = 0; this.revPeak = 0;
          this.spinning = true;
        } else {
          rate = 0; this.spinning = false;
        }
      } else {
        this.revSinceTs = 0; this.revPeak = 0;
        if (!this.spinning) {
          if (ar < START_RATE) rate = 0;
          else { this.spinning = true; this.playDir = want; }
        } else {
          this.playDir = want;
          if (ar < STOP_RATE) { rate = 0; this.spinning = false; this.playDir = 0; }
        }
      }
    }
    return rate;
  }

  _resetScratchState() {
    this.wzF = 0;
    this.wzBias = 0;
    this._rawPrev = 0;
    this._rawHist = [];
    this.prevWz = 0;
    this.slopeSmoothed = 0;
    this.spinning = false;
    this.playDir = 0;
    this.revSinceTs = 0;
    this.revPeak = 0;
    this.brakeUntilTs = 0;
  }

  _watchIdle() {
    if (this.lastDataAt && Date.now() - this.lastDataAt > IDLE_TIMEOUT_MS) {
      this._resetScratchState();
      if (this.rate !== 0) {
        this.rate = 0;
        this.omega = 0;
        this.onEvent('data', {
          omega: 0, z: 0, rate: 0, rpm: 0,
          sens: 1, touch: false, deck: 1,
          peer: this._lastPeer(), packets: 0, total: this.packetsTotal,
        });
      }
      this._publishStatus();
    }
  }

  _lastPeer() {
    let last = null;
    let ts = 0;
    for (const p of this.peers.values()) {
      if (p.lastSeen > ts) { ts = p.lastSeen; last = p.addr; }
    }
    return last;
  }

  // ---------------------------------------------------------- TCP 自检

  _startTcp() {
    this.tcp = net.createServer((socket) => {
      socket.end('AirVinyl PC online\r\n');
    });
    // 8078 仅作连通自检探针，控制主通道是 UDP 9000；自检端口被占用时静默降级，不打扰界面。
    this.tcp.on('error', (err) => {
      console.warn('[AirVinyl] TCP 自检端口未启用：', err.message);
    });
    this.tcp.listen(TCP_PROBE_PORT, '0.0.0.0');
  }

  // ---------------------------------------------------------- mDNS 广播

  _startMdns() {
    try {
      const Bonjour = require('bonjour-service').default;
      this.bonjour = new Bonjour();
      this.published = this.bonjour.publish({
        name: 'AirVinyl PC',
        type: 'airvinyl',
        protocol: 'tcp',
        port: UDP_PORT,
        txt: { version: '0.1.0', platform: process.platform, role: 'host' },
      });
      this.mdnsState = 'broadcasting';
    } catch (err) {
      this.mdnsState = 'unavailable';
      this.onEvent('status', { error: 'mDNS 广播失败：' + err.message });
    }
  }

  // ---------------------------------------------------------- 状态

  _snapshot() {
    const peers = [];
    for (const p of this.peers.values()) {
      peers.push({
        addr: p.addr,
        port: p.port,
        packets: p.packets,
        lastSeen: p.lastSeen,
        active: Date.now() - p.lastSeen < IDLE_TIMEOUT_MS,
      });
    }
    return {
      udpPort: UDP_PORT,
      tcpPort: TCP_PROBE_PORT,
      localIps: localIPv4(),
      peers,
      packetsTotal: this.packetsTotal,
      mdns: this.mdnsState,
      rate: this.rate,
    };
  }

  /** 渲染层就绪后主动拉取一次状态快照。 */
  getStatus() {
    return this._snapshot();
  }

  _publishStatus() {
    this.onEvent('status', this._snapshot());
  }
}

module.exports = { AirVinylServer, localIPv4, UDP_PORT, TCP_PROBE_PORT, OMEGA_33 };
