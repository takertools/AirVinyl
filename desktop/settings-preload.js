/**
 * 独立「设置」悬浮窗 · 预加载脚本
 * 设置窗是后续功能 / 杂项的容器；当前承载热键映射入口与占位分区。
 * 回发动作控制量；置顶 / 关闭桥接。
 */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('settings', {
  /** 订阅主窗下发的数据（预留）：payload 由主进程转发 */
  onData: (cb) => {
    const handler = (_evt, payload) => cb(payload);
    ipcRenderer.on('settings:data', handler);
    return () => ipcRenderer.removeListener('settings:data', handler);
  },
  /** 回发动作：{ action: 'hotkeys' | ... } */
  sendControl: (payload) => ipcRenderer.send('settings:control', payload),
  /** 切换窗口置顶，返回是否已置顶 */
  togglePin: async () => ipcRenderer.invoke('settings:toggle-pin'),
  /** 关闭悬浮窗 */
  close: () => ipcRenderer.invoke('settings:close'),
  /** 扫码快连：返回 { scheme, dataUrl, ips, ip, port } */
  getPairQr: async () => ipcRenderer.invoke('get-pair-qr'),
});
