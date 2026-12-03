const https = require('https');
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const { spawn } = require('child_process');
const { URL } = require('url');

const REPO_OWNER = 'Mahmud-H';
const REPO_NAME = 'alterdrop';
const VERSION_JSON_URL = `https://github.com/${REPO_OWNER}/${REPO_NAME}/releases/latest/download/version.json`;
const API_LATEST_URL = `https://api.github.com/repos/${REPO_OWNER}/${REPO_NAME}/releases/latest`;
const RAW_UI_URL = `https://raw.githubusercontent.com/${REPO_OWNER}/${REPO_NAME}/main/shared/index.html`;
const RELEASES_PAGE_URL = `https://github.com/${REPO_OWNER}/${REPO_NAME}/releases`;
const APP_VERSION = '1.1.1';
const APP_VERSION_CODE = 3;

function compareSemver(a, b) {
  const pa = String(a || '0.0.0').replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  const pb = String(b || '0.0.0').replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  for (let i = 0; i < 3; i++) {
    if ((pa[i] || 0) > (pb[i] || 0)) return 1;
    if ((pa[i] || 0) < (pb[i] || 0)) return -1;
  }
  return 0;
}

function requestWithRedirects(urlStr, maxRedirects = 6, timeoutMs = 12000) {
  return new Promise((resolve, reject) => {
    const go = (currentUrl, left) => {
      let parsed;
      try {
        parsed = new URL(currentUrl);
      } catch (err) {
        reject(err);
        return;
      }
      const mod = parsed.protocol === 'http:' ? http : https;
      const req = mod.get(
        currentUrl,
        {
          timeout: timeoutMs,
          headers: {
            'User-Agent': `AlterDrop/${APP_VERSION}`,
            Accept: 'application/json, */*'
          }
        },
        (res) => {
          if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && left > 0) {
            res.resume();
            const nextUrl = new URL(res.headers.location, currentUrl).toString();
            go(nextUrl, left - 1);
            return;
          }
          resolve(res);
        }
      );
      req.on('timeout', () => req.destroy(new Error('Request timed out')));
      req.on('error', reject);
    };
    go(urlStr, maxRedirects);
  });
}

async function fetchText(urlStr, timeoutMs = 10000) {
  const res = await requestWithRedirects(urlStr, 6, timeoutMs);
  return new Promise((resolve, reject) => {
    if (res.statusCode !== 200) {
      res.resume();
      reject(new Error(`HTTP ${res.statusCode}`));
      return;
    }
    let data = '';
    res.setEncoding('utf8');
    res.on('data', (c) => (data += c));
    res.on('end', () => resolve(data));
    res.on('error', reject);
  });
}

function parseUiMetadata(html) {
  const hasMarker = html.includes('<!--ALTERDROP-UI-V1-->');
  const minMatch = html.match(/<!--ALTERDROP-MIN-NATIVE:(\d+)-->/);
  const revMatch = html.match(/<!--ALTERDROP-UI-REV:(\d+)-->/);
  return {
    valid: hasMarker && html.length > 5000,
    minNative: minMatch ? parseInt(minMatch[1], 10) : 999999,
    uiRev: revMatch ? parseInt(revMatch[1], 10) : 0
  };
}

class DesktopUpdater {
  constructor(userDataDir, bundledHtmlPath) {
    this.userDataDir = userDataDir;
    this.bundledHtmlPath = bundledHtmlPath;
    this.cachedHtmlPath = path.join(userDataDir, 'ui-cache.html');
    this.badFlagPath = path.join(userDataDir, 'ui-cache.bad');
    this.downloadedExePath = null;
    this.latestInfo = null;
  }

  getLocalUiMeta() {
    let htmlPath = this.bundledHtmlPath;
    if (fs.existsSync(this.cachedHtmlPath) && !fs.existsSync(this.badFlagPath)) {
      htmlPath = this.cachedHtmlPath;
    }
    try {
      const html = fs.readFileSync(htmlPath, 'utf8');
      return { htmlPath, ...parseUiMetadata(html) };
    } catch (_) {
      return { htmlPath: this.bundledHtmlPath, valid: true, minNative: 1, uiRev: 1 };
    }
  }

