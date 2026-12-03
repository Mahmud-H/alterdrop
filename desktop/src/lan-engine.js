const { EventEmitter } = require('events');
const dgram = require('dgram');
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { URL } = require('url');
const WebSocket = require('ws');

const DISCOVERY_PORT = 45454;
const DEFAULT_HTTP_PORT = 45455;
const MULTICAST_ADDR = '239.255.45.45';
const PROTOCOL_MAGIC = 'ALTERDROP_V1';
const CHUNK_SIZE = 256 * 1024;
const PROGRESS_INTERVAL_MS = 150;
const PARALLEL_TRANSFERS = 4;

function ipToInt(ip) {
  return ip.split('.').reduce((acc, oct) => ((acc << 8) + parseInt(oct, 10)) >>> 0, 0);
}

function intToIp(num) {
  return [(num >>> 24) & 255, (num >>> 16) & 255, (num >>> 8) & 255, num & 255].join('.');
}

function getLocalNetworkInfo() {
  const ifaces = os.networkInterfaces();
  const addresses = [];
  const broadcasts = new Set(['255.255.255.255', MULTICAST_ADDR]);

  for (const [name, entries] of Object.entries(ifaces)) {
    if (!entries) continue;
    for (const info of entries) {
      if (info.family !== 'IPv4' || info.internal) continue;
      addresses.push({ name, address: info.address, netmask: info.netmask });
      try {
        const ipInt = ipToInt(info.address);
        const maskInt = ipToInt(info.netmask);
        const bcastInt = (ipInt | (~maskInt >>> 0)) >>> 0;
        broadcasts.add(intToIp(bcastInt));
        const gatewayInt = ((ipInt & maskInt) >>> 0) + 1;
        broadcasts.add(intToIp(gatewayInt));
      } catch (_) {}
    }
  }
  return { addresses, targets: Array.from(broadcasts) };
}

function sanitizeFilename(rawName) {
  const decoded = (() => {
    try {
      return decodeURIComponent(rawName || '');
    } catch (_) {
      return rawName || '';
    }
  })();
  const base = path.basename(decoded).replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').trim();
  if (!base || base === '.' || base === '..') {
    return `file_${Date.now()}`;
  }
  return base;
}

function resolveUniqueFilePath(dir, rawName) {
  fs.mkdirSync(dir, { recursive: true });
  const safeName = sanitizeFilename(rawName);
  const parsed = path.parse(safeName);
  let candidate = path.join(dir, safeName);
  let counter = 1;
  while (fs.existsSync(candidate) || fs.existsSync(`${candidate}.part`)) {
    candidate = path.join(dir, `${parsed.name} (${counter})${parsed.ext}`);
    counter += 1;
  }
  return candidate;
}

function getMimeType(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  const map = {
    '.png': 'image/png',
    '.jpg': 'image/jpeg',
    '.jpeg': 'image/jpeg',
    '.webp': 'image/webp',
    '.gif': 'image/gif',
    '.mp4': 'video/mp4',
    '.mov': 'video/quicktime',
    '.mkv': 'video/x-matroska',
    '.mp3': 'audio/mpeg',
    '.wav': 'audio/wav',
    '.pdf': 'application/pdf',
    '.zip': 'application/zip',
    '.txt': 'text/plain',
    '.json': 'application/json',
    '.apk': 'application/vnd.android.package-archive'
  };
  return map[ext] || 'application/octet-stream';
}

function hashFilePrefix(filePath, limitBytes) {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash('sha256');
    if (!limitBytes || limitBytes <= 0) {
      resolve(hash);
      return;
    }
    const rs = fs.createReadStream(filePath, { start: 0, end: limitBytes - 1, highWaterMark: CHUNK_SIZE });
    rs.on('data', (c) => hash.update(c));
    rs.on('end', () => resolve(hash));
    rs.on('error', reject);
  });
}

class LanEngine extends EventEmitter {
  constructor(configStore, options = {}) {
    super();
    this.configStore = configStore;
    this.discoveryPort = options.discoveryPort ?? DISCOVERY_PORT;
    this.httpPort = options.httpPort ?? DEFAULT_HTTP_PORT;
    this.actualHttpPort = this.httpPort;
    this.platform = 'windows';

    this.server = null;
    this.wss = null;
    this.listenSock = null;
    this.probeSock = null;
    this.probeTimer = null;
    this.heartbeatTimer = null;

    this.peers = new Map();
    this.wsByPeer = new Map();
    this.connectingPeers = new Set();
    this.outgoingTransfers = new Map();
    this.pendingVerifications = new Map();
    this.activeUploads = new Map();
    this.resumableIncoming = new Map(); // transferId -> { partPath, finalPath, size, offer, peerId }
    this.started = false;
  }

  get identity() {
    const cfg = this.configStore.get();
    return {
      deviceId: cfg.deviceId,
      deviceName: cfg.deviceName,
      platform: this.platform,
      httpPort: this.actualHttpPort
    };
  }

  async start() {
    if (this.started) return;
    this.started = true;
    await this._startHttpAndWsServer();
    await this._startUdpDiscovery();
    this._startIntervals();
    this.refreshDiscovery();
  }

  async stop() {
    this.started = false;
    clearInterval(this.probeTimer);
    clearInterval(this.heartbeatTimer);
    this.probeTimer = null;
    this.heartbeatTimer = null;

    for (const ws of this.wsByPeer.values()) {
      try {
        ws.close();
      } catch (_) {}
    }
    this.wsByPeer.clear();
    this.peers.clear();

    if (this.listenSock) {
      try {
        this.listenSock.close();
      } catch (_) {}
      this.listenSock = null;
    }
    if (this.probeSock) {
      try {
        this.probeSock.close();
      } catch (_) {}
      this.probeSock = null;
    }
    if (this.wss) {
      try {
        this.wss.close();
      } catch (_) {}
      this.wss = null;
    }
    if (this.server) {
      await new Promise((resolve) => {
        this.server.close(() => resolve());
        if (typeof this.server.closeAllConnections === 'function') {
          this.server.closeAllConnections();
        }
      });
      this.server = null;
    }
  }

