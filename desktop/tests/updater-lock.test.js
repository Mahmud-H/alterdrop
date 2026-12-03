const assert = require('assert');
const fs = require('fs');
const path = require('path');
const os = require('os');
const { spawn } = require('child_process');
const { DesktopUpdater } = require('../src/updater');

async function testLockedReplacement() {
  console.log('Testing Windows self-updater against exclusive OS file lock...');
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'alterdrop-updtest-'));
  const targetExe = path.join(tmp, 'AlterDrop.exe');
  const newExe = path.join(tmp, 'AlterDrop-update.exe');
  const psFile = path.join(tmp, 'apply.ps1');

  fs.writeFileSync(targetExe, 'OLD_EXE_V1');
  fs.writeFileSync(newExe, 'NEW_EXE_V1_1_1_PAYLOAD');

  const updater = new DesktopUpdater(tmp, newExe);
  const script = updater.buildApplyScript(newExe, targetExe, 0, false);
  fs.writeFileSync(psFile, script, 'utf8');

  // Spawn a locker PowerShell process that holds FileShare.None lock on targetExe for 1.8 seconds
  const lockerCmd = [
    `$fs = [System.IO.File]::Open('${targetExe.replace(/'/g, "''")}', 'Open', 'ReadWrite', 'None')`,
    `Start-Sleep -Milliseconds 1800`,
    `$fs.Close()`,
    `$fs.Dispose()`
  ].join('; ');
  const locker = spawn('powershell.exe', ['-NoProfile', '-Command', lockerCmd], { stdio: 'ignore' });
  const lockerDone = new Promise((resolve) => locker.on('close', resolve));

  // Small delay so locker acquires handle first
  await new Promise((r) => setTimeout(r, 250));

  const applier = spawn('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', psFile], {
    stdio: ['ignore', 'pipe', 'pipe']
  });

  let stderr = '';
  applier.stderr.on('data', (d) => (stderr += d.toString()));

  const exitCode = await new Promise((resolve) => applier.on('close', resolve));
  await lockerDone;

  try {
    assert.strictEqual(exitCode, 0, `Updater script failed: ${stderr}`);
    assert.strictEqual(fs.readFileSync(targetExe, 'utf8'), 'NEW_EXE_V1_1_1_PAYLOAD');
    assert.strictEqual(fs.existsSync(newExe), false, 'Temp update source should be cleaned up');
    console.log('✓ Windows self-updater waited for 1.8s file lock release and cleanly replaced target EXE!');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

testLockedReplacement().catch((err) => {
  console.error(err);
  process.exit(1);
});
