const {
  app,
  BrowserWindow,
  Tray,
  Menu,
  ipcMain,
  dialog,
  clipboard,
  shell,
  Notification,
  globalShortcut,
  nativeImage
} = require('electron');
const path = require('path');
const fs = require('fs');
const { ConfigStore } = require('./config-store');
const { LanEngine } = require('./lan-engine');
const { DesktopUpdater, APP_VERSION, RELEASES_PAGE_URL } = require('./updater');

let mainWindow = null;
let tray = null;
let isQuitting = false;
let configStore = null;
let engine = null;
let updater = null;
let uiReadyFlag = false;
let uiWatchdogTimer = null;

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    showMainWindow();
  });
}

function getTitleBarOverlayColors(theme) {
  if (theme === 'light') {
    return { color: '#f5f5f5', symbolColor: '#171717', height: 38 };
  }
  return { color: '#16181d', symbolColor: '#e7eaf0', height: 38 };
}

function showMainWindow() {
  if (!mainWindow) {
    createMainWindow();
    return;
  }
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
}

function emitToRenderer(type, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('alterdrop-event', { type, payload });
  }
}

function showDesktopNotice(title, body, onClick = null) {
  if (!Notification.isSupported()) return;
  const focused = mainWindow && !mainWindow.isDestroyed() && mainWindow.isFocused();
  if (focused) return;
  const iconPath = path.join(__dirname, '../assets/icon.png');
  const n = new Notification({
    title,
    body: body.length > 140 ? `${body.slice(0, 137)}...` : body,
    icon: fs.existsSync(iconPath) ? iconPath : undefined
  });
  if (onClick) n.on('click', onClick);
  n.show();
}

function createMainWindow() {
  const cfg = configStore.get();
  const iconPath = path.join(__dirname, '../assets/icon.png');

  mainWindow = new BrowserWindow({
    width: 520,
    height: 760,
    minWidth: 400,
    minHeight: 560,
    show: true,
    backgroundColor: cfg.theme === 'light' ? '#f5f5f5' : '#16181d',
    icon: fs.existsSync(iconPath) ? iconPath : undefined,
    titleBarStyle: 'hidden',
    titleBarOverlay: getTitleBarOverlayColors(cfg.theme),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false
    }
  });

  loadActiveHtml();

  mainWindow.on('close', (e) => {
    if (!isQuitting) {
      e.preventDefault();
      mainWindow.hide();
    }
  });
}

function loadActiveHtml() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  const activeHtml = updater.getActiveHtmlPath();
  const isCached = activeHtml !== updater.bundledHtmlPath;
  uiReadyFlag = false;
  clearTimeout(uiWatchdogTimer);
  mainWindow.loadFile(activeHtml);
  if (isCached) {
    uiWatchdogTimer = setTimeout(() => {
      if (!uiReadyFlag && mainWindow && !mainWindow.isDestroyed()) {
        updater.markUiBad();
        mainWindow.loadFile(updater.bundledHtmlPath);
      }
    }, 8000);
  }
}

function createTray() {
  const trayPath = path.join(__dirname, '../assets/tray.png');
  const icon = fs.existsSync(trayPath)
    ? nativeImage.createFromPath(trayPath)
    : nativeImage.createEmpty();
  tray = new Tray(icon);
  tray.setToolTip('AlterDrop — Instant LAN Transfer');

  const updateTrayMenu = () => {
    const peers = engine ? engine.getPeers().filter((p) => p.connected) : [];
    const statusLabel =
      peers.length > 0
        ? `Connected: ${peers.map((p) => p.deviceName).join(', ')}`
        : 'Searching same Wi-Fi...';

    const menu = Menu.buildFromTemplate([
      { label: statusLabel, enabled: false },
      { type: 'separator' },
      { label: 'Open AlterDrop', click: () => showMainWindow() },
      {
        label: 'Paste & Send Clipboard',
        click: async () => {
          try {
            await handlePasteAndSend(null);
          } catch (_) {
            showMainWindow();
          }
        }
      },
      {
        label: 'Open Downloads Folder',
        click: () => {
          const dir = configStore.get().saveDir;
          fs.mkdirSync(dir, { recursive: true });
          shell.openPath(dir);
        }
      },
      { type: 'separator' },
      {
        label: 'Quit AlterDrop',
        click: () => {
          isQuitting = true;
          app.quit();
        }
      }
    ]);
    tray.setContextMenu(menu);
  };

  updateTrayMenu();
  if (engine) {
    engine.on('peers-changed', updateTrayMenu);
  }
  tray.on('click', () => showMainWindow());
}

