const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

const MAX_HISTORY = 250;

class ConfigStore {
  constructor(userDataDir) {
    this.dir = userDataDir || path.join(os.homedir(), '.alterdrop');
    fs.mkdirSync(this.dir, { recursive: true });
    this.configPath = path.join(this.dir, 'config.json');
    this.data = this._load();
  }

  _load() {
    const defaultSaveDir = path.join(os.homedir(), 'Downloads', 'AlterDrop');
    const defaults = {
      deviceId: crypto.randomUUID(),
      deviceName: os.hostname() || 'Windows PC',
      saveDir: defaultSaveDir,
      autoCopyText: true,
      autoSyncClipboard: false,
      autoOpenLinks: false,
      autoStart: false,
      contextMenu: false,
      theme: 'dark',
      history: []
    };
    try {
      if (fs.existsSync(this.configPath)) {
        const parsed = JSON.parse(fs.readFileSync(this.configPath, 'utf8'));
        return {
          ...defaults,
          ...parsed,
          history: this._trimHistory(Array.isArray(parsed.history) ? parsed.history : [])
        };
      }
    } catch (_) {}
    this._saveImmediate(defaults);
    return defaults;
  }

  _trimHistory(list) {
    if (list.length <= MAX_HISTORY) return list;
    const pinned = list.filter((i) => i && i.pinned);
    const unpinned = list.filter((i) => i && !i.pinned);
    const keepUnpinned = Math.max(0, MAX_HISTORY - pinned.length);
    const kept = new Set([...pinned, ...unpinned.slice(-keepUnpinned)]);
    return list.filter((i) => kept.has(i));
  }

  _saveImmediate(obj = this.data) {
    try {
      fs.mkdirSync(this.dir, { recursive: true });
      fs.writeFileSync(this.configPath, JSON.stringify(obj, null, 2), 'utf8');
    } catch (_) {}
  }

  get() {
    fs.mkdirSync(this.data.saveDir, { recursive: true });
    return this.data;
  }

  update(patch) {
    this.data = { ...this.data, ...patch };
    if (Array.isArray(this.data.history)) {
      this.data.history = this._trimHistory(this.data.history);
    }
    this._saveImmediate();
    return this.data;
  }

  addHistoryItem(item) {
    const idx = this.data.history.findIndex((h) => h.id === item.id);
    if (idx >= 0) {
      const prevPinned = Boolean(this.data.history[idx].pinned);
      this.data.history[idx] = { ...this.data.history[idx], ...item, pinned: item.pinned ?? prevPinned };
    } else {
      this.data.history.push(item);
      this.data.history = this._trimHistory(this.data.history);
    }
    this._saveImmediate();
    return this.data.history.find((h) => h.id === item.id) || item;
  }

  togglePin(id) {
    const idx = this.data.history.findIndex((h) => h.id === id);
    if (idx < 0) return null;
    this.data.history[idx].pinned = !this.data.history[idx].pinned;
    this._saveImmediate();
    return this.data.history[idx];
  }

  clearHistory(keepPinned = true) {
    this.data.history = keepPinned ? this.data.history.filter((h) => h && h.pinned) : [];
    this._saveImmediate();
    return this.data.history;
  }
}

module.exports = { ConfigStore, MAX_HISTORY };
