// Desktop-only positive control: Chrome itself installs a fixed unpacked MV3 fixture.
// No user profile, debugger TCP listener, injected page scripts, or Android target is used.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { loadUnpackedMethod, probeExtensionEntry } from './chrome-extension-entry.mjs';

if (process.argv.length !== 3) throw new Error('Usage: node tests/desktop-native-extension.mjs <desktop-chrome-executable>');
const fixture = fileURLToPath(new URL('./fixtures/native-storage/', import.meta.url));
const profile = await mkdtemp(join(tmpdir(), 'cem-native-smoke-'));
const server = createServer((req, res) => {
  if (req.method !== 'GET' || !/^\/fixture\?round=[123]$/.test(req.url)) return res.writeHead(404).end();
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end('<!doctype html><meta charset="utf-8"><title>Native storage fixture</title>' +
    '<h1>Native storage fixture</h1><output id="native-storage-status">No extension result</output>');
});

const pending = new Map();
let child, exited, input, stage = 'launch', seq = 0, buffered = '', failure;
let fixtureSession, fixtureId, sawIsolatedContext = false, sawExtensionException = false;

function failPending(error) {
  for (const callback of pending.values()) callback(error);
  pending.clear();
}

function receive(chunk) {
  buffered += chunk;
  if (buffered.length > 2 * 1024 * 1024) return failPending(new Error('Oversized local Chrome protocol message'));
  let end;
  while ((end = buffered.indexOf('\0')) >= 0) {
    const line = buffered.slice(0, end);
    buffered = buffered.slice(end + 1);
    if (!line) continue;
    const msg = JSON.parse(line);
    const callback = pending.get(msg.id);
    if (callback) callback(msg.error && Object.assign(new Error(msg.error.message), { cdpCode: msg.error.code }), msg.result);
    if (!fixtureId || msg.sessionId !== fixtureSession) continue;
    if (msg.method === 'Runtime.executionContextCreated') {
      const { context } = msg.params;
      if (context.auxData?.type === 'isolated' && (context.name === 'CEM Native Storage Smoke' ||
          context.origin === `chrome-extension://${fixtureId}`)) sawIsolatedContext = true;
    }
    if (msg.method === 'Runtime.exceptionThrown' &&
        msg.params.exceptionDetails.url?.startsWith(`chrome-extension://${fixtureId}/`)) sawExtensionException = true;
  }
}

function send(method, params = {}, sessionId) {
  return new Promise((resolve, reject) => {
    const id = ++seq;
    const timer = setTimeout(() => finish(new Error(`${method} timed out`)), 6000);
    function finish(error, result) {
      clearTimeout(timer);
      pending.delete(id);
      if (error) reject(Object.assign(new Error(`${method}: ${error.message}`), { cdpCode: error.cdpCode }));
      else resolve(result);
    }
    pending.set(id, finish);
    input.write(`${JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) })}\0`, error => {
      if (error) finish(error);
    });
  });
}

try {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const origin = `http://127.0.0.1:${server.address().port}`;
  child = spawn(process.argv[2], [
    `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check',
    '--headless=new', '--disable-background-networking',
    '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank',
  ], { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'], windowsHide: true });
  exited = new Promise(resolve => {
    child.once('error', error => { failPending(error); resolve(); });
    child.once('exit', () => { failPending(new Error('Chrome exited')); resolve(); });
  });
  input = child.stdio[3];
  input.on('error', failPending);
  child.stdio[4].setEncoding('utf8').on('error', failPending).on('data', chunk => {
    try { receive(chunk); } catch (error) { failPending(error); }
  });
  const version = await send('Browser.getVersion');
  assert.match(version.product, /^(?:HeadlessChrome|Chrome)\/\d+\./);
  const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
  assert.ok(sessionId);
  fixtureSession = sessionId;
  await send('Runtime.enable', {}, sessionId);

  async function readFixture(round, expectedVisits, expectedId) {
    const url = `${origin}/fixture?round=${round}`;
    sawIsolatedContext = false;
    sawExtensionException = false;
    const navigation = await send('Page.navigate', { url }, sessionId);
    assert.ok(navigation.loaderId && navigation.frameId && !navigation.errorText, 'fixture failed to navigate');
    const deadline = Date.now() + 8000;
    let lastPhase = 'no-complete-document';
    while (Date.now() < deadline) {
      const { frameTree } = await send('Page.getFrameTree', {}, sessionId);
      if (frameTree.frame.id === navigation.frameId && frameTree.frame.loaderId === navigation.loaderId) {
        const { result, exceptionDetails } = await send('Runtime.evaluate', {
          expression: `location.href === ${JSON.stringify(url)} && document.readyState === 'complete' ?
            [document.documentElement.getAttribute('data-cem-storage-phase'),
             document.documentElement.getAttribute('data-cem-visits'),
             document.documentElement.getAttribute('data-cem-storage-id'),
             document.getElementById('native-storage-status')?.textContent] : null`,
          returnByValue: true,
        }, sessionId);
        assert.ok(!exceptionDetails, 'reading fixture result failed');
        if (Array.isArray(result.value)) {
          const [phase, visits, id, status] = result.value;
          lastPhase = phase ?? 'script-not-observed';
          if (expectedId === null) {
            assert.deepEqual(result.value, [null, null, null, 'No extension result']);
            return;
          }
          if (phase?.startsWith('failed:')) break;
          if (phase === 'done') {
            assert.deepEqual([visits, id, status], [expectedVisits, expectedId, `Native chrome.storage visits: ${expectedVisits}`]);
            return;
          }
        }
      }
      await delay(40);
    }
    throw new Error(`Round ${round}: ${lastPhase}; isolated context=${sawIsolatedContext}; extension exception=${sawExtensionException}`);
  }

  stage = 'uninstalled-negative-control';
  await readFixture(1, null, null);
  stage = 'native-Chrome-entry-control';
  const extensionEntry = await probeExtensionEntry(send);
  assert.equal(extensionEntry.dispatch, 'parameter-validation-reached');
  stage = 'native-Chrome-install';
  const { id } = await send(loadUnpackedMethod, { path: fixture });
  assert.match(id, /^[a-p]{32}$/);
  fixtureId = id;
  stage = 'Chrome-storage-round-trip';
  await readFixture(2, '1', id);
  await readFixture(3, '2', id);
  console.log(JSON.stringify({
    result: 'pass', browser: version.product, scope: 'desktop-temporary-profile',
    extensionEntry, nativeExtensionInstalled: true, nativeStorageAndCallbackWorked: true, visits: [1, 2],
    usedCemRuntime: false, testedAndroid: false,
  }, null, 2));
} catch (error) {
  failure = error;
  console.error(`Desktop native fixture failed at ${stage}: ${error.message}`);
} finally {
  if (child && child.exitCode === null && !child.killed) {
    await send('Browser.close').catch(() => {});
    await Promise.race([exited, delay(3000)]);
    if (child.exitCode === null && child.signalCode === null) child.kill();
    await Promise.race([exited, delay(3000)]);
  }
  if (server.listening) {
    const closed = once(server, 'close');
    server.close();
    server.closeAllConnections();
    await closed;
  }
  await rm(profile, { recursive: true, force: true, maxRetries: 4, retryDelay: 100 });
}
if (failure) process.exitCode = 1;