  _startHttpAndWsServer() {
    return new Promise((resolve, reject) => {
      this.server = http.createServer((req, res) => this._handleHttpRequest(req, res));
      this.server.requestTimeout = 0;
      this.server.headersTimeout = 60000;

      this.wss = new WebSocket.Server({ noServer: true });
      this.server.on('upgrade', (request, socket, head) => {
        const parsed = new URL(request.url, 'http://localhost');
        if (parsed.pathname !== '/ws') {
          socket.destroy();
          return;
        }
        this.wss.handleUpgrade(request, socket, head, (ws) => {
          this._onIncomingWs(ws, request, parsed);
        });
      });

      const listenOn = (port, fallbackAttempted = false) => {
        const onError = (err) => {
          if (!fallbackAttempted && err.code === 'EADDRINUSE' && port !== 0) {
            this.server.removeListener('error', onError);
            listenOn(0, true);
            return;
          }
          reject(err);
        };
        this.server.once('error', onError);
        this.server.listen(port, '0.0.0.0', () => {
          this.server.removeListener('error', onError);
          this.actualHttpPort = this.server.address().port;
          this.emit('network-ready', this.getNetworkInfo());
          resolve();
        });
      };

      listenOn(this.httpPort);
    });
  }

  _startUdpDiscovery() {
    return new Promise((resolve) => {
      this.listenSock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
      this.probeSock = dgram.createSocket({ type: 'udp4', reuseAddr: true });

      const onMsg = (buf, rinfo) => this._handleUdpPacket(buf, rinfo);

      this.listenSock.on('message', onMsg);
      this.probeSock.on('message', onMsg);
      this.listenSock.on('error', (err) => this.emit('warn', `UDP listen: ${err.message}`));
      this.probeSock.on('error', (err) => this.emit('warn', `UDP probe: ${err.message}`));

      let pending = 2;
      const done = () => {
        pending -= 1;
        if (pending <= 0) resolve();
      };

      this.probeSock.bind(0, '0.0.0.0', () => {
        try {
          this.probeSock.setBroadcast(true);
        } catch (_) {}
        done();
      });

      this.listenSock.on('listening', () => {
        try {
          this.listenSock.setBroadcast(true);
          this.listenSock.addMembership(MULTICAST_ADDR);
        } catch (_) {}
        done();
      });

      try {
        this.listenSock.bind(this.discoveryPort, '0.0.0.0');
      } catch (_) {
        done();
      }
    });
  }

  _startIntervals() {
    this.probeTimer = setInterval(() => {
      this.refreshDiscovery();
      this._pruneStalePeers();
    }, 1800);

    this.heartbeatTimer = setInterval(() => {
      const now = Date.now();
      for (const [deviceId, ws] of this.wsByPeer.entries()) {
        if (ws.readyState !== WebSocket.OPEN) {
          this._cleanupSocket(deviceId, ws);
          continue;
        }
        if (ws._lastSeen && now - ws._lastSeen > 15000) {
          try {
            ws.terminate();
          } catch (_) {}
          this._cleanupSocket(deviceId, ws);
          continue;
        }
        try {
          ws.ping();
        } catch (_) {}
      }
    }, 4500);
  }

  refreshDiscovery() {
    if (!this.started) return;
    const { targets } = getLocalNetworkInfo();
    const payload = JSON.stringify({
      magic: PROTOCOL_MAGIC,
      type: 'PROBE',
      ...this.identity,
      ts: Date.now()
    });
    const buf = Buffer.from(payload, 'utf8');

    if (this.probeSock) {
      for (const target of targets) {
        try {
          this.probeSock.send(buf, 0, buf.length, this.discoveryPort, target);
        } catch (_) {}
      }
      for (const peer of this.peers.values()) {
        if (peer.ip && peer.platform !== 'web') {
          try {
            this.probeSock.send(buf, 0, buf.length, this.discoveryPort, peer.ip);
          } catch (_) {}
        }
      }
    }

    if (this.listenSock) {
      for (const target of targets) {
        try {
          this.listenSock.send(buf, 0, buf.length, this.discoveryPort, target);
        } catch (_) {}
      }
    }
  }

  _handleUdpPacket(buf, rinfo) {
    let msg;
    try {
      msg = JSON.parse(buf.toString('utf8'));
    } catch (_) {
      return;
    }
    if (!msg || msg.magic !== PROTOCOL_MAGIC || !msg.deviceId) return;
    if (msg.deviceId === this.identity.deviceId) return;

    const peerIp = rinfo.address;
    const peerPort = Number(msg.httpPort) || DEFAULT_HTTP_PORT;

    if (msg.type === 'PROBE' || msg.type === 'HELLO') {
      const ack = Buffer.from(
        JSON.stringify({
          magic: PROTOCOL_MAGIC,
          type: 'ACK',
          ...this.identity,
          ts: Date.now()
        }),
        'utf8'
      );
      try {
        this.listenSock?.send(ack, 0, ack.length, rinfo.port, peerIp);
      } catch (_) {}
    }

    this._upsertDiscoveredPeer({
      deviceId: msg.deviceId,
      deviceName: msg.deviceName || 'Android Device',
      platform: msg.platform || 'android',
      ip: peerIp,
      httpPort: peerPort,
      lastDiscoveredAt: Date.now()
    });
  }

  _upsertDiscoveredPeer(info) {
    const existing = this.peers.get(info.deviceId);
    const activeWs = this.wsByPeer.get(info.deviceId);
    const connected = Boolean(activeWs && activeWs.readyState === WebSocket.OPEN);

    const peer = {
      ...existing,
      ...info,
      connected
    };
    this.peers.set(info.deviceId, peer);
    this._emitPeers();

    if (!connected && peer.platform !== 'web' && !this.connectingPeers.has(info.deviceId)) {
      this._connectOutboundWs(peer);
    }
  }

