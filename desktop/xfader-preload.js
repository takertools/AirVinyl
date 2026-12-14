/**
 * 独立 Crossfader 推子悬浮窗 · 预加载脚本
 * 订阅主渲染层上报的混音数据；回发推子 / 两路电平增益控制量；置顶 / 关闭桥接。
 */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('xfader', {
  /** 订阅混音数据：{ xf, a, b, mode, amt, rmsA, rmsB, playingA, playingB } */
  onData: (cb) => {
    const handler = (_evt, payload) => cb(payload);
    ipcRenderer.on('xfader:data', handler);
    return () => ipcRenderer.removeListener('xfader:data', handler);
  },
  /** 回发控制量：{ xf?, mode?, amt? } */
  sendControl: (payload) => ipcRenderer.send('xfader:control', payload),
  /** 切换窗口置顶，返回是否已置顶 */
  togglePin: async () => ipcRenderer.invoke('xfader:toggle-pin'),
  /** 关闭悬浮窗 */
  close: () => ipcRenderer.invoke('xfader:close'),
});
