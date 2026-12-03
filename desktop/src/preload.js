const { contextBridge, ipcRenderer, webUtils } = require('electron');

contextBridge.exposeInMainWorld('AlterBridge', {
  platform: 'windows',
  getState: () => ipcRenderer.invoke('get-state'),
  updateConfig: (patch) => ipcRenderer.invoke('update-config', patch),
  pickSaveDir: () => ipcRenderer.invoke('pick-save-dir'),
  pickFiles: (targetDeviceId) => ipcRenderer.invoke('pick-files', targetDeviceId),
  sendText: (text, targetDeviceId) => ipcRenderer.invoke('send-text', text, targetDeviceId),
  pasteAndSend: (targetDeviceId) => ipcRenderer.invoke('paste-and-send', targetDeviceId),
  sendClipboardImageData: (base64Png, targetDeviceId) =>
    ipcRenderer.invoke('send-clipboard-image', base64Png, targetDeviceId),
  sendFilesFromDrop: (fileList, targetDeviceId) => {
    const paths = [];
    for (const file of fileList) {
      try {
        const p = webUtils.getPathForFile(file);
        if (p) paths.push(p);
      } catch (_) {}
    }
    if (paths.length === 0) return Promise.resolve({ ok: false, error: 'Could not read dropped file path' });
    return ipcRenderer.invoke('send-paths', paths, targetDeviceId);
  },
  copyText: (text) => ipcRenderer.invoke('copy-text', text),
  copyImage: (filePath) => ipcRenderer.invoke('copy-image', filePath),
  getPreview: (filePath) => ipcRenderer.invoke('get-preview', filePath),
  openFile: (filePath) => ipcRenderer.invoke('open-file', filePath),
  showInFolder: (filePath) => ipcRenderer.invoke('show-in-folder', filePath),
  openUrl: (url) => ipcRenderer.invoke('open-url', url),
  refreshDiscovery: () => ipcRenderer.invoke('refresh-discovery'),
  connectIp: (ip, port) => ipcRenderer.invoke('connect-ip', ip, port),
  cancelTransfer: (transferId) => ipcRenderer.invoke('cancel-transfer', transferId),
  resumeTransfer: (transferId) => ipcRenderer.invoke('resume-transfer', transferId),
  togglePin: (id) => ipcRenderer.invoke('toggle-pin', id),
  runSpeedTest: (targetDeviceId) => ipcRenderer.invoke('run-speedtest', targetDeviceId),
  clearHistory: (includePinned) => ipcRenderer.invoke('clear-history', includePinned),
  checkUpdate: () => ipcRenderer.invoke('check-update'),
  downloadUpdate: () => ipcRenderer.invoke('download-update'),
  installUpdate: () => ipcRenderer.invoke('install-update'),
  reloadUi: () => ipcRenderer.invoke('reload-ui'),
  uiReady: () => ipcRenderer.invoke('ui-ready'),
  openReleases: () => ipcRenderer.invoke('open-releases'),
  onEvent: (callback) => {
    const handler = (_event, data) => callback(data);
    ipcRenderer.on('alterdrop-event', handler);
    return () => ipcRenderer.removeListener('alterdrop-event', handler);
  }
});