  async connectManualIp(ip, port = DEFAULT_HTTP_PORT) {
    const cleanIp = String(ip || '').trim();
    if (!cleanIp) throw new Error('IP address is required');
    const url = `http://${cleanIp}:${port}/api/ping`;
    const info = await this._fetchJson(url, 3000);
    if (!info || !info.deviceId) throw new Error('No AlterDrop peer responded at that address');
    if (info.deviceId === this.identity.deviceId) throw new Error('That address points to this PC');

    this._upsertDiscoveredPeer({
      deviceId: info.deviceId,
      deviceName: info.deviceName || cleanIp,
      platform: info.platform || 'android',
      ip: cleanIp,
      httpPort: Number(port),
      manual: true,
      lastDiscoveredAt: Date.now()
    });
    return this.peers.get(info.deviceId);
  }

  _fetchJson(urlStr, timeoutMs = 3000) {
    return new Promise((resolve, reject) => {
      const req = http.get(urlStr, { timeout: timeoutMs }, (res) => {
        let raw = '';
        res.on('data', (chunk) => (raw += chunk));
        res.on('end', () => {
          try {
            resolve(JSON.parse(raw));
          } catch (err) {
            reject(err);
          }
        });
      });
      req.on('timeout', () => {
        req.destroy(new Error('Request timed out'));
      });
      req.on('error', reject);
    });
  }

  _connectOutboundWs(peer) {
    this.connectingPeers.add(peer.deviceId);
    const id = this.identity;
    const qs = new URLSearchParams({
      deviceId: id.deviceId,
      deviceName: id.deviceName,
      platform: id.platform,
      httpPort: String(id.httpPort)
    });
    const wsUrl = `ws://${peer.ip}:${peer.httpPort}/ws?${qs.toString()}`;
    const ws = new WebSocket(wsUrl, { handshakeTimeout: 3000 });

    ws.on('open', () => {
      this.connectingPeers.delete(peer.deviceId);
      this._attachPeerSocket(peer.deviceId, ws, peer);
      this._sendWs(ws, 'hello', this.identity);
    });

    ws.on('error', () => {
      this.connectingPeers.delete(peer.deviceId);
    });

    ws.on('close', () => {
      this.connectingPeers.delete(peer.deviceId);
    });
  }

  _onIncomingWs(ws, request, parsedUrl) {
    const q = parsedUrl.searchParams;
    const remoteIp = (request.socket.remoteAddress || '').replace(/^::ffff:/, '');
    const peerId = q.get('deviceId');
    if (peerId && peerId !== this.identity.deviceId) {
      const peerInfo = {
        deviceId: peerId,
        deviceName: q.get('deviceName') || 'Peer Device',
        platform: q.get('platform') || 'android',
        ip: remoteIp,
        httpPort: Number(q.get('httpPort')) || DEFAULT_HTTP_PORT,
        lastDiscoveredAt: Date.now()
      };
      this._attachPeerSocket(peerId, ws, peerInfo);
      this._sendWs(ws, 'hello', this.identity);
    } else {
      ws._unidentified = true;
      ws._remoteIp = remoteIp;
      ws.on('message', (raw) => {
        if (!ws._unidentified) return;
        try {
          const msg = JSON.parse(raw.toString('utf8'));
          if (msg.event === 'hello' && msg.payload?.deviceId && msg.payload.deviceId !== this.identity.deviceId) {
            ws._unidentified = false;
            const p = msg.payload;
            this._attachPeerSocket(p.deviceId, ws, {
              deviceId: p.deviceId,
              deviceName: p.deviceName || 'Peer Device',
              platform: p.platform || 'android',
              ip: remoteIp,
              httpPort: Number(p.httpPort) || DEFAULT_HTTP_PORT,
              lastDiscoveredAt: Date.now()
            });
            this._sendWs(ws, 'hello', this.identity);
          }
        } catch (_) {}
      });
    }
  }

  _attachPeerSocket(deviceId, ws, peerInfo) {
    const prev = this.wsByPeer.get(deviceId);
    if (prev && prev !== ws) {
      try {
        prev._replaced = true;
        prev.close();
      } catch (_) {}
    }

    ws._lastSeen = Date.now();
    this.wsByPeer.set(deviceId, ws);

    const existing = this.peers.get(deviceId) || {};
    this.peers.set(deviceId, {
      ...existing,
      ...peerInfo,
      connected: true,
      lastDiscoveredAt: Date.now()
    });
    this._emitPeers();

    ws.on('pong', () => {
      ws._lastSeen = Date.now();
    });

    ws.on('message', (raw) => {
      ws._lastSeen = Date.now();
      this._handleWsMessage(deviceId, raw);
    });

    ws.on('close', () => {
      if (!ws._replaced) {
        this._cleanupSocket(deviceId, ws);
      }
    });

    ws.on('error', () => {
      if (!ws._replaced) {
        this._cleanupSocket(deviceId, ws);
      }
    });
  }

  _cleanupSocket(deviceId, ws) {
    if (this.wsByPeer.get(deviceId) === ws) {
      this.wsByPeer.delete(deviceId);
      const peer = this.peers.get(deviceId);
      if (peer) {
        peer.connected = false;
        if (peer.platform === 'web') {
          this.peers.delete(deviceId);
        }
        this._emitPeers();
      }
    }
  }

  _pruneStalePeers() {
    const now = Date.now();
    let changed = false;
    for (const [id, peer] of this.peers.entries()) {
      if (!peer.connected && !peer.manual && now - peer.lastDiscoveredAt > 12000) {
        this.peers.delete(id);
        changed = true;
      }
    }
    if (changed) this._emitPeers();
  }

