const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('phoneCast', {
  getInitialState: () => ipcRenderer.invoke('get-initial-state'),
  rotateQr: () => ipcRenderer.invoke('rotate-qr'),
  disconnect: () => ipcRenderer.invoke('disconnect'),
  setConfig: (config) => ipcRenderer.invoke('set-config', config),
  saveScreenshot: (dataUrl) => ipcRenderer.invoke('save-screenshot', dataUrl),
  toggleFullscreen: () => ipcRenderer.invoke('toggle-fullscreen'),
  onEvent: (callback) => {
    const listener = (_event, payload) => callback(payload);
    ipcRenderer.on('server-event', listener);
    return () => ipcRenderer.removeListener('server-event', listener);
  },
  onFullscreenChanged: (callback) => {
    const listener = (_event, isFull) => callback(isFull);
    ipcRenderer.on('fullscreen-changed', listener);
    return () => ipcRenderer.removeListener('fullscreen-changed', listener);
  },
});