async function handlePasteAndSend(targetDeviceId) {
  const txt = clipboard.readText();
  if (txt && txt.trim()) {
    const item = engine.sendText(txt, targetDeviceId);
    return { ok: true, kind: 'text', item };
  }
  const img = clipboard.readImage();
  if (img && !img.isEmpty()) {
    const buf = img.toPNG();
    const items = await engine.sendImageBuffer(buf, `clipboard_${Date.now()}.png`, targetDeviceId);
    return { ok: true, kind: 'file', items };
  }
  throw new Error('Clipboard is empty');
}

function registerIpc() {
  ipcMain.handle('get-state', () => {
    const cfg = configStore.get();
    return {
      identity: engine.identity,
      config: {
        deviceId: cfg.deviceId,
        deviceName: cfg.deviceName,
        saveDir: cfg.saveDir,
        autoCopyText: cfg.autoCopyText,
        theme: cfg.theme
      },
      appVersion: APP_VERSION,
      releasesPage: RELEASES_PAGE_URL,
      peers: engine.getPeers(),
      history: cfg.history || [],
      networkInfo: engine.getNetworkInfo()
    };
  });

  ipcMain.handle('update-config', (_e, patch) => {
    const allowed = {};
    if (typeof patch?.deviceName === 'string' && patch.deviceName.trim()) {
      allowed.deviceName = patch.deviceName.trim().slice(0, 40);
    }
    if (typeof patch?.autoCopyText === 'boolean') allowed.autoCopyText = patch.autoCopyText;
    if (patch?.theme === 'dark' || patch?.theme === 'light') {
      allowed.theme = patch.theme;
      if (mainWindow && !mainWindow.isDestroyed() && mainWindow.setTitleBarOverlay) {
        try {
          mainWindow.setTitleBarOverlay(getTitleBarOverlayColors(patch.theme));
        } catch (_) {}
      }
    }
    if (typeof patch?.saveDir === 'string' && patch.saveDir.trim()) {
      allowed.saveDir = patch.saveDir.trim();
    }
    const updated = configStore.update(allowed);
    if (allowed.deviceName) engine.refreshDiscovery();
    return { ok: true, config: updated };
  });

  ipcMain.handle('pick-save-dir', async () => {
    const res = await dialog.showOpenDialog(mainWindow, {
      title: 'Choose Download Folder',
      defaultPath: configStore.get().saveDir,
      properties: ['openDirectory', 'createDirectory']
    });
    if (res.canceled || !res.filePaths[0]) return { ok: false };
    const updated = configStore.update({ saveDir: res.filePaths[0] });
    return { ok: true, saveDir: updated.saveDir };
  });

  ipcMain.handle('pick-files', async (_e, targetDeviceId) => {
    const res = await dialog.showOpenDialog(mainWindow, {
      title: 'Send Files to Mobile',
      properties: ['openFile', 'multiSelections']
    });
    if (res.canceled || res.filePaths.length === 0) return { ok: false, canceled: true };
    try {
      const items = await engine.sendFiles(res.filePaths, targetDeviceId);
      return { ok: true, items };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('send-paths', async (_e, filePaths, targetDeviceId) => {
    try {
      const items = await engine.sendFiles(filePaths, targetDeviceId);
      return { ok: true, items };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('send-text', (_e, text, targetDeviceId) => {
    try {
      const item = engine.sendText(text, targetDeviceId);
      return { ok: true, item };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('paste-and-send', async (_e, targetDeviceId) => {
    try {
      return await handlePasteAndSend(targetDeviceId);
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('send-clipboard-image', async (_e, base64Data, targetDeviceId) => {
    try {
      const clean = String(base64Data || '').replace(/^data:image\/\w+;base64,/, '');
      const buf = Buffer.from(clean, 'base64');
      const items = await engine.sendImageBuffer(buf, `pasted_${Date.now()}.png`, targetDeviceId);
      return { ok: true, items };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('copy-text', (_e, text) => {
    clipboard.writeText(String(text || ''));
    return { ok: true };
  });

  ipcMain.handle('open-file', async (_e, filePath) => {
    if (filePath && fs.existsSync(filePath)) {
      await shell.openPath(filePath);
      return { ok: true };
    }
    return { ok: false, error: 'File no longer exists' };
  });

  ipcMain.handle('show-in-folder', (_e, filePath) => {
    if (filePath && fs.existsSync(filePath)) {
      shell.showItemInFolder(filePath);
      return { ok: true };
    }
    const dir = configStore.get().saveDir;
    fs.mkdirSync(dir, { recursive: true });
    shell.openPath(dir);
    return { ok: true };
  });

  ipcMain.handle('open-url', (_e, urlStr) => {
    try {
      const u = new URL(String(urlStr));
      if (u.protocol === 'http:' || u.protocol === 'https:') {
        shell.openExternal(u.toString());
        return { ok: true };
      }
    } catch (_) {}
    return { ok: false };
  });

  ipcMain.handle('refresh-discovery', () => {
    engine.refreshDiscovery();
    return { ok: true, networkInfo: engine.getNetworkInfo() };
  });

  ipcMain.handle('connect-ip', async (_e, ip, port) => {
    try {
      const peer = await engine.connectManualIp(ip, port || 45455);
      return { ok: true, peer };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('cancel-transfer', (_e, transferId) => {
    engine.cancelTransfer(transferId);
    return { ok: true };
  });

  ipcMain.handle('clear-history', () => {
    configStore.clearHistory();
    return { ok: true };
  });

  ipcMain.handle('ui-ready', () => {
    uiReadyFlag = true;
    clearTimeout(uiWatchdogTimer);
    return { ok: true };
  });

  ipcMain.handle('reload-ui', () => {
    loadActiveHtml();
    return { ok: true };
  });

  ipcMain.handle('open-releases', () => {
    shell.openExternal(RELEASES_PAGE_URL);
    return { ok: true };
  });

  ipcMain.handle('check-update', async () => {
    try {
      const info = await updater.checkForUpdates();
      return { ok: true, ...info };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('download-update', async () => {
    try {
      const filePath = await updater.downloadUpdate((prog) => {
        emitToRenderer('update-progress', prog);
      });
      return { ok: true, filePath };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('install-update', () => {
    try {
      return { ok: true, ...updater.installAndRelaunch(app) };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });
}

app.whenReady().then(async () => {
  app.setAppUserModelId('com.alterdrop.desktop');
  configStore = new ConfigStore(app.getPath('userData'));
  updater = new DesktopUpdater(
    app.getPath('userData'),
    path.join(__dirname, '../renderer/index.html')
  );
  engine = new LanEngine(configStore);

  engine.on('peers-changed', (peers) => emitToRenderer('peers-changed', peers));
  engine.on('item-sent', (item) => emitToRenderer('item-added', item));
  engine.on('item-received', (item) => {
    if (item.kind === 'text' && configStore.get().autoCopyText) {
      clipboard.writeText(item.text);
    }
    emitToRenderer('item-added', item);
    showDesktopNotice(
      `Text from ${item.senderName}`,
      item.text,
      () => showMainWindow()
    );
  });
  engine.on('transfer-start', (item) => emitToRenderer('transfer-start', item));
  engine.on('transfer-progress', (p) => emitToRenderer('transfer-progress', p));
  engine.on('transfer-complete', (item) => {
    emitToRenderer('transfer-complete', item);
    if (item.direction === 'in') {
      showDesktopNotice(
        `Received ${item.name}`,
        `Saved to ${path.basename(path.dirname(item.filePath))}`,
        () => shell.showItemInFolder(item.filePath)
      );
    }
  });
  engine.on('transfer-error', (err) => emitToRenderer('transfer-error', err));

  await engine.start();
  registerIpc();
  createMainWindow();
  createTray();

  setTimeout(async () => {
    try {
      const info = await updater.checkForUpdates();
      if (info && (info.hasUpdate || info.uiUpdated)) {
        emitToRenderer('update-available', info);
      }
    } catch (_) {}
  }, 3000);

  try {
    globalShortcut.register('CommandOrControl+Shift+A', () => {
      if (mainWindow && mainWindow.isVisible() && mainWindow.isFocused()) {
        mainWindow.hide();
      } else {
        showMainWindow();
      }
    });
  } catch (_) {}
});

app.on('before-quit', async () => {
  isQuitting = true;
  globalShortcut.unregisterAll();
  if (engine) await engine.stop();
});

app.on('window-all-closed', () => {
  // Keep running in Windows Tray
});