  _sendWs(ws, event, payload) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ event, payload }));
    }
  }

  _broadcastWs(event, payload, targetDeviceId = null) {
    if (targetDeviceId) {
      const ws = this.wsByPeer.get(targetDeviceId);
      if (!ws || ws.readyState !== WebSocket.OPEN) {
        throw new Error('Target device is not connected');
      }
      this._sendWs(ws, event, payload);
      return;
    }
    let sent = 0;
    for (const ws of this.wsByPeer.values()) {
      if (ws.readyState === WebSocket.OPEN) {
        this._sendWs(ws, event, payload);
        sent += 1;
      }
    }
    if (sent === 0) {
      throw new Error('No device connected on the same Wi-Fi yet');
    }
  }

  _handleWsMessage(deviceId, raw) {
    let msg;
    try {
      msg = JSON.parse(raw.toString('utf8'));
    } catch (_) {
      return;
    }
    const { event, payload } = msg || {};
    if (!event) return;

    if (event === 'hello' && payload) {
      const existing = this.peers.get(deviceId) || {};
      this.peers.set(deviceId, {
        ...existing,
        deviceName: payload.deviceName || existing.deviceName,
        platform: payload.platform || existing.platform,
        httpPort: Number(payload.httpPort) || existing.httpPort || DEFAULT_HTTP_PORT,
        connected: true,
        lastDiscoveredAt: Date.now()
      });
      this._emitPeers();
      return;
    }

    if (event === 'text' && payload) {
      const item = {
        id: payload.id || crypto.randomUUID(),
        kind: 'text',
        direction: 'in',
        text: String(payload.text || ''),
        senderId: deviceId,
        senderName: payload.senderName || this.peers.get(deviceId)?.deviceName || 'Mobile',
        ts: payload.ts || Date.now()
      };
      this.configStore.addHistoryItem(item);
      this.emit('item-received', item);
      return;
    }

    if (event === 'pull-offer' && payload) {
      this._pullFileFromPeer(deviceId, payload);
      return;
    }

    if (event === 'transfer-progress' && payload) {
      this.emit('transfer-progress', payload);
      return;
    }

    if (event === 'transfer-complete' && payload) {
      if (payload.transferId && payload.sha256) {
        this.pendingVerifications.set(payload.transferId, payload.sha256);
      }
      this.emit('transfer-verify', payload);
      return;
    }

    if (event === 'transfer-error' && payload) {
      this.emit('transfer-error', payload);
    }
  }

  _handleHttpRequest(req, res) {
    const parsed = new URL(req.url, 'http://localhost');

    if (req.method === 'GET' && parsed.pathname === '/') {
      const webHtmlPath = path.join(__dirname, 'web-client.html');
      if (fs.existsSync(webHtmlPath)) {
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
        fs.createReadStream(webHtmlPath).pipe(res);
      } else {
        res.writeHead(200, { 'Content-Type': 'text/plain' });
        res.end('AlterDrop running');
      }
      return;
    }

    if (req.method === 'GET' && parsed.pathname === '/api/web-history') {
      const items = (this.configStore.get().history || []).slice(-20).map((it) => {
        if (it.kind === 'text') return { ...it, direction: it.direction === 'out' ? 'in' : 'out' };
        if (it.kind === 'file' && it.filePath && fs.existsSync(it.filePath)) {
          this.outgoingTransfers.set(it.id, {
            filePath: it.filePath,
            name: it.name,
            size: it.size,
            mime: getMimeType(it.filePath),
            ts: it.ts
          });
          return {
            id: it.id,
            kind: 'file',
            name: it.name,
            size: it.size,
            status: 'Ready',
            downloadUrl: `/api/pull/${encodeURIComponent(it.id)}`
          };
        }
        return null;
      }).filter(Boolean);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(items));
      return;
    }

    if (req.method === 'GET' && parsed.pathname === '/api/ping') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, protocolVersion: 2, ...this.identity }));
      return;
    }

    if (req.method === 'GET' && parsed.pathname.startsWith('/api/upload-status/')) {
      const tid = decodeURIComponent(parsed.pathname.slice('/api/upload-status/'.length));
      const rec = this.resumableIncoming.get(tid);
      if (rec && fs.existsSync(rec.partPath)) {
        const size = fs.statSync(rec.partPath).size;
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ exists: true, receivedBytes: size }));
      } else {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ exists: false, receivedBytes: 0 }));
      }
      return;
    }

    if (req.method === 'POST' && parsed.pathname === '/api/upload') {
      this._handleIncomingUpload(req, res);
      return;
    }

    if (req.method === 'GET' && parsed.pathname.startsWith('/api/pull/')) {
      const transferId = decodeURIComponent(parsed.pathname.slice('/api/pull/'.length));
      this._handlePullRequest(transferId, parsed, req, res);
      return;
    }

    if (req.method === 'GET' && parsed.pathname === '/api/speedtest') {
      const totalBytes = Math.min(64 * 1024 * 1024, Math.max(1024 * 1024, Number(parsed.searchParams.get('bytes')) || 16 * 1024 * 1024));
      res.writeHead(200, {
        'Content-Type': 'application/octet-stream',
        'Content-Length': totalBytes,
        'Cache-Control': 'no-store'
      });
      const chunk = Buffer.alloc(65536, 0x61);
      let sent = 0;
      const pump = () => {
        while (sent < totalBytes) {
          const left = totalBytes - sent;
          const slice = left >= chunk.length ? chunk : chunk.subarray(0, left);
          sent += slice.length;
          if (!res.write(slice)) {
            res.once('drain', pump);
            return;
          }
        }
        res.end();
      };
      req.on('close', () => { sent = totalBytes; });
      pump();
      return;
    }

    if (req.method === 'POST' && parsed.pathname === '/api/speedtest') {
      let received = 0;
      req.on('data', (c) => { received += c.length; });
      req.on('end', () => {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, receivedBytes: received }));
      });
      return;
    }

    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Not found' }));
  }

  async _handleIncomingUpload(req, res) {
    const saveDir = this.configStore.get().saveDir;
    const rawName = req.headers['x-file-name'] || `file_${Date.now()}`;
    const totalBytes = Number(req.headers['x-file-size']) || 0;
    const transferId = String(req.headers['x-transfer-id'] || crypto.randomUUID());
    const senderId = String(req.headers['x-sender-id'] || '');
    const senderName = decodeURIComponent(String(req.headers['x-sender-name'] || 'Mobile'));
    const expectedSha = req.headers['x-sha256'] ? String(req.headers['x-sha256']) : null;
    const reqOffset = Math.max(0, Number(req.headers['x-offset']) || 0);

    let finalPath;
    let partPath;
    let resumeOffset = 0;
    const prevRec = this.resumableIncoming.get(transferId);

    if (reqOffset > 0 && prevRec && fs.existsSync(prevRec.partPath)) {
      const existingSize = fs.statSync(prevRec.partPath).size;
      if (existingSize >= reqOffset) {
        finalPath = prevRec.finalPath;
        partPath = prevRec.partPath;
        resumeOffset = reqOffset;
        if (existingSize > reqOffset) {
          fs.truncateSync(partPath, reqOffset);
        }
      }
    }

    if (!finalPath) {
      finalPath = resolveUniqueFilePath(saveDir, rawName);
      partPath = `${finalPath}.part`;
      this.resumableIncoming.set(transferId, { partPath, finalPath, totalBytes, senderId, senderName });
    }

    const fileName = path.basename(finalPath);
    const item = {
      id: transferId,
      kind: 'file',
      direction: 'in',
      name: fileName,
      size: totalBytes,
      filePath: finalPath,
      status: 'transferring',
      receivedBytes: resumeOffset,
      speedBps: 0,
      senderId,
      senderName,
      ts: Date.now()
    };
    this.emit('transfer-start', item);

    let hash;
    try {
      hash = resumeOffset > 0 ? await hashFilePrefix(partPath, resumeOffset) : crypto.createHash('sha256');
    } catch (err) {
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: err.message }));
      return;
    }

    const writeStream = fs.createWriteStream(partPath, {
      flags: resumeOffset > 0 ? 'a' : 'w',
      highWaterMark: CHUNK_SIZE
    });
    let receivedBytes = resumeOffset;
    const startTime = Date.now();
    let lastEmit = 0;
    let finished = false;

    const cleanupInterrupted = (errMsg, keepPart = true) => {
      if (finished) return;
      finished = true;
      try { writeStream.destroy(); } catch (_) {}
      if (!keepPart) {
        this.resumableIncoming.delete(transferId);
        try { if (fs.existsSync(partPath)) fs.unlinkSync(partPath); } catch (_) {}
      } else {
        const interrupted = {
          ...item,
          status: 'interrupted',
          receivedBytes,
          partPath,
          error: errMsg
        };
        this.configStore.addHistoryItem(interrupted);
      }
      this.emit('transfer-error', { transferId, message: errMsg, resumable: keepPart, receivedBytes });
      if (!res.headersSent) {
        res.writeHead(500, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, error: errMsg }));
      }
    };

    req.on('data', (chunk) => {
      receivedBytes += chunk.length;
      hash.update(chunk);
      const ok = writeStream.write(chunk);
      if (!ok) {
        req.pause();
        writeStream.once('drain', () => req.resume());
      }
      const now = Date.now();
      if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
        lastEmit = now;
        const elapsed = Math.max(0.05, (now - startTime) / 1000);
        const speed = Math.round((receivedBytes - resumeOffset) / elapsed);
        this.emit('transfer-progress', {
          transferId,
          receivedBytes,
          totalBytes: totalBytes || receivedBytes,
          speedBps: speed
        });
      }
    });

    req.on('aborted', () => cleanupInterrupted('Transfer interrupted — ready to resume', true));
    req.on('error', (err) => cleanupInterrupted(err.message, true));
    writeStream.on('error', (err) => cleanupInterrupted(err.message, false));

    req.on('end', () => {
      writeStream.end(() => {
        if (finished) return;
        finished = true;
        const actualSha = hash.digest('hex');
        const expected = expectedSha || this.pendingVerifications.get(transferId);
        if (expected && expected !== actualSha) {
          this.resumableIncoming.delete(transferId);
          try { fs.unlinkSync(partPath); } catch (_) {}
          const msg = 'Checksum verification failed';
          this.emit('transfer-error', { transferId, message: msg });
          res.writeHead(422, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: msg }));
          return;
        }
        this.resumableIncoming.delete(transferId);
        fs.renameSync(partPath, finalPath);
        const elapsed = Math.max(0.01, (Date.now() - startTime) / 1000);
        const completed = {
          ...item,
          size: receivedBytes,
          receivedBytes,
          status: 'done',
          sha256: actualSha,
          speedBps: Math.round((receivedBytes - resumeOffset) / elapsed)
        };
        this.configStore.addHistoryItem(completed);
        this.emit('transfer-complete', completed);
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, transferId, savedName: fileName, sha256: actualSha }));
      });
    });
  }

  _handlePullRequest(transferId, parsedUrl, req, res) {
    const entry = this.outgoingTransfers.get(transferId);
    if (!entry || !fs.existsSync(entry.filePath)) {
      res.writeHead(404, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: 'Transfer expired or missing' }));
      return;
    }

    const stat = fs.statSync(entry.filePath);
    let offset = Math.max(0, Number(parsedUrl.searchParams.get('offset')) || 0);
    const rangeHdr = req.headers['range'];
    if (rangeHdr) {
      const m = /^bytes=(\d+)-/.exec(String(rangeHdr));
      if (m) offset = Math.max(0, parseInt(m[1], 10));
    }
    if (offset >= stat.size && stat.size > 0) offset = 0;

    const remaining = Math.max(0, stat.size - offset);
    const headers = {
      'Content-Type': entry.mime || 'application/octet-stream',
      'Content-Length': remaining,
      'Accept-Ranges': 'bytes',
      'Content-Disposition': `attachment; filename="${sanitizeFilename(entry.name)}"`,
      'X-File-Name': encodeURIComponent(entry.name),
      'X-File-Size': String(stat.size)
    };
    if (offset > 0) {
      headers['Content-Range'] = `bytes ${offset}-${Math.max(offset, stat.size - 1)}/${stat.size}`;
      res.writeHead(206, headers);
    } else {
      res.writeHead(200, headers);
    }

    const stream = fs.createReadStream(entry.filePath, { start: offset, highWaterMark: CHUNK_SIZE });
    let sentBytes = offset;
    const startTime = Date.now();
    let lastEmit = 0;

    stream.on('data', (chunk) => {
      sentBytes += chunk.length;
      const now = Date.now();
      if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
        lastEmit = now;
        const elapsed = Math.max(0.05, (now - startTime) / 1000);
        this.emit('transfer-progress', {
          transferId,
          receivedBytes: sentBytes,
          totalBytes: stat.size,
          speedBps: Math.round((sentBytes - offset) / elapsed)
        });
      }
    });

    stream.on('end', () => {
      const completed = {
        id: transferId,
        kind: 'file',
        direction: 'out',
        name: entry.name,
        size: stat.size,
        filePath: entry.filePath,
        status: 'done',
        receivedBytes: stat.size,
        ts: entry.ts
      };
      this.configStore.addHistoryItem(completed);
      this.emit('transfer-complete', completed);
    });

    req.on('close', () => {
      if (!stream.readableEnded) stream.destroy();
    });

    stream.pipe(res);
  }

  async _pullFileFromPeer(deviceId, offer, isResume = false) {
    const peer = this.peers.get(deviceId);
    if (!peer) return;

    const saveDir = this.configStore.get().saveDir;
    const transferId = offer.transferId || crypto.randomUUID();
    let finalPath;
    let partPath;
    let resumeOffset = 0;

    const prevRec = this.resumableIncoming.get(transferId);
    if (isResume && prevRec && fs.existsSync(prevRec.partPath)) {
      finalPath = prevRec.finalPath;
      partPath = prevRec.partPath;
      resumeOffset = fs.statSync(partPath).size;
    } else {
      finalPath = resolveUniqueFilePath(saveDir, offer.name || `file_${Date.now()}`);
      partPath = `${finalPath}.part`;
      this.resumableIncoming.set(transferId, { partPath, finalPath, offer, peerId: deviceId });
    }

    const fileName = path.basename(finalPath);
    const totalBytes = Number(offer.size) || 0;

    const item = {
      id: transferId,
      kind: 'file',
      direction: 'in',
      name: fileName,
      size: totalBytes,
      filePath: finalPath,
      partPath,
      status: 'transferring',
      receivedBytes: resumeOffset,
      speedBps: 0,
      senderId: deviceId,
      senderName: offer.senderName || peer.deviceName,
      ts: offer.ts || Date.now()
    };
    this.emit('transfer-start', item);

    let hash;
    try {
      hash = resumeOffset > 0 ? await hashFilePrefix(partPath, resumeOffset) : crypto.createHash('sha256');
    } catch (err) {
      this.emit('transfer-error', { transferId, message: err.message });
      return;
    }

    const url = `http://${peer.ip}:${peer.httpPort}/api/pull/${encodeURIComponent(transferId)}`;
    const reqHeaders = resumeOffset > 0 ? { Range: `bytes=${resumeOffset}-` } : {};
    const req = http.get(url, { headers: reqHeaders }, (res) => {
      if (res.statusCode !== 200 && res.statusCode !== 206) {
        this.emit('transfer-error', { transferId, message: `Peer returned HTTP ${res.statusCode}` });
        res.resume();
        return;
      }

      // If peer ignored Range and returned 200, restart from 0 cleanly
      const appendMode = res.statusCode === 206 && resumeOffset > 0;
      const effectiveOffset = appendMode ? resumeOffset : 0;
      if (!appendMode && resumeOffset > 0) {
        hash = crypto.createHash('sha256');
      }

      const contentLen = Number(res.headers['content-length']) || 0;
      const totalExpected = totalBytes || (effectiveOffset + contentLen);
      const writeStream = fs.createWriteStream(partPath, {
        flags: appendMode ? 'a' : 'w',
        highWaterMark: CHUNK_SIZE
      });
      let receivedBytes = effectiveOffset;
      const startTime = Date.now();
      let lastEmit = 0;
      let aborted = false;

      const interrupt = (errMsg) => {
        if (aborted) return;
        aborted = true;
        try { writeStream.destroy(); } catch (_) {}
        const interrupted = {
          ...item,
          status: 'interrupted',
          receivedBytes,
          partPath,
          error: errMsg
        };
        this.configStore.addHistoryItem(interrupted);
        this.emit('transfer-error', { transferId, message: errMsg, resumable: true, receivedBytes });
      };

      res.on('data', (chunk) => {
        receivedBytes += chunk.length;
        hash.update(chunk);
        const ok = writeStream.write(chunk);
        if (!ok) {
          res.pause();
          writeStream.once('drain', () => res.resume());
        }
        const now = Date.now();
        if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
          lastEmit = now;
          const elapsed = Math.max(0.05, (now - startTime) / 1000);
          const speedBps = Math.round((receivedBytes - effectiveOffset) / elapsed);
          this.emit('transfer-progress', {
            transferId,
            receivedBytes,
            totalBytes: totalExpected || receivedBytes,
            speedBps
          });
          const ws = this.wsByPeer.get(deviceId);
          if (ws) {
            this._sendWs(ws, 'transfer-progress', {
              transferId,
              receivedBytes,
              totalBytes: totalExpected || receivedBytes,
              speedBps
            });
          }
        }
      });

      res.on('error', (err) => interrupt(err.message));
      res.on('aborted', () => interrupt('Connection lost — tap Resume when Wi-Fi returns'));
      writeStream.on('error', (err) => interrupt(err.message));

      res.on('end', () => {
        if (aborted) return;
        if (totalExpected > 0 && receivedBytes < totalExpected) {
          writeStream.end(() => interrupt('Partial transfer — tap Resume to continue'));
          return;
        }
        writeStream.end(() => {
          const actualSha = hash.digest('hex');
          const expectedSha = res.headers['x-sha256'] || this.pendingVerifications.get(transferId);
          if (expectedSha && expectedSha !== actualSha) {
            this.resumableIncoming.delete(transferId);
            try { fs.unlinkSync(partPath); } catch (_) {}
            this.emit('transfer-error', { transferId, message: 'Checksum verification failed' });
            return;
          }
          this.resumableIncoming.delete(transferId);
          fs.renameSync(partPath, finalPath);
          const elapsed = Math.max(0.01, (Date.now() - startTime) / 1000);
          const completed = {
            ...item,
            size: receivedBytes,
            receivedBytes,
            status: 'done',
            sha256: actualSha,
            speedBps: Math.round((receivedBytes - effectiveOffset) / elapsed)
          };
          this.configStore.addHistoryItem(completed);
          this.emit('transfer-complete', completed);
          const ws = this.wsByPeer.get(deviceId);
          if (ws) {
            this._sendWs(ws, 'transfer-ack', { transferId, savedName: fileName, sha256: actualSha });
          }
        });
      });
    });

    req.on('error', (err) => {
      const interrupted = { ...item, status: 'interrupted', receivedBytes: resumeOffset, error: err.message };
      this.configStore.addHistoryItem(interrupted);
      this.emit('transfer-error', { transferId, message: err.message, resumable: true, receivedBytes: resumeOffset });
    });
  }

  resumeTransfer(transferId) {
    const rec = this.resumableIncoming.get(transferId);
    if (rec && rec.offer && rec.peerId) {
      this._pullFileFromPeer(rec.peerId, rec.offer, true);
      return { ok: true, mode: 'pull' };
    }
    const histItem = (this.configStore.get().history || []).find((h) => h.id === transferId);
    if (histItem && histItem.direction === 'out' && histItem.filePath && fs.existsSync(histItem.filePath)) {
      const peer = this._resolveTargetPeer(histItem.targetId);
      this._sendSingleFile(histItem.filePath, peer, transferId);
      return { ok: true, mode: 'push' };
    }
    return { ok: false, error: 'Cannot resume: original file or peer session expired' };
  }

  sendText(text, targetDeviceId = null) {
    const cleanText = String(text || '');
    if (!cleanText.trim()) throw new Error('Text cannot be empty');

    const item = {
      id: crypto.randomUUID(),
      kind: 'text',
      direction: 'out',
      text: cleanText,
      senderId: this.identity.deviceId,
      senderName: this.identity.deviceName,
      ts: Date.now()
    };

    this._broadcastWs('text', item, targetDeviceId);
    this.configStore.addHistoryItem(item);
    this.emit('item-sent', item);
    return item;
  }

  async sendImageBuffer(buffer, filename = null, targetDeviceId = null) {
    const tmpDir = path.join(os.tmpdir(), 'alterdrop-clipboard');
    fs.mkdirSync(tmpDir, { recursive: true });
    const name = filename || `screenshot_${Date.now()}.png`;
    const tmpPath = path.join(tmpDir, name);
    fs.writeFileSync(tmpPath, buffer);
    return this.sendFiles([tmpPath], targetDeviceId);
  }

  async sendFiles(filePaths, targetDeviceId = null) {
    const targetPeer = this._resolveTargetPeer(targetDeviceId);
    const expanded = [];
    for (const rawPath of filePaths) {
      if (!fs.existsSync(rawPath)) continue;
      const stat = fs.statSync(rawPath);
      if (stat.isDirectory()) expanded.push(...this._walkFiles(rawPath));
      else expanded.push(rawPath);
    }

    if (expanded.length === 0) return [];
    const results = new Array(expanded.length);
    let cursor = 0;

    const workerCount = Math.min(PARALLEL_TRANSFERS, expanded.length);
    const workers = Array.from({ length: workerCount }, async () => {
      while (cursor < expanded.length) {
        const idx = cursor++;
        results[idx] = await this._sendSingleFile(expanded[idx], targetPeer);
      }
    });
    await Promise.all(workers);
    return results;
  }

  _walkFiles(dir) {
    const out = [];
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) out.push(...this._walkFiles(full));
      else if (entry.isFile()) out.push(full);
    }
    return out;
  }

  _resolveTargetPeer(targetDeviceId) {
    if (targetDeviceId) {
      const p = this.peers.get(targetDeviceId);
      if (!p || !p.connected) throw new Error('Selected device is not connected');
      return p;
    }
    for (const p of this.peers.values()) {
      if (p.connected) return p;
    }
    throw new Error('No device connected on the same Wi-Fi yet');
  }

  async _sendSingleFile(filePath, peer, existingTransferId = null) {
    const stat = fs.statSync(filePath);
    const name = path.basename(filePath);
    const transferId = existingTransferId || crypto.randomUUID();
    const mime = getMimeType(filePath);
    const ts = Date.now();

    // Browser web clients don't host /api/upload — offer pull over WS
    if (peer.platform === 'web') {
      this.outgoingTransfers.set(transferId, {
        filePath,
        name,
        size: stat.size,
        mime,
        targetDeviceId: peer.deviceId,
        ts
      });
      const ws = this.wsByPeer.get(peer.deviceId);
      if (!ws || ws.readyState !== WebSocket.OPEN) {
        throw new Error('Browser peer disconnected');
      }
      const item = {
        id: transferId,
        kind: 'file',
        direction: 'out',
        name,
        size: stat.size,
        filePath,
        status: 'done',
        receivedBytes: stat.size,
        targetId: peer.deviceId,
        targetName: peer.deviceName,
        ts
      };
      this.configStore.addHistoryItem(item);
      this.emit('transfer-complete', item);
      this._sendWs(ws, 'pull-offer', {
        transferId,
        name,
        size: stat.size,
        mime,
        senderId: this.identity.deviceId,
        senderName: this.identity.deviceName,
        ts
      });
      return item;
    }

    let offset = 0;
    if (existingTransferId) {
      try {
        const st = await this._fetchJson(
          `http://${peer.ip}:${peer.httpPort}/api/upload-status/${encodeURIComponent(transferId)}`,
          1500
        );
        if (st && st.exists && st.receivedBytes > 0 && st.receivedBytes < stat.size) {
          offset = st.receivedBytes;
        }
      } catch (_) {}
    }

    return new Promise((resolve, reject) => {
      const item = {
        id: transferId,
        kind: 'file',
        direction: 'out',
        name,
        size: stat.size,
        filePath,
        status: 'transferring',
        receivedBytes: offset,
        speedBps: 0,
        targetId: peer.deviceId,
        targetName: peer.deviceName,
        ts
      };
      this.emit('transfer-start', item);

      const remainingBytes = Math.max(0, stat.size - offset);
      const req = http.request(
        {
          hostname: peer.ip,
          port: peer.httpPort,
          path: '/api/upload',
          method: 'POST',
          headers: {
            'Content-Type': 'application/octet-stream',
            'Content-Length': remainingBytes,
            'X-File-Name': encodeURIComponent(name),
            'X-File-Size': String(stat.size),
            'X-Transfer-Id': transferId,
            'X-Offset': String(offset),
            'X-Sender-Id': this.identity.deviceId,
            'X-Sender-Name': encodeURIComponent(this.identity.deviceName)
          }
        },
        (res) => {
          let body = '';
          res.on('data', (d) => (body += d));
          res.on('end', () => {
            this.activeUploads.delete(transferId);
            if (res.statusCode >= 200 && res.statusCode < 300) {
              const elapsed = Math.max(0.01, (Date.now() - startTime) / 1000);
              const completed = {
                ...item,
                status: 'done',
                receivedBytes: stat.size,
                speedBps: Math.round(remainingBytes / elapsed)
              };
              this.configStore.addHistoryItem(completed);
              this.emit('transfer-complete', completed);
              resolve(completed);
            } else {
              const errMsg = `Upload rejected (${res.statusCode}): ${body}`;
              this.emit('transfer-error', { transferId, message: errMsg });
              reject(new Error(errMsg));
            }
          });
        }
      );

      const startTime = Date.now();
      let sentBytes = offset;
      let lastEmit = 0;
      const stream = fs.createReadStream(filePath, { start: offset, highWaterMark: CHUNK_SIZE });

      this.activeUploads.set(transferId, {
        abort: () => {
          stream.destroy();
          req.destroy(new Error('Cancelled by user'));
        }
      });

      stream.on('data', (chunk) => {
        sentBytes += chunk.length;
        const now = Date.now();
        if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
          lastEmit = now;
          const elapsed = Math.max(0.05, (now - startTime) / 1000);
          this.emit('transfer-progress', {
            transferId,
            receivedBytes: sentBytes,
            totalBytes: stat.size,
            speedBps: Math.round((sentBytes - offset) / elapsed)
          });
        }
      });

      stream.on('error', (err) => {
        this.activeUploads.delete(transferId);
        req.destroy(err);
      });

      req.on('error', (err) => {
        this.activeUploads.delete(transferId);
        const ws = this.wsByPeer.get(peer.deviceId);
        if (ws && ws.readyState === WebSocket.OPEN && !err.message.includes('Cancelled')) {
          this.outgoingTransfers.set(transferId, {
            filePath,
            name,
            size: stat.size,
            mime,
            targetDeviceId: peer.deviceId,
            ts
          });
          this._sendWs(ws, 'pull-offer', {
            transferId,
            name,
            size: stat.size,
            mime,
            senderId: this.identity.deviceId,
            senderName: this.identity.deviceName,
            ts
          });
          resolve({ ...item, status: 'transferring' });
          return;
        }
        const interrupted = { ...item, status: 'interrupted', receivedBytes: sentBytes, error: err.message };
        this.configStore.addHistoryItem(interrupted);
        this.emit('transfer-error', { transferId, message: err.message, resumable: true });
        reject(err);
      });

      stream.pipe(req);
    });
  }

  async runSpeedTest(targetDeviceId = null) {
    const peer = this._resolveTargetPeer(targetDeviceId);
    if (peer.platform === 'web') {
      throw new Error('Speed test requires the AlterDrop mobile or desktop app');
    }

    // 1. Ping RTT (average of 3 pings)
    const pings = [];
    for (let i = 0; i < 3; i++) {
      const t0 = performance.now();
      await this._fetchJson(`http://${peer.ip}:${peer.httpPort}/api/ping`, 2000);
      pings.push(performance.now() - t0);
    }
    const pingMs = Math.max(1, Math.round(pings.reduce((a, b) => a + b, 0) / pings.length));

    // 2. Download test (16 MB from peer -> PC)
    const dlBytes = 16 * 1024 * 1024;
    const dlStart = performance.now();
    const actualDl = await new Promise((resolve, reject) => {
      let got = 0;
      const req = http.get(`http://${peer.ip}:${peer.httpPort}/api/speedtest?bytes=${dlBytes}`, { timeout: 15000 }, (res) => {
        if (res.statusCode !== 200) {
          res.resume();
          reject(new Error(`Peer speedtest HTTP ${res.statusCode}`));
          return;
        }
        res.on('data', (c) => { got += c.length; });
        res.on('end', () => resolve(got));
        res.on('error', reject);
      });
      req.on('error', reject);
    });
    const dlSecs = Math.max(0.01, (performance.now() - dlStart) / 1000);
    const downloadBps = Math.round(actualDl / dlSecs);

    // 3. Upload test (16 MB from PC -> peer)
    const ulBytes = 16 * 1024 * 1024;
    const ulChunk = Buffer.alloc(65536, 0x62);
    const ulStart = performance.now();
    await new Promise((resolve, reject) => {
      const req = http.request(
        {
          hostname: peer.ip,
          port: peer.httpPort,
          path: '/api/speedtest',
          method: 'POST',
          headers: {
            'Content-Type': 'application/octet-stream',
            'Content-Length': ulBytes
          },
          timeout: 15000
        },
        (res) => {
          res.resume();
          res.on('end', resolve);
        }
      );
      req.on('error', reject);
      let sent = 0;
      const pump = () => {
        while (sent < ulBytes) {
          const left = ulBytes - sent;
          const slice = left >= ulChunk.length ? ulChunk : ulChunk.subarray(0, left);
          sent += slice.length;
          if (!req.write(slice)) {
            req.once('drain', pump);
            return;
          }
        }
        req.end();
      };
      pump();
    });
    const ulSecs = Math.max(0.01, (performance.now() - ulStart) / 1000);
    const uploadBps = Math.round(ulBytes / ulSecs);

    return {
      peerName: peer.deviceName,
      pingMs,
      downloadBps,
      uploadBps
    };
  }

  cancelTransfer(transferId) {
    const active = this.activeUploads.get(transferId);
    if (active) active.abort();
  }

  getPeers() {
    return Array.from(this.peers.values());
  }

  getNetworkInfo() {
    const info = getLocalNetworkInfo();
    const firstIp = info.addresses[0]?.address || '127.0.0.1';
    return {
      ...this.identity,
      discoveryPort: this.discoveryPort,
      interfaces: info.addresses,
      webUrl: `http://${firstIp}:${this.actualHttpPort}`
    };
  }

  _emitPeers() {
    this.emit('peers-changed', this.getPeers());
  }
}

module.exports = {
  LanEngine,
  DISCOVERY_PORT,
  DEFAULT_HTTP_PORT,
  PARALLEL_TRANSFERS,
  sanitizeFilename,
  resolveUniqueFilePath,
  getLocalNetworkInfo
};
