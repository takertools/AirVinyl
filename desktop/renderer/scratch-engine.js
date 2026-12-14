/**
 * ScratchEngine —— PCM 读指针搓碟引擎（对齐手机版 AudioEngine / Mixxx callback thread）。
 *
 * 架构（参照 Mixxx 的实时音频回调线程）：
 *  - 主输出走 AudioWorklet（独立实时音频线程），读指针推进 / 线性插值 / 采样率比
 *    全部在音频线程完成，不被 UI 主线程重绘阻塞，根除主线程回调饥饿导致的破音。
 *  - AudioWorklet 不可用时降级为 ScriptProcessor（主线程，旧浏览器兜底）。
 *  - 曲目解码进 AudioBuffer，维护浮点读指针 pos（帧号）；倍率 >0 正放、<0 真倒带、
 *    |r|≤死区 静止制动，不依赖 HTMLAudio 的倍速限制。
 */
(function (global) {
  const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v);

  // AudioWorklet 处理器源码（Blob 内联，绕过 file:// 模块协议限制）
  const WORKLET_SRC = [
    'class ScratchProc extends AudioWorkletProcessor {',
    '  constructor() {',
    '    super();',
    '    this.channels = [];',
    '    this.sr = 44100;',
    '    this.len = 0;',
    '    this.pos = 0;',
    '    this.targetRate = 0;',
    '    this.audioRate = 0;',
    '    this._prevRate = 0;',
    '    this._posTick = 0;',
    '    this.port.onmessage = (m) => {',
    '      const d = m.data;',
    '      if (d.type === "load") {',
    '        this.channels = d.channels; this.sr = d.sampleRate; this.len = d.length;',
    '        this.pos = 0; this.targetRate = 0; this.audioRate = 0; this._prevRate = 0;',
    '      } else if (d.type === "rate") {',
    '        this.targetRate = Math.max(-4, Math.min(4, d.value));',
    '      } else if (d.type === "seek") {',
    '        this.pos = Math.max(0, Math.min(d.pos, this.len - 1));',
    '      }',
    '    };',
    '  }',
    '  process(inputs, outputs) {',
    '    const out = outputs[0];',
    '    const ch = out.length;',
    '    const len = out[0].length;',
    '    if (!this.len || !this.channels.length) {',
    '      for (let c = 0; c < ch; c++) out[c].fill(0);',
    '      return true;',
    '    }',
    '    // 静止制动（|r|≤死区）：直接静音并冻结读指针，零残留、可立即暂停',
    '    if (Math.abs(this.targetRate) <= 0.012) {',
    '      this.audioRate = 0; this._prevRate = 0;',
    '      for (let c = 0; c < ch; c++) out[c].fill(0);',
    '      this._emitPos();',
    '      return true;',
    '    }',
    '    // 输出采样率与曲目采样率不同，读指针按曲目帧推进，需乘比例',
    '    const srRatio = this.sr / sampleRate;',
    '    // 一阶平滑，抑制倍率阶跃爆音（对齐手机 0.85 系数）',
    '    const smoothed = this.audioRate + (this.targetRate - this.audioRate) * 0.85;',
    '    this.audioRate = smoothed;',
    '    const r0 = this._prevRate || 0;',
    '    const rStep = (smoothed - r0) / len;',
    '    let rr = r0;',
    '    const nCh = this.channels.length;',
    '    for (let i = 0; i < len; i++) {',
    '      let base = Math.floor(this.pos);',
    '      if (base < 0) base = 0;',
    '      if (base > this.len - 2) base = this.len - 2;',
    '      const nxt = Math.min(base + 1, this.len - 1);',
    '      const frac = this.pos - base;',
    '      for (let c = 0; c < ch; c++) {',
    '        const d = this.channels[Math.min(c, nCh - 1)];',
    '        const s0 = d[base];',
    '        const s1 = d[nxt];',
    '        out[c][i] = s0 + (s1 - s0) * frac;',
    '      }',
    '      this.pos += rr * srRatio;',
    '      rr += rStep;',
    '      if (this.pos >= this.len - 1) this.pos = this.len - 1;',
    '      if (this.pos < 0) this.pos = 0;',
    '    }',
    '    this._prevRate = smoothed;',
    '    this._emitPos();',
    '    return true;',
    '  }',
    '  _emitPos() {',
    '    this._posTick++;',
    '    if (this._posTick % 4 === 0) this.port.postMessage({ type: "pos", sec: this.pos / this.sr });',
    '  }',
    '}',
    'registerProcessor("scratch-proc", ScratchProc);',
  ].join('\n');

  class ScratchEngine {
    constructor(ctx) {
      this.ctx = ctx;
      this.buffer = null;
      this.pos = 0;            // 浮点帧号读指针（SP 降级用）
      this.targetRate = 0;
      this.audioRate = 0;
      this._prevRate = 0;
      this.node = null;        // ScriptProcessor 降级节点
      this.silentSrc = null;
      this._workletNode = null;
      this._mode = null;       // 'worklet' | 'sp'
      this._posSec = 0;        // worklet 回传的当前秒
      this._starting = false;
      this._st = null;        // SoundTouch 流式变调实例（主线程）
      this._pitchNode = null; // 搓碟输出后的变调处理节点
      this._pitchSemi = 0;    // 当前声调（半音）
      this._inter = null;
      this._out = null;
      // A 盘输出增益节点：默认直连 destination，app.js 可改接到 master 母线做 crossfader 混音
      this.outGain = ctx.createGain();
      this.outGain.gain.value = 1;
      this.outGain.connect(ctx.destination);
    }

    get ready() { return !!this.buffer; }
    get sampleRate() { return this.buffer ? this.buffer.sampleRate : 44100; }
    get channels() { return this.buffer ? this.buffer.numberOfChannels : 2; }
    get length() { return this.buffer ? this.buffer.length : 0; }
    get durationSec() { return this.length / this.sampleRate; }
    get positionSec() {
      return this._mode === 'worklet' ? this._posSec : this.pos / this.sampleRate;
    }

    load(buffer) {
      this.buffer = buffer;
      this.pos = 0;
      this.targetRate = 0;
      this.audioRate = 0;
      this._prevRate = 0;
      this._posSec = 0;
      if (this._mode === 'worklet' && this._workletNode) this._pushLoad();
    }

    seekSec(sec) {
      if (!this.buffer) return;
      const p = clamp(sec * this.sampleRate, 0, this.length - 1);
      this.pos = p;
      this._posSec = sec;
      if (this._mode === 'worklet' && this._workletNode) {
        this._workletNode.port.postMessage({ type: 'seek', pos: p });
      }
    }

    setRate(r) {
      this.targetRate = clamp(r, -4, 4);
      if (this._mode === 'worklet' && this._workletNode) {
        this._workletNode.port.postMessage({ type: 'rate', value: this.targetRate });
      }
    }

    // 三段 EQ：值 -100..100 映射到 ±12dB（bass/mid/treble）
    setEQ(bass, mid, treble) {
      if (!this._eq) return;
      const toDb = (v) => clamp(v / 100, -1, 1) * 12;
      this._eq.bass.gain.value = toDb(bass);
      this._eq.mid.gain.value = toDb(mid);
      this._eq.treble.gain.value = toDb(treble);
    }

    // 声调：±半音，独立变调不变速（SoundTouch 流式处理）
    setPitch(semi) {
      this._pitchSemi = semi;
      if (this._st) this._st.pitchSemitones = semi;
    }

    _pushLoad() {
      const chans = [];
      for (let c = 0; c < this.buffer.numberOfChannels; c++) {
        chans.push(this.buffer.getChannelData(c));
      }
      this._workletNode.port.postMessage({
        type: 'load', channels: chans,
        sampleRate: this.buffer.sampleRate, length: this.buffer.length,
      });
    }

    /** 挂接输出节点（需在用户手势里创建/恢复 AudioContext 后调用） */
    start() {
      if (this.node || this._workletNode || !this.ctx || this._starting) return;
      this._starting = true;
      this._startWorklet()
        .catch(() => this._startSP())
        .then(() => { this._starting = false; });
    }

    async _startWorklet() {
      if (!this.ctx.audioWorklet) throw new Error('no audioWorklet');
      const blob = new Blob([WORKLET_SRC], { type: 'text/javascript' });
      const url = URL.createObjectURL(blob);
      try {
        await this.ctx.audioWorklet.addModule(url);
      } finally {
        URL.revokeObjectURL(url);
      }
      const ch = this.channels;
      const node = new AudioWorkletNode(this.ctx, 'scratch-proc', {
        numberOfInputs: 0,
        numberOfOutputs: 1,
        outputChannelCount: [ch],
      });
      node.port.onmessage = (m) => {
        if (m.data.type === 'pos') this._posSec = m.data.sec;
      };
      // 三段 EQ 链：低音(lowshelf 200Hz) → 中音(peaking 1kHz) → 高音(highshelf 3kHz)，串到 destination
      const bass = this.ctx.createBiquadFilter();
      bass.type = 'lowshelf'; bass.frequency.value = 200; bass.gain.value = 0;
      const mid = this.ctx.createBiquadFilter();
      mid.type = 'peaking'; mid.frequency.value = 1000; mid.Q.value = 1; mid.gain.value = 0;
      const treble = this.ctx.createBiquadFilter();
      treble.type = 'highshelf'; treble.frequency.value = 3000; treble.gain.value = 0;
      this._eq = { bass, mid, treble };
      // 输出链：搓碟 worklet → EQ → destination
      // 注：独立变调(SoundTouch)不适合串在搓碟实时流上——倒放/停顿/跳读会被颗粒算法处理成不连续爆音，
      // 故音频链路先保持直通；声调推子暂只回写 KEY 显示，变调改走离线/其他方案再接回。
      node.connect(bass);
      bass.connect(mid); mid.connect(treble); treble.connect(this.outGain);
      this._workletNode = node;
      this._mode = 'worklet';
      // 就绪后补发当前曲目 / 位置 / 倍率，避免异步初始化期间状态丢失
      if (this.buffer) this._pushLoad();
      this.seekSec(this._posSec);
      this.setRate(this.targetRate);
    }

    _startSP() {
      const ch = this.channels;
      const node = this.ctx.createScriptProcessor(256, 0, ch);
      node.onaudioprocess = (e) => this.process(e.outputBuffer);
      const silent = this.ctx.createBuffer(1, 256, this.sampleRate);
      this.silentSrc = this.ctx.createBufferSource();
      this.silentSrc.buffer = silent;
      this.silentSrc.loop = true;
      this.silentSrc.connect(node);
      node.connect(this.outGain);
      this.silentSrc.start();
      this.node = node;
      this._mode = 'sp';
    }

    stop() {
      try { this._workletNode && this._workletNode.disconnect(); } catch (_) {}
      try { this.silentSrc && this.silentSrc.stop(); } catch (_) {}
      try { this.node && this.node.disconnect(); } catch (_) {}
      try { this.silentSrc && this.silentSrc.disconnect(); } catch (_) {}
      this.node = null;
      this.silentSrc = null;
      this._workletNode = null;
      this._mode = null;
    }

    // ScriptProcessor 降级路径：与旧版一致的主线程插值
    process(out) {
      if (!this.buffer) {
        for (let c = 0; c < out.numberOfChannels; c++) out.getChannelData(c).fill(0);
        return;
      }
      const ch = out.numberOfChannels;
      const len = out.length;
      const total = this.length;
      const srRatio = this.sampleRate / out.sampleRate;

      if (Math.abs(this.targetRate) <= 0.012) {
        this.audioRate = 0; this._prevRate = 0;
        for (let c = 0; c < ch; c++) out.getChannelData(c).fill(0);
        return;
      }

      const smoothed = this.audioRate + (this.targetRate - this.audioRate) * 0.85;
      this.audioRate = smoothed;
      const r0 = this._prevRate || 0;
      const rStep = (smoothed - r0) / len;
      let rr = r0;

      const chans = [];
      for (let c = 0; c < ch; c++) chans.push(this.buffer.getChannelData(c));

      for (let i = 0; i < len; i++) {
        let base = Math.floor(this.pos);
        if (base < 0) base = 0;
        if (base > total - 2) base = total - 2;
        const nxt = Math.min(base + 1, total - 1);
        const frac = this.pos - base;

        for (let c = 0; c < ch; c++) {
          const d = chans[c];
          const s0 = d[base];
          const s1 = d[nxt];
          out.getChannelData(c)[i] = s0 + (s1 - s0) * frac;
        }

        this.pos += rr * srRatio;
        rr += rStep;
        if (this.pos >= total - 1) this.pos = total - 1;
        if (this.pos < 0) this.pos = 0;
      }
      this._prevRate = smoothed;
    }
  }

  global.ScratchEngine = ScratchEngine;
})(window);
