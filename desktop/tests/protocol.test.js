const assert = require('assert');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { ConfigStore } = require('../src/config-store');
const { LanEngine, sanitizeFilename, resolveUniqueFilePath } = require('../src/lan-engine');

async function runTests() {
  console.log('Running AlterDrop protocol & transfer tests...');

  // 1. Filename sanitization & collision checks
  assert.strictEqual(sanitizeFilename('../../evil<file>?.txt'), 'evil_file__.txt');
  assert.strictEqual(sanitizeFilename('hello%20world.png'), 'hello world.png');

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'alterdrop-test-'));
  const dirA = path.join(tmpRoot, 'peerA');
  const dirB = path.join(tmpRoot, 'peerB');
  const saveA = path.join(tmpRoot, 'saveA');
  const saveB = path.join(tmpRoot, 'saveB');
  fs.mkdirSync(saveA, { recursive: true });
  fs.mkdirSync(saveB, { recursive: true });

  fs.writeFileSync(path.join(saveB, 'dup.txt'), 'first');
  const uniquePath = resolveUniqueFilePath(saveB, 'dup.txt');
  assert.strictEqual(path.basename(uniquePath), 'dup (1).txt');

  // 2. Two independent engines connecting via loopback/manual & transferring text + 3MB binary file
  const cfgA = new ConfigStore(dirA);
  cfgA.update({ deviceName: 'Test-Laptop', saveDir: saveA });
  const cfgB = new ConfigStore(dirB);
  cfgB.update({ deviceName: 'Test-Phone', saveDir: saveB });

  const engA = new LanEngine(cfgA, { discoveryPort: 45494, httpPort: 45495 });
  const engB = new LanEngine(cfgB, { discoveryPort: 45496, httpPort: 45497 });

  await engA.start();
  await engB.start();

  try {
    // Connect A -> B directly over local IP
    await engA.connectManualIp('127.0.0.1', engB.actualHttpPort);

    await new Promise((resolve, reject) => {
      const deadline = setTimeout(() => reject(new Error('Peers did not connect in time')), 4000);
      const check = () => {
        const aPeers = engA.getPeers().filter((p) => p.connected);
        const bPeers = engB.getPeers().filter((p) => p.connected);
        if (aPeers.length > 0 && bPeers.length > 0) {
          clearTimeout(deadline);
          resolve();
        }
      };
      engA.on('peers-changed', check);
      engB.on('peers-changed', check);
      check();
    });
    console.log('✓ WebSocket bidirectional peer connection established');

    // Test Text transfer A -> B and B -> A
    const receivedOnB = new Promise((resolve) => engB.once('item-received', resolve));
    engA.sendText('https://example.com/hello বাংলা টেক্সট');
    const txtOnB = await receivedOnB;
    assert.strictEqual(txtOnB.text, 'https://example.com/hello বাংলা টেক্সট');

    const receivedOnA = new Promise((resolve) => engA.once('item-received', resolve));
    engB.sendText('Quick reply from phone!');
    const txtOnA = await receivedOnA;
    assert.strictEqual(txtOnA.text, 'Quick reply from phone!');
    console.log('✓ Bidirectional text & Unicode transfer verified');

    // Test 3MB Binary File transfer A -> B
    const sampleFile = path.join(tmpRoot, 'sample_3mb.bin');
    const payloadBuf = crypto.randomBytes(3 * 1024 * 1024);
    const expectedHash = crypto.createHash('sha256').update(payloadBuf).digest('hex');
    fs.writeFileSync(sampleFile, payloadBuf);

    const fileCompleteOnB = new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('File transfer timeout')), 10000);
      engB.on('transfer-complete', (item) => {
        if (item.direction === 'in' && item.name === 'sample_3mb.bin') {
          clearTimeout(t);
          resolve(item);
        }
      });
    });

    await engA.sendFiles([sampleFile]);
    const savedItem = await fileCompleteOnB;
    const actualBuf = fs.readFileSync(savedItem.filePath);
    const actualHash = crypto.createHash('sha256').update(actualBuf).digest('hex');
    assert.strictEqual(actualHash, expectedHash);
    console.log('✓ 3MB file streamed and SHA-256 verified');

    // Test Pull-Offer fallback B -> A
    const pullSource = path.join(tmpRoot, 'pull_test.bin');
    const pullBuf = crypto.randomBytes(512 * 1024);
    const pullHash = crypto.createHash('sha256').update(pullBuf).digest('hex');
    fs.writeFileSync(pullSource, pullBuf);

    const pullCompleteOnA = new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('Pull transfer timeout')), 10000);
      engA.on('transfer-complete', (item) => {
        if (item.direction === 'in' && item.name === 'pull_test.bin') {
          clearTimeout(t);
          resolve(item);
        }
      });
    });

    const transferId = crypto.randomUUID();
    engB.outgoingTransfers.set(transferId, {
      filePath: pullSource,
      name: 'pull_test.bin',
      size: pullBuf.length,
      mime: 'application/octet-stream',
      targetDeviceId: engA.identity.deviceId,
      ts: Date.now()
    });
    const wsToA = engB.wsByPeer.get(engA.identity.deviceId);
    engB._sendWs(wsToA, 'pull-offer', {
      transferId,
      name: 'pull_test.bin',
      size: pullBuf.length,
      senderName: 'Test-Phone'
    });

    const pulledItem = await pullCompleteOnA;
    const pulledActualHash = crypto.createHash('sha256').update(fs.readFileSync(pulledItem.filePath)).digest('hex');
    assert.strictEqual(pulledActualHash, pullHash);
    console.log('✓ Reverse pull-offer transfer verified');
  } finally {
    await engA.stop();
    await engB.stop();
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
  console.log('ALL PROTOCOL TESTS PASSED!');
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
