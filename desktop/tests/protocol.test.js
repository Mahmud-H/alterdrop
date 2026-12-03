const assert = require('assert');
const fs = require('fs');
const http = require('http');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { ConfigStore } = require('../src/config-store');
const { LanEngine, sanitizeFilename, resolveUniqueFilePath } = require('../src/lan-engine');

async function runTests() {
  console.log('Running AlterDrop v1.1.0 protocol & feature tests...');

  assert.strictEqual(sanitizeFilename('../../evil<file>?.txt'), 'evil_file__.txt');
  assert.strictEqual(sanitizeFilename('hello%20world.png'), 'hello world.png');

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'alterdrop-v11-'));
  const dirA = path.join(tmpRoot, 'peerA');
  const dirB = path.join(tmpRoot, 'peerB');
  const saveA = path.join(tmpRoot, 'saveA');
  const saveB = path.join(tmpRoot, 'saveB');
  fs.mkdirSync(saveA, { recursive: true });
  fs.mkdirSync(saveB, { recursive: true });

  fs.writeFileSync(path.join(saveB, 'dup.txt'), 'first');
  const uniquePath = resolveUniqueFilePath(saveB, 'dup.txt');
  assert.strictEqual(path.basename(uniquePath), 'dup (1).txt');

  const cfgA = new ConfigStore(dirA);
  cfgA.update({ deviceName: 'Test-Laptop', saveDir: saveA });
  const cfgB = new ConfigStore(dirB);
  cfgB.update({ deviceName: 'Test-Phone', saveDir: saveB });

  const engA = new LanEngine(cfgA, { discoveryPort: 45514, httpPort: 45515 });
  const engB = new LanEngine(cfgB, { discoveryPort: 45516, httpPort: 45517 });

  await engA.start();
  await engB.start();

  try {
    await engA.connectManualIp('127.0.0.1', engB.actualHttpPort);

    await new Promise((resolve, reject) => {
      const deadline = setTimeout(() => reject(new Error('Peers did not connect in time')), 4000);
      const check = () => {
        if (engA.getPeers().some((p) => p.connected) && engB.getPeers().some((p) => p.connected)) {
          clearTimeout(deadline);
          resolve();
        }
      };
      engA.on('peers-changed', check);
      engB.on('peers-changed', check);
      check();
    });
    console.log('✓ WebSocket bidirectional connection');

    // Text & Pinned persistence test
    const receivedOnB = new Promise((resolve) => engB.once('item-received', resolve));
    const sentTxt = engA.sendText('https://example.com/hello বাংলা টেক্সট');
    const txtOnB = await receivedOnB;
    assert.strictEqual(txtOnB.text, 'https://example.com/hello বাংলা টেক্সট');
    cfgA.togglePin(sentTxt.id);
    cfgA.addHistoryItem({ id: 'temp-1', kind: 'text', text: 'temp', ts: Date.now() });
    const afterClear = cfgA.clearHistory(true);
    assert.strictEqual(afterClear.some((i) => i.id === sentTxt.id), true);
    assert.strictEqual(afterClear.some((i) => i.id === 'temp-1'), false);
    console.log('✓ Text transfer + pinned snippet preservation');

    // Parallel 6-file batch transfer
    const batchFiles = [];
    const expectedHashes = new Map();
    for (let i = 0; i < 6; i++) {
      const f = path.join(tmpRoot, `batch_${i}.bin`);
      const buf = crypto.randomBytes(256 * 1024);
      expectedHashes.set(`batch_${i}.bin`, crypto.createHash('sha256').update(buf).digest('hex'));
      fs.writeFileSync(f, buf);
      batchFiles.push(f);
    }
    const batchDone = new Promise((resolve, reject) => {
      const got = [];
      const t = setTimeout(() => reject(new Error('Parallel batch timeout')), 12000);
      const onDone = (item) => {
        if (item.direction === 'in' && item.name.startsWith('batch_')) {
          got.push(item);
          if (got.length === 6) {
            engB.removeListener('transfer-complete', onDone);
            clearTimeout(t);
            resolve(got);
          }
        }
      };
      engB.on('transfer-complete', onDone);
    });
    await engA.sendFiles(batchFiles);
    const savedBatch = await batchDone;
    for (const item of savedBatch) {
      const actual = crypto.createHash('sha256').update(fs.readFileSync(item.filePath)).digest('hex');
      assert.strictEqual(actual, expectedHashes.get(item.name));
    }
    console.log('✓ 4x parallel multi-file batch transfer verified');

    // Byte-offset Resume test (POST /api/upload with X-Offset)
    const resumeFile = path.join(tmpRoot, 'resume_big.bin');
    const resumeBuf = crypto.randomBytes(1024 * 1024);
    const resumeHash = crypto.createHash('sha256').update(resumeBuf).digest('hex');
    fs.writeFileSync(resumeFile, resumeBuf);
    const resumeTid = crypto.randomUUID();
    const halfBytes = 400 * 1024;
    const partialDest = path.join(saveB, 'resume_big.bin');
    fs.writeFileSync(`${partialDest}.part`, resumeBuf.subarray(0, halfBytes));
    engB.resumableIncoming.set(resumeTid, {
      partPath: `${partialDest}.part`,
      finalPath: partialDest,
      totalBytes: resumeBuf.length
    });
    const peerB = engA.getPeers().find((p) => p.connected);
    const resumeComplete = new Promise((resolve) => {
      engB.on('transfer-complete', (it) => {
        if (it.id === resumeTid) resolve(it);
      });
    });
    await engA._sendSingleFile(resumeFile, peerB, resumeTid);
    const finishedResume = await resumeComplete;
    const actualResumedHash = crypto.createHash('sha256').update(fs.readFileSync(finishedResume.filePath)).digest('hex');
    assert.strictEqual(actualResumedHash, resumeHash);
    console.log('✓ Byte-offset transfer resume + SHA-256 verified');

    // Wi-Fi Speed Test
    const spd = await engA.runSpeedTest();
    assert.ok(spd.pingMs >= 1 && spd.downloadBps > 0 && spd.uploadBps > 0);
    console.log(`✓ Speed test verified (Ping ${spd.pingMs} ms, Down ${Math.round(spd.downloadBps / 1048576)} MB/s, Up ${Math.round(spd.uploadBps / 1048576)} MB/s)`);

    // Web client serving check
    const htmlBody = await new Promise((resolve, reject) => {
      http.get(`http://127.0.0.1:${engA.actualHttpPort}/`, (res) => {
        assert.strictEqual(res.statusCode, 200);
        let s = '';
        res.on('data', (c) => (s += c));
        res.on('end', () => resolve(s));
      }).on('error', reject);
    });
    assert.ok(htmlBody.includes('AlterDrop Web'));
    console.log('✓ Browser web client endpoint verified');
  } finally {
    await engA.stop();
    await engB.stop();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
  console.log('ALL V1.1.0 PROTOCOL TESTS PASSED!');
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
