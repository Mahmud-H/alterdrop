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
const { execFile } = require('child_process');
const { URL } = require('url');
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

let clipboardPollTimer = null;
let lastClipboardText = '';
let ignoreClipboardText = null;
const pendingSendPaths = [];

function parseSendArgs(argv) {
  const out = [];
  if (!Array.isArray(argv)) return out;
  const idx = argv.indexOf('--send');
  if (idx >= 0) {
    for (let i = idx + 1; i < argv.length; i++) {
      if (argv[i] && !argv[i].startsWith('--') && fs.existsSync(argv[i])) {
        out.push(argv[i]);
      }
    }
  }
  return out;
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', (_event, argv) => {
    const paths = parseSendArgs(argv);
    if (paths.length > 0) {
      pendingSendPaths.push(...paths);
      flushPendingSendPaths();
    }
    showMainWindow();
  });
}

function getExecutableForShortcuts() {
  if (process.env.PORTABLE_EXECUTABLE_FILE && fs.existsSync(process.env.PORTABLE_EXECUTABLE_FILE)) {
    return process.env.PORTABLE_EXECUTABLE_FILE;
  }
  return process.execPath;
}

function applyAutoStart(enabled) {
  if (!app.isPackaged) return;
  try {
    app.setLoginItemSettings({
      openAtLogin: Boolean(enabled),
      path: getExecutableForShortcuts(),
      args: ['--hidden']
    });
  } catch (_) {}
}

function runReg(args) {
  return new Promise((resolve) => {
    execFile('reg.exe', args, { windowsHide: true }, () => resolve());
  });
}

async function applyContextMenu(enabled) {
  const keys = [
    'HKCU\\Software\\Classes\\*\\shell\\AlterDrop',
    'HKCU\\Software\\Classes\\Directory\\shell\\AlterDrop'
  ];
  if (!enabled) {
    for (const k of keys) {
      await runReg(['delete', k, '/f']);
    }
    return;
  }
  const exe = getExecutableForShortcuts();
  const cmd = `"${exe}" --send "%1"`;
  for (const k of keys) {
    await runReg(['add', k, '/ve', '/t', 'REG_SZ', '/d', 'Send to AlterDrop', '/f']);
    await runReg(['add', k, '/v', 'Icon', '/t', 'REG_SZ', '/d', exe, '/f']);
    await runReg(['add', `${k}\\command`, '/ve', '/t', 'REG_SZ', '/d', cmd, '/f']);
  }
}

