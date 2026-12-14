/**
 * 独立「设置」悬浮窗 · 渲染
 * 承载：A/B 摆放切换、调试开关与调试数据（本机服务 / 已连接设备 / 基准 / 诊断净值）、热键入口、扫码快连。
 * 数据由主窗经主进程转发（settings:data）；动作回发主窗（settings:control）。
 */
const state = {
  swapped: false,
  debugVisible: false,
  hostIp: '',
  peer: '暂无设备',
  packets: 0,
  baseRpm: 33.333,
  diagText: '',
  lastQrIp: '',
};

const swapBtn = document.getElementById('swapBtn');
const debugBtn = document.getElementById('debugBtn');
const debugBody = document.getElementById('debugBody');
const hotkeysBtn = document.getElementById('hotkeysBtn');
const pinBtn = document.getElementById('pinBtn');
const closeBtn = document.getElementById('closeBtn');

const dbgHost = document.getElementById('dbgHost');
const dbgPeer = document.getElementById('dbgPeer');
const dbgPackets = document.getElementById('dbgPackets');
const dbgBase = document.getElementById('dbgBase');
const dbgDiag = document.getElementById('dbgDiag');

const qrImg = document.getElementById('qrImg');
const qrAddr = document.getElementById('qrAddr');
const qrPort = document.getElementById('qrPort');
const qrRefreshBtn = document.getElementById('qrRefreshBtn');

async function loadQr() {
  if (!window.settings || !window.settings.getPairQr) return;
  try {
    const q = await window.settings.getPairQr();
    if (!q) return;
    if (q.dataUrl) {
      qrImg.src = q.dataUrl;
      qrImg.style.display = '';
    } else {
      qrImg.removeAttribute('src');
      qrImg.style.display = 'none';
    }
    qrAddr.textContent = q.ip || '未检测到本机 IP';
    qrPort.textContent = String(q.port || 9000);
  } catch (e) {
    qrAddr.textContent = '二维码生成失败';
  }
}

function render() {
  swapBtn.textContent = state.swapped ? 'B/A' : 'A/B';
  debugBtn.classList.toggle('active', state.debugVisible);
  debugBtn.textContent = state.debugVisible ? '隐藏数据' : '显示数据';
  debugBody.classList.toggle('hidden', !state.debugVisible);

  dbgHost.textContent = state.hostIp ? `UDP 9000 · TCP 8078 · ${state.hostIp}` : '检测中';
  dbgPeer.textContent = state.peer;
  dbgPackets.textContent = String(state.packets);
  dbgBase.textContent = `${state.baseRpm.toFixed(2)} RPM = 1.00×`;
  dbgDiag.textContent = state.diagText || '—';
}

if (window.settings) {
  // 焦点在设置窗时，键盘热键回传主窗统一派发
  window.addEventListener('keydown', (e) => {
    if (e.code === 'Escape' || e.ctrlKey || e.metaKey || e.altKey) return;
    window.settings.sendControl({ hotkey: e.code, down: true });
  });
  window.addEventListener('keyup', (e) => {
    if (e.code === 'Escape' || e.ctrlKey || e.metaKey || e.altKey) return;
    window.settings.sendControl({ hotkey: e.code, down: false });
  });
  closeBtn.addEventListener('click', () => window.settings.close());
  pinBtn.addEventListener('click', async () => {
    const pinned = await window.settings.togglePin();
    pinBtn.classList.toggle('pinned', !!pinned);
  });
  swapBtn.addEventListener('click', () => window.settings.sendControl({ action: 'swap' }));
  debugBtn.addEventListener('click', () => window.settings.sendControl({ action: 'toggle-debug' }));
  hotkeysBtn.addEventListener('click', () => window.settings.sendControl({ action: 'hotkeys' }));
  qrRefreshBtn.addEventListener('click', loadQr);
  loadQr();

  window.settings.onData((d) => {
    if (!d) return;
    if (typeof d.swapped === 'boolean') state.swapped = d.swapped;
    if (typeof d.debugVisible === 'boolean') state.debugVisible = d.debugVisible;
    if (typeof d.hostIp === 'string') {
      state.hostIp = d.hostIp;
      if (d.hostIp && d.hostIp !== state.lastQrIp) {
        state.lastQrIp = d.hostIp;
        loadQr();
      }
    }
    if (typeof d.peer === 'string') state.peer = d.peer;
    if (typeof d.packets === 'number') state.packets = d.packets;
    if (typeof d.baseRpm === 'number') state.baseRpm = d.baseRpm;
    if (typeof d.diagText === 'string') state.diagText = d.diagText;
    render();
  });
}

render();