  getActiveHtmlPath() {
    const meta = this.getLocalUiMeta();
    return meta.valid ? meta.htmlPath : this.bundledHtmlPath;
  }

  markUiBad() {
    try {
      fs.writeFileSync(this.badFlagPath, '1', 'utf8');
    } catch (_) {}
  }

  async checkForUpdates() {
    let info = null;
    try {
      const raw = await fetchText(`${VERSION_JSON_URL}?t=${Date.now()}`, 8000);
      info = JSON.parse(raw);
    } catch (_) {
      // Fallback to GitHub Releases REST API
      const apiRaw = await fetchText(API_LATEST_URL, 8000);
      const rel = JSON.parse(apiRaw);
      const tag = String(rel.tag_name || '').replace(/^v/i, '');
      const assets = Array.isArray(rel.assets) ? rel.assets : [];
      const exeAsset = assets.find((a) => String(a.name || '').toLowerCase().endsWith('.exe'));
      info = {
        version: tag || APP_VERSION,
        versionCode: 0,
        notes: rel.body || '',
        exeUrl: exeAsset ? exeAsset.browser_download_url : ''
      };
    }

    // Also check lightweight UI OTA update when compatible with current native version
    let uiUpdated = false;
    try {
      const remoteHtml = await fetchText(`${RAW_UI_URL}?t=${Date.now()}`, 8000);
      const remoteMeta = parseUiMetadata(remoteHtml);
      const localMeta = this.getLocalUiMeta();
      if (remoteMeta.valid && remoteMeta.minNative <= APP_VERSION_CODE && remoteMeta.uiRev > localMeta.uiRev) {
        const tmp = `${this.cachedHtmlPath}.tmp`;
        fs.writeFileSync(tmp, remoteHtml, 'utf8');
        fs.renameSync(tmp, this.cachedHtmlPath);
        if (fs.existsSync(this.badFlagPath)) fs.unlinkSync(this.badFlagPath);
        uiUpdated = true;
      }
    } catch (_) {}

    const hasNewBinary =
      Boolean(info && info.exeUrl) &&
      (compareSemver(info.version, APP_VERSION) > 0 || (Number(info.versionCode) || 0) > APP_VERSION_CODE);

    this.latestInfo = {
      currentVersion: APP_VERSION,
      currentVersionCode: APP_VERSION_CODE,
      latestVersion: info?.version || APP_VERSION,
      notes: info?.notes || '',
      exeUrl: info?.exeUrl || '',
      hasUpdate: hasNewBinary,
      uiUpdated,
      releasesPage: RELEASES_PAGE_URL
    };
    return this.latestInfo;
  }

  async downloadUpdate(onProgress) {
    if (!this.latestInfo || !this.latestInfo.exeUrl) {
      await this.checkForUpdates();
    }
    if (!this.latestInfo || !this.latestInfo.exeUrl) {
      throw new Error('No Windows EXE asset found in latest release');
    }

    const dest = path.join(os.tmpdir(), 'AlterDrop-update.exe');
    const part = `${dest}.part`;
    if (fs.existsSync(part)) fs.unlinkSync(part);

    const res = await requestWithRedirects(this.latestInfo.exeUrl, 8, 30000);
    if (res.statusCode !== 200) {
      res.resume();
      throw new Error(`Download failed (HTTP ${res.statusCode})`);
    }

    const total = Number(res.headers['content-length']) || 0;
    let received = 0;
    let lastEmit = 0;

    await new Promise((resolve, reject) => {
      const out = fs.createWriteStream(part);
      res.on('data', (chunk) => {
        received += chunk.length;
        const now = Date.now();
        if (onProgress && now - lastEmit >= 150) {
          lastEmit = now;
          const pct = total > 0 ? Math.min(99, Math.round((received / total) * 100)) : 0;
          onProgress({ received, total, percent: pct });
        }
      });
      res.on('error', reject);
      out.on('error', reject);
      out.on('finish', resolve);
      res.pipe(out);
    });

    // Validate PE magic header ("MZ") and reasonable binary size
    const stat = fs.statSync(part);
    const fd = fs.openSync(part, 'r');
    const magic = Buffer.alloc(2);
    fs.readSync(fd, magic, 0, 2, 0);
    fs.closeSync(fd);

    if (stat.size < 10 * 1024 * 1024 || magic.toString('ascii') !== 'MZ') {
      fs.unlinkSync(part);
      throw new Error('Downloaded file is not a valid Windows executable');
    }

    if (fs.existsSync(dest)) fs.unlinkSync(dest);
    fs.renameSync(part, dest);
    this.downloadedExePath = dest;
    if (onProgress) onProgress({ received: stat.size, total: stat.size, percent: 100 });
    return dest;
  }

