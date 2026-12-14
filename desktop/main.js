/**
 * AirVinyl 桌面版 · 主进程
 * 创建窗口、启动本地服务端、转发控制事件到渲染层、提供选曲对话框。
 */

const { app, BrowserWindow, ipcMain, dialog, shell, protocol, net, Menu, nativeImage } = require('electron');
const path = require('path');
const fs = require('fs');
const os = require('os');
const QRCode = require('qrcode');
const { AirVinylServer } = require('./src/server');

// 支持收录进播放列表的音频扩展名
const AUDIO_EXTS = ['mp3', 'm4a', 'aac', 'wav', 'flac', 'ogg', 'opus', 'wma', 'ape', 'alac'];
const COVER_EXTS = ['jpg', 'jpeg', 'png', 'webp', 'bmp', 'gif'];

function toAvUrl(p) {
  return 'avfile:///' + encodeURI(p.replace(/\\/g, '/'));
}

/** 递归收集目录下所有音频文件的绝对路径（跳过隐藏目录）。 */
function collectAudio(dir, out) {
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return; }
  for (const e of entries) {
    if (e.name.startsWith('.')) continue;
    const full = path.join(dir, e.name);
    if (e.isDirectory()) collectAudio(full, out);
    else if (AUDIO_EXTS.includes(path.extname(e.name).slice(1).toLowerCase())) out.push(full);
  }
}

function fileEntry(p) {
  return { path: p, name: path.basename(p), url: toAvUrl(p) };
}

// 自定义本地文件协议：由主进程把选中的磁盘文件交给 Chromium 流式读取，
// 绕开渲染层 file:// 媒体加载限制（载入本地音乐用）。
protocol.registerSchemesAsPrivileged([
  { scheme: 'avfile', privileges: { secure: true, standard: false, supportFetchAPI: true, stream: true } },
]);

let win = null;
let server = null;
let xfaderWin = null;
let xfaderMenuItem = null;
let settingsWin = null;

// dev 联调：--dev-audio=<绝对路径> 自动载入该曲目并播放；生产不传此参数
const devAudio = (process.argv.map((a) => {
  const m = a.match(/^--dev-audio=(.*)$/);
  return m ? m[1] : null;
}).filter(Boolean))[0] || null;

// 单实例锁：避免重复开窗争抢 UDP 9000 端口（后开的实例直接退出）
if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (win) {
      if (win.isMinimized()) win.restore();
      win.focus();
    }
  });
}

function createWindow() {
  win = new BrowserWindow({
    width: 1480,
    height: 880,
    minWidth: 1324,
    minHeight: 813,
    backgroundColor: '#141619',
    title: 'AirVinyl',
    icon: path.join(__dirname, 'resources', 'app.ico'),
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      // 本地 file:// 音频需要允许加载本地资源（仅读取本机选中的文件）
      webSecurity: true,
    },
  });

  win.webContents.on('console-message', (_evt, level, message) => {
    console.log('[renderer]', message);
  });
  win.webContents.on('did-fail-load', (_evt, code, desc) => {
    console.log('[fail-load]', code, desc);
  });
  win.webContents.on('render-process-gone', (_evt, detail) => {
    console.log('[render-gone]', detail && detail.reason);
  });

  win.loadFile(path.join(__dirname, 'renderer', 'index.html'));

  // 中文菜单栏（autoHideMenuBar 下按 Alt 呼出）
  const menu = Menu.buildFromTemplate([
    {
      label: '文件',
      submenu: [
        { label: '退出', accelerator: 'Ctrl+Q', click: () => app.quit() },
      ],
    },
    {
      label: '编辑',
      submenu: [
        {
          label: '设置…',
          click: () => openSettingsWindow(),
        },
      ],
    },
    {
      label: '视图',
      submenu: [
        { label: '重新加载', accelerator: 'Ctrl+R', role: 'reload' },
        { label: '切换开发者工具', accelerator: 'F12', role: 'toggleDevTools' },
        { type: 'separator' },
        {
          label: 'AirCrossFader 推子窗', accelerator: 'F9', type: 'checkbox', checked: false,
          click: (item) => {
            if (item.checked) openXfaderWindow(); else closeXfaderWindow();
          },
        },
      ],
    },
    {
      label: '窗口',
      submenu: [
        { label: '最小化', role: 'minimize' },
        { label: '最大化', role: 'zoom' },
        { type: 'separator' },
        {
          label: '全屏', accelerator: 'F11',
          click: () => { if (win) win.setFullScreen(!win.isFullScreen()); },
        },
      ],
    },
    {
      label: '帮助',
      submenu: [
        {
          label: '关于 AirVinyl',
          click: () => dialog.showMessageBox(win, {
            type: 'info',
            title: '关于 AirVinyl',
            icon: nativeImage.createFromPath(path.join(__dirname, 'resources', 'logo.png')),
            message: 'AirVinyl PC Deck · 局域网 DVS 控制端',
            detail: 'TakeRtools',
          }),
        },
      ],
    },
  ]);
  Menu.setApplicationMenu(menu);

  if (devAudio) {
    win.webContents.once('did-finish-load', () => {
      const url = 'avfile:///' + encodeURI(devAudio.replace(/\\/g, '/'));
      win.webContents.send('av:dev-load', { name: path.basename(devAudio), url, path: devAudio });
    });
  }

  win.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: 'deny' };
  });
}

