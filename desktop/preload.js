/**
 * 预加载脚本：在渲染层暴露受控的 AirVinyl 接口。
 */

const { contextBridge, ipcRenderer } = require('electron');

function subscribe(channel, cb) {
  const handler = (_evt, payload) => cb(payload);
  ipcRenderer.on(channel, handler);
  return () => ipcRenderer.removeListener(channel, handler);
}

contextBridge.exposeInMainWorld('av', {
  /** 服务端状态：本机 IP、手机 peer、报文计数、mDNS、当前倍率 */
  onStatus: (cb) => subscribe('av:status', cb),
  /** 实时控制量：ω / RPM / 倍率 / 灵敏度 / 触点 / deck */
  onData: (cb) => subscribe('av:data', cb),
  /** 手机播放/暂停脉冲 */
  onPlay: (cb) => subscribe('av:play', cb),
  /** dev：自动载入指定曲目（仅命令行 --dev-audio 触发） */
  onDevLoad: (cb) => subscribe('av:dev-load', cb),
  /** 菜单「编辑 → 调试」勾选切换：payload 为是否显示诊断行 */
  onToggleDebug: (cb) => subscribe('av:toggle-debug', cb),
  /** 设置悬浮窗「热键映射」入口：通知主窗打开热键面板 */
  onOpenHotkeys: (cb) => subscribe('av:open-hotkeys', cb),
  /** 主动拉取一次当前服务端状态快照 */
  getStatus: async () => ipcRenderer.invoke('get-status'),
  /** 打开系统选曲器，返回 { name, path, url } 或 null（url 为 avfile:// 协议） */
  pickFile: async () => ipcRenderer.invoke('pick-file'),
  /** 多选音频文件，返回条目数组（可能为空） */
  pickFiles: async () => ipcRenderer.invoke('pick-files'),
  /** 选择文件夹并递归收集音频，返回条目数组 */
  pickFolder: async () => ipcRenderer.invoke('pick-folder'),
  /** 在系统管理器中定位文件 */
  openInFolder: async (p) => ipcRenderer.invoke('open-in-folder', p),
  /** 选择封面图片，返回 { dataUrl, name } 或 null */
  pickCover: async () => ipcRenderer.invoke('pick-cover'),
  /** 打开独立 Crossfader 推子悬浮窗 */
  openXfader: async () => ipcRenderer.invoke('xfader:open'),
  /** 打开独立「设置」悬浮窗 */
  openSettings: async () => ipcRenderer.invoke('settings:open'),
  /** 向设置悬浮窗上报设置 / 调试数据 */
  sendSettings: (payload) => ipcRenderer.send('settings:data', payload),
  /** 订阅设置悬浮窗下发的动作 { action: 'swap' | 'toggle-debug' | 'hotkeys' } */
  onSettingsControl: (cb) => subscribe('av:settings-control', cb),
  /** 向悬浮窗上报混音数据 { xf, a, b, trimA, trimB, rmsA, rmsB, playingA, playingB } */
  sendXfader: (payload) => ipcRenderer.send('xfader:data', payload),
  /** 订阅悬浮窗下发的控制量 { xf, trimA, trimB } */
  onXfaderControl: (cb) => subscribe('av:xfader-control', cb),
  /** 读取本地音频文件为 ArrayBuffer，供渲染层 decodeAudioData 进 PCM 引擎 */
  readAudio: async (p) => ipcRenderer.invoke('read-audio', p),
  /** 文件字节数（分块渐进载入用）；失败返回 -1 */
  audioSize: async (p) => ipcRenderer.invoke('audio-size', p),
  /** 按区间异步读取文件字节（先读首段快速解码，再后台补齐） */
  readAudioRange: async (p, offset, length) => ipcRenderer.invoke('read-audio-range', p, offset, length),
  appVersion: '0.1.0',
});