  buildApplyScript(srcPath, destPath, pidToWait, launchAfter = true) {
    const sq = (s) => String(s).replace(/'/g, "''");
    return [
      `$ErrorActionPreference = 'Stop'`,
      `$src = '${sq(srcPath)}'`,
      `$dst = '${sq(destPath)}'`,
      `$pidToWait = ${Number(pidToWait) || 0}`,
      `if ($pidToWait -gt 0) { try { Wait-Process -Id $pidToWait -Timeout 20 -ErrorAction SilentlyContinue } catch {} }`,
      `$replaced = $false`,
      `for ($i = 0; $i -lt 45; $i++) {`,
      `  $stubRunning = Get-Process -ErrorAction SilentlyContinue | Where-Object { try { $_.Path -eq $dst } catch { $false } }`,
      `  if (-not $stubRunning) {`,
      `    try {`,
      `      [System.IO.File]::Copy($src, $dst, $true)`,
      `      if ((Get-Item -LiteralPath $dst).Length -eq (Get-Item -LiteralPath $src).Length) {`,
      `        $replaced = $true`,
      `        break`,
      `      }`,
      `    } catch {}`,
      `  }`,
      `  Start-Sleep -Milliseconds 350`,
      `}`,
      `if ($replaced) {`,
      `  Remove-Item -LiteralPath $src -Force -ErrorAction SilentlyContinue`,
      launchAfter ? `  Start-Process -FilePath $dst` : `  # relaunch disabled in test`,
      `} else {`,
      launchAfter ? `  Start-Process -FilePath $src` : `  throw 'Could not replace locked target'`,
      `}`
    ].join('\r\n');
  }

  installAndRelaunch(app) {
    if (!this.downloadedExePath || !fs.existsSync(this.downloadedExePath)) {
      throw new Error('Update has not been downloaded yet');
    }

    const portableExe = process.env.PORTABLE_EXECUTABLE_FILE;
    const downloaded = this.downloadedExePath;

    if (portableExe && fs.existsSync(portableExe)) {
      const scriptPath = path.join(os.tmpdir(), 'alterdrop-apply-update.ps1');
      const psBody = this.buildApplyScript(downloaded, portableExe, process.pid, true);
      fs.writeFileSync(scriptPath, psBody, 'utf8');

      const child = spawn(
        'powershell.exe',
        ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', scriptPath],
        {
          cwd: os.tmpdir(),
          detached: true,
          stdio: 'ignore'
        }
      );
      child.unref();
      app.quit();
      setTimeout(() => app.exit(0), 700);
      return { mode: 'replaced-portable', path: portableExe };
    }

    // Running unpacked or in dev: copy to Downloads/AlterDrop and launch the new portable EXE
    const outDir = path.join(os.homedir(), 'Downloads', 'AlterDrop');
    fs.mkdirSync(outDir, { recursive: true });
    const verTag = this.latestInfo?.latestVersion || 'latest';
    const targetExe = path.join(outDir, `AlterDrop-v${verTag}.exe`);
    fs.copyFileSync(downloaded, targetExe);

    const child = spawn(targetExe, [], { cwd: outDir, detached: true, stdio: 'ignore' });
    child.unref();
    app.quit();
    return { mode: 'launched-new', path: targetExe };
  }
}

module.exports = {
  DesktopUpdater,
  APP_VERSION,
  APP_VERSION_CODE,
  RELEASES_PAGE_URL,
  compareSemver
};