// ---------------- 独立 Crossfader 推子悬浮窗（推子 + 可伸缩电平区 + 两路增益） ----------------
function openXfaderWindow() {
  if (xfaderWin && !xfaderWin.isDestroyed()) { xfaderWin.focus(); syncXfaderMenu(true); return; }
  xfaderWin = new BrowserWindow({
    width: 400, height: 470,
    minWidth: 400, maxWidth: 400,
    minHeight: 300,
    backgroundColor: '#141619',
    title: 'AirCrossFader',
    icon: path.join(__dirname, 'resources', 'app.ico'),
    frame: false,
    resizable: true,
    alwaysOnTop: false,
    webPreferences: {
      preload: path.join(__dirname, 'xfader-preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  xfaderWin.loadFile(path.join(__dirname, 'renderer', 'xfader.html'));
  xfaderWin.on('closed', () => { xfaderWin = null; syncXfaderMenu(false); });
  syncXfaderMenu(true);
}

function closeXfaderWindow() {
  if (xfaderWin && !xfaderWin.isDestroyed()) xfaderWin.close();
}

function syncXfaderMenu(open) {
  const menu = Menu.getApplicationMenu();
  if (!menu) return;
  for (const top of menu.items) {
    const items = (top.submenu && top.submenu.items) || [];
    for (const it of items) {
      if (it.label === 'AirCrossFader 推子窗') it.checked = !!open;
    }
  }
}

// ---------------- 独立「设置」悬浮窗（功能 / 杂项容器） ----------------
function openSettingsWindow() {
  if (settingsWin && !settingsWin.isDestroyed()) { settingsWin.focus(); return; }
  settingsWin = new BrowserWindow({
    width: 400, height: 480,
    minWidth: 400, maxWidth: 400,
    minHeight: 240,
    backgroundColor: '#141619',
    title: '设置',
    icon: path.join(__dirname, 'resources', 'app.ico'),
    frame: false,
    resizable: true,
    alwaysOnTop: false,
    webPreferences: {
      preload: path.join(__dirname, 'settings-preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  settingsWin.loadFile(path.join(__dirname, 'renderer', 'settings.html'));
  settingsWin.on('closed', () => { settingsWin = null; });
}

function closeSettingsWindow() {
  if (settingsWin && !settingsWin.isDestroyed()) settingsWin.close();
}

/**
 * 扫码快连配对信息：从服务端状态取本机首选 IPv4 与端口，
 * 组装成 App 可解析的 airvinyl://connect? 链接。
 */
function pairInfo() {
  const s = server ? server.getStatus() : null;
  const ips = ((s && s.localIps) || []).map((i) => i.addr);
  const ip = ips.find((a) => a.startsWith('192.168')) || ips[0] || '';
  const port = (s && s.udpPort) || 9000;
  const probe = (s && s.tcpPort) || 8078;
  const name = encodeURIComponent(os.hostname() || 'AirVinyl PC');
  const scheme = ip
    ? `airvinyl://connect?ip=${encodeURIComponent(ip)}&port=${port}&probe=${probe}&name=${name}`
    : '';
  return { scheme, ips, ip, port, probe };
}

function startServer() {
  try {
    server = new AirVinylServer((event, payload) => {
      if (win && !win.isDestroyed()) {
        win.webContents.send('av:' + event, payload);
      }
    });
    server.start();
  } catch (err) {
    console.error('AirVinyl 服务端启动失败：', err);
    if (win && !win.isDestroyed()) {
      win.webContents.send('av:status', { error: String(err && err.message || err) });
    }
  }
}

app.whenReady().then(() => {
  // avfile:///<encoded-local-path> → 委托 Chromium 以 file:// 流式读取磁盘文件
  protocol.handle('avfile', (request) => {
    const rel = decodeURIComponent(request.url.replace(/^avfile:\/\/\/?/, ''));
    const fileUrl = 'file:///' + encodeURI(rel.replace(/\\/g, '/'));
    return net.fetch(fileUrl);
  });

  createWindow();
  startServer();

  ipcMain.handle('get-status', () => (server ? server.getStatus() : null));

  // 扫码快连：把配对链接渲染成二维码 DataURL 返回给设置悬浮窗
  ipcMain.handle('get-pair-qr', async () => {
    const info = pairInfo();
    if (!info.scheme) return { ...info, dataUrl: '' };
    try {
      const dataUrl = await QRCode.toDataURL(info.scheme, {
        width: 260,
        margin: 1,
        errorCorrectionLevel: 'M',
        color: { dark: '#111111', light: '#ffffff' },
      });
      return { ...info, dataUrl };
    } catch (e) {
      return { ...info, dataUrl: '', error: String((e && e.message) || e) };
    }
  });

  // 独立 Crossfader 推子窗：打开 / 关闭 / 置顶切换；主渲染层周期上报的数据转发给悬浮窗
  ipcMain.handle('xfader:open', () => { openXfaderWindow(); return true; });
  ipcMain.handle('xfader:close', () => { closeXfaderWindow(); return true; });
  ipcMain.handle('xfader:toggle-pin', () => {
    if (!xfaderWin || xfaderWin.isDestroyed()) return false;
    const next = !xfaderWin.isAlwaysOnTop();
    xfaderWin.setAlwaysOnTop(next);
    return next;
  });
  ipcMain.on('xfader:data', (_evt, payload) => {
    if (xfaderWin && !xfaderWin.isDestroyed()) xfaderWin.webContents.send('xfader:data', payload);
  });
  // 悬浮窗下发的控制量（crossfader 位置 / A·B 路电平增益）回传主渲染层
  ipcMain.on('xfader:control', (_evt, payload) => {
    if (win && !win.isDestroyed()) win.webContents.send('av:xfader-control', payload);
  });

  // 独立「设置」悬浮窗：打开 / 关闭 / 置顶切换；动作回传主渲染层
  ipcMain.handle('settings:open', () => { openSettingsWindow(); return true; });
  ipcMain.handle('settings:close', () => { closeSettingsWindow(); return true; });
  ipcMain.handle('settings:toggle-pin', () => {
    if (!settingsWin || settingsWin.isDestroyed()) return false;
    const next = !settingsWin.isAlwaysOnTop();
    settingsWin.setAlwaysOnTop(next);
    return next;
  });
  // 主窗上报的设置 / 调试数据 → 转发设置悬浮窗
  ipcMain.on('settings:data', (_evt, payload) => {
    if (settingsWin && !settingsWin.isDestroyed()) settingsWin.webContents.send('settings:data', payload);
  });
  // 设置窗下发的动作（对调 / 调试开关 / 打开热键）→ 回传主渲染层
  ipcMain.on('settings:control', (_evt, payload) => {
    if (!win || win.isDestroyed()) return;
    win.webContents.send('av:settings-control', payload);
  });

  ipcMain.handle('pick-file', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: '选择本地音频',
      filters: [
        { name: '音频文件', extensions: ['mp3', 'm4a', 'aac', 'wav', 'flac', 'ogg', 'opus'] },
        { name: '所有文件', extensions: ['*'] },
      ],
      properties: ['openFile'],
    });
    if (res.canceled || res.filePaths.length === 0) return null;
    const p = res.filePaths[0];
    const url = 'avfile:///' + encodeURI(p.replace(/\\/g, '/'));
    return { path: p, name: path.basename(p), url };
  });

  // 把本地音频字节读出来交给渲染层解码进 PCM 引擎（绕开 protocol body 流读不出的问题）
  ipcMain.handle('read-audio', async (_evt, p) => {
    const buf = await fs.promises.readFile(p);
    return buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength);
  });

  // 文件字节数（分块渐进载入用）；失败返回 -1
  ipcMain.handle('audio-size', async (_evt, p) => {
    try { const st = await fs.promises.stat(p); return st.size; } catch (_) { return -1; }
  });

  // 按区间异步读取文件字节（分块渐进载入：先读首段快速解码，再后台补齐）
  ipcMain.handle('read-audio-range', async (_evt, p, offset, length) => {
    const fd = await fs.promises.open(p, 'r');
    try {
      const buf = Buffer.alloc(length);
      const { bytesRead } = await fd.read(buf, 0, length, offset);
      const slice = buf.slice(0, bytesRead);
      return slice.buffer.slice(slice.byteOffset, slice.byteOffset + slice.byteLength);
    } finally {
      await fd.close();
    }
  });

  // 多选音频文件 → 返回条目数组
  ipcMain.handle('pick-files', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: '选择本地音乐（可多选）',
      filters: [
        { name: '音频文件', extensions: AUDIO_EXTS },
        { name: '所有文件', extensions: ['*'] },
      ],
      properties: ['openFile', 'multiSelections'],
    });
    if (res.canceled) return [];
    return res.filePaths.map(fileEntry);
  });

  // 选择文件夹 → 递归收集其中所有音频文件
  ipcMain.handle('pick-folder', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: '选择音乐文件夹',
      properties: ['openDirectory'],
    });
    if (res.canceled) return [];
    const out = [];
    for (const dir of res.filePaths) collectAudio(dir, out);
    return out.map(fileEntry);
  });

  // 在系统文件管理器中定位该文件
  ipcMain.handle('open-in-folder', (_evt, p) => {
    try { shell.showItemInFolder(p); return true; } catch (_) { return false; }
  });

  // 选择封面图片 → 读取为 dataURL（压缩在渲染层 canvas 完成）
  ipcMain.handle('pick-cover', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: '选择封面图片',
      filters: [{ name: '图片', extensions: COVER_EXTS }],
      properties: ['openFile'],
    });
    if (res.canceled || res.filePaths.length === 0) return null;
    const p = res.filePaths[0];
    const buf = fs.readFileSync(p);
    const ext = path.extname(p).slice(1).toLowerCase() || 'png';
    const mime = ext === 'jpg' ? 'image/jpeg' : ext === 'webp' ? 'image/webp' : `image/${ext}`;
    const b64 = Buffer.from(buf).toString('base64');
    return { dataUrl: `data:${mime};base64,${b64}`, name: path.basename(p) };
  });

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on('window-all-closed', () => {
  if (server) server.stop();
  if (process.platform !== 'darwin') app.quit();
});