function flushPendingSendPaths() {
  if (!engine || pendingSendPaths.length === 0) return;
  const connected = engine.getPeers().some((p) => p.connected && p.platform !== 'web');
  if (!connected) return;
  const batch = pendingSendPaths.splice(0, pendingSendPaths.length);
  engine.sendFiles(batch).catch((err) => {
    emitToRenderer('transfer-error', { message: err.message });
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
    createMainWindow(true);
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

function createMainWindow(startVisible = true) {
  const cfg = configStore.get();
  const iconPath = path.join(__dirname, '../assets/icon.png');

  mainWindow = new BrowserWindow({
    width: 540,
    height: 780,
    minWidth: 400,
    minHeight: 560,
    show: startVisible,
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

    const cfg = configStore.get();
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
        label: 'Auto Clipboard Sync',
        type: 'checkbox',
        checked: Boolean(cfg.autoSyncClipboard),
        click: (mi) => {
          configStore.update({ autoSyncClipboard: mi.checked });
          emitToRenderer('config-updated', configStore.get());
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

function startClipboardWatcher() {
  lastClipboardText = clipboard.readText() || '';
  clipboardPollTimer = setInterval(() => {
    if (!configStore || !engine) return;
    const cfg = configStore.get();
    if (!cfg.autoSyncClipboard) return;
    const hasPeer = engine.getPeers().some((p) => p.connected);
    if (!hasPeer) return;

    const current = clipboard.readText() || '';
    if (!current.trim() || current.length > 100000) return;
    if (current === lastClipboardText) return;
    lastClipboardText = current;

    if (ignoreClipboardText !== null && current === ignoreClipboardText) {
      ignoreClipboardText = null;
      return;
    }

    try {
      engine.sendText(current, null);
    } catch (_) {}
  }, 700);
}

async function handlePasteAndSend(targetDeviceId) {
  const txt = clipboard.readText();
  if (txt && txt.trim()) {
    lastClipboardText = txt;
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
        autoSyncClipboard: Boolean(cfg.autoSyncClipboard),
        autoOpenLinks: Boolean(cfg.autoOpenLinks),
        autoStart: Boolean(cfg.autoStart),
        contextMenu: Boolean(cfg.contextMenu),
        theme: cfg.theme
      },
      appVersion: APP_VERSION,
      releasesPage: RELEASES_PAGE_URL,
      peers: engine.getPeers(),
      history: cfg.history || [],
      networkInfo: engine.getNetworkInfo()
    };
  });

  ipcMain.handle('update-config', async (_e, patch) => {
    const allowed = {};
    if (typeof patch?.deviceName === 'string' && patch.deviceName.trim()) {
      allowed.deviceName = patch.deviceName.trim().slice(0, 40);
    }
    if (typeof patch?.autoCopyText === 'boolean') allowed.autoCopyText = patch.autoCopyText;
    if (typeof patch?.autoSyncClipboard === 'boolean') {
      allowed.autoSyncClipboard = patch.autoSyncClipboard;
      lastClipboardText = clipboard.readText() || '';
    }
    if (typeof patch?.autoOpenLinks === 'boolean') allowed.autoOpenLinks = patch.autoOpenLinks;
    if (typeof patch?.autoStart === 'boolean') {
      allowed.autoStart = patch.autoStart;
      applyAutoStart(patch.autoStart);
    }
    if (typeof patch?.contextMenu === 'boolean') {
      allowed.contextMenu = patch.contextMenu;
      await applyContextMenu(patch.contextMenu);
    }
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
      lastClipboardText = String(text || '');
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
    const t = String(text || '');
    ignoreClipboardText = t;
    lastClipboardText = t;
    clipboard.writeText(t);
    return { ok: true };
  });

  ipcMain.handle('copy-image', (_e, filePath) => {
    try {
      if (!filePath || !fs.existsSync(filePath)) return { ok: false, error: 'Image missing' };
      const img = nativeImage.createFromPath(filePath);
      if (img.isEmpty()) return { ok: false, error: 'Unsupported image' };
      clipboard.writeImage(img);
      return { ok: true };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('get-preview', (_e, filePath) => {
    try {
      if (!filePath || !fs.existsSync(filePath)) return { ok: false };
      const img = nativeImage.createFromPath(filePath);
      if (img.isEmpty()) return { ok: false };
      const resized = img.resize({ width: 380 });
      const b64 = resized.toJPEG(78).toString('base64');
      return { ok: true, dataUrl: `data:image/jpeg;base64,${b64}` };
    } catch (_) {
      return { ok: false };
    }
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

  ipcMain.handle('resume-transfer', (_e, transferId) => {
    return engine.resumeTransfer(transferId);
  });

  ipcMain.handle('toggle-pin', (_e, id) => {
    const item = configStore.togglePin(id);
    return { ok: Boolean(item), item };
  });

  ipcMain.handle('run-speedtest', async (_e, targetDeviceId) => {
    try {
      const res = await engine.runSpeedTest(targetDeviceId);
      return { ok: true, ...res };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('clear-history', (_e, includePinned) => {
    const remaining = configStore.clearHistory(!includePinned);
    return { ok: true, remaining };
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

  const initialSend = parseSendArgs(process.argv);
  if (initialSend.length > 0) pendingSendPaths.push(...initialSend);

  engine.on('peers-changed', (peers) => {
    emitToRenderer('peers-changed', peers);
    flushPendingSendPaths();
  });
  engine.on('item-sent', (item) => emitToRenderer('item-added', item));
  engine.on('item-received', (item) => {
    const cfg = configStore.get();
    if (item.kind === 'text' && cfg.autoCopyText) {
      ignoreClipboardText = item.text;
      lastClipboardText = item.text;
      clipboard.writeText(item.text);
    }
    if (item.kind === 'text' && cfg.autoOpenLinks) {
      const trimmed = item.text.trim();
      if (/^https?:\/\/\S+$/i.test(trimmed)) {
        try {
          const u = new URL(trimmed);
          if (u.protocol === 'http:' || u.protocol === 'https:') {
            shell.openExternal(u.toString());
          }
        } catch (_) {}
      }
    }
    emitToRenderer('item-added', item);
    showDesktopNotice(`Text from ${item.senderName}`, item.text, () => showMainWindow());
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
  const startHidden = process.argv.includes('--hidden');
  createMainWindow(!startHidden);
  createTray();
  startClipboardWatcher();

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
  clearInterval(clipboardPollTimer);
  globalShortcut.unregisterAll();
  if (engine) await engine.stop();
});

app.on('window-all-closed', () => {});
