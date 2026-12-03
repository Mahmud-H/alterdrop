const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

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
      theme: 'dark',
      history: []
    };
    try {
      if (fs.existsSync(this.configPath)) {
        const parsed = JSON.parse(fs.readFileSync(this.configPath, 'utf8'));
        return { ...defaults, ...parsed, history: Array.isArray(parsed.history) ? parsed.history.slice(-100) : [] };
      }
    } catch (_) {
      // Corrupt config falls back cleanly to defaults
    }
    this._saveImmediate(defaults);
    return defaults;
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
    if (Array.isArray(this.data.history) && this.data.history.length > 100) {
      this.data.history = this.data.history.slice(-100);
    }
    this._saveImmediate();
    return this.data;
  }

  addHistoryItem(item) {
    const idx = this.data.history.findIndex((h) => h.id === item.id);
    if (idx >= 0) {
      this.data.history[idx] = { ...this.data.history[idx], ...item };
    } else {
      this.data.history.push(item);
      if (this.data.history.length > 100) {
        this.data.history = this.data.history.slice(-100);
      }
    }
    this._saveImmediate();
    return item;
  }

  clearHistory() {
    this.data.history = [];
    this._saveImmediate();
  }
}

module.exports = { ConfigStore };
