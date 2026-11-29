import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

if (process.argv.length !== 3) throw new Error('Usage: node tests/desktop-cdp.mjs /path/to/chrome');

const fixture = path => readFile(new URL(`fixtures/${path}`, import.meta.url), 'utf8');
const firstPage = await fixture('first.html');
const worlds = new Map(await Promise.all(['a', 'b'].map(async id => [
  `cem-fixture-${id}`, await fixture(`extension-${id}/content.js`),
])));
const binding = 'cemFixtureBinding';
const probePayload = 'cem-check-only';
const profile = await mkdtemp(join(tmpdir(), 'cem-cdp-'));
const pending = new Map();
const sessions = new Map();
const setupFailures = [];
const accepted = [];
const rejected = [];
const network = { requests: new Set(), responses: new Set(), paused: new Set() };
let browser, browserExited, ws, sequence = 0, root, crossOriginRoot;

const server = createServer((req, res) => {
  if (req.url === '/fetch-fixture') {
    res.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }).end('local-only');
    return;
  }
  if (!['/main', '/same', '/cross', '/popup'].includes(req.url)) {
    res.writeHead(404).end();
    return;
  }
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(firstPage + (req.url === '/main' ?
    `<iframe id="same" src="/same"></iframe><iframe src="${root.replace('127.0.0.1', 'localhost')}/cross"></iframe>` : ''));
});

async function waitFor(label, read, timeout = 12000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (setupFailures.length) throw new AggregateError(setupFailures, 'CDP target setup failed');
    const value = await read();
    if (value !== undefined) return value;
    await delay(50);
  }
  throw new Error(`Timed out: ${label}`);
}

function send(method, params = {}, sessionId) {
  const id = ++sequence;
  return new Promise((resolve, reject) => {
    const timeout = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`CDP timeout: ${method}`));
    }, 5000);
    pending.set(id, (error, result) => {
      clearTimeout(timeout);
      if (error) reject(new Error(`${method}: ${error.message}`));
      else resolve(result);
    });
    try {
      ws.send(JSON.stringify({ id, method, params, sessionId }));
    } catch (error) {
      pending.get(id)(error);
      pending.delete(id);
    }
  });
}

const autoAttach = sessionId => send('Target.setAutoAttach', {
  autoAttach: true,
  waitForDebuggerOnStart: true,
  flatten: true,
  filter: [{ type: 'page' }, { type: 'iframe' }],
}, sessionId);

async function setup({ sessionId, targetInfo, waitingForDebugger }) {
  const state = { targetInfo, waitingForDebugger, ready: false, contexts: new Map() };
  sessions.set(sessionId, state);
  try {
    await autoAttach(sessionId);
    await send('Page.enable', {}, sessionId);
    await send('Runtime.enable', {}, sessionId);
    for (const [worldName, fixtureSource] of worlds) {
      await send('Runtime.addBinding', { name: binding, executionContextName: worldName }, sessionId);
      await send('Page.addScriptToEvaluateOnNewDocument', {
        worldName,
        source: `${fixtureSource}\nif (typeof globalThis.${binding} === 'function') globalThis.${binding}(${JSON.stringify(probePayload)});`,
      }, sessionId);
    }
    if (waitingForDebugger) await send('Runtime.runIfWaitingForDebugger', {}, sessionId);
    state.ready = true;
  } catch (error) {
    setupFailures.push(error);
  }
}

function message(raw) {
  const { id, error, result, method, params, sessionId } = JSON.parse(raw.data);
  if (id) {
    pending.get(id)?.(error, result);
    pending.delete(id);
    return;
  }
  const state = sessions.get(sessionId);
  switch (method) {
    case 'Target.attachedToTarget': void setup(params); break;
    case 'Target.detachedFromTarget': sessions.delete(params.sessionId); break;
    case 'Runtime.executionContextCreated': state?.contexts.set(params.context.id, params.context); break;
    case 'Runtime.executionContextDestroyed': state?.contexts.delete(params.executionContextId); break;
    case 'Runtime.executionContextsCleared': state?.contexts.clear(); break;
    case 'Network.requestWillBeSent':
      if (params.request.url === `${root}/fetch-fixture`) network.requests.add(params.requestId);
      break;
    case 'Network.responseReceived':
      if (params.response.url === `${root}/fetch-fixture` && params.response.status === 200) network.responses.add(params.requestId);
      break;
    case 'Fetch.requestPaused':
      if (params.request.url === `${root}/fetch-fixture` && params.networkId) network.paused.add(params.networkId);
      void send('Fetch.continueRequest', { requestId: params.requestId }, sessionId).catch(error => setupFailures.push(error));
      break;
    case 'Runtime.bindingCalled': {
      const context = state?.contexts.get(params.executionContextId);
      // Lab-only observations: identity is taken from trusted session events, not the JS payload.
      // This command never grants capabilities or forwards RPC to an Android module.
      if (params.name === binding && params.payload === probePayload && worlds.has(context?.name) &&
          context.auxData?.type === 'isolated' && context.auxData?.frameId && context.uniqueId) {
        accepted.push({ sessionId, contextUniqueId: context.uniqueId });
      } else {
        rejected.push({ sessionId, contextId: params.executionContextId });
      }
      break;
    }
  }
}

async function evaluation(sessionId, expression, userGesture = false) {
  const { result, exceptionDetails } = await send('Runtime.evaluate', {
    expression, returnByValue: true, userGesture,
  }, sessionId);
  if (exceptionDetails) throw new Error(`Fixture JS: ${exceptionDetails.text}`);
  return result.value;
}

async function assertCurrentBindings(label, sessionId) {
  const { frameTree } = await send('Page.getFrameTree', {}, sessionId);
  const frameId = frameTree.frame.id;
  await waitFor(`${label} bindings in current document`, () => {
    const observed = new Set([...sessions.get(sessionId).contexts.values()]
      .filter(ctx => ctx.auxData?.frameId === frameId && accepted.some(event =>
        event.sessionId === sessionId && event.contextUniqueId === ctx.uniqueId))
      .map(ctx => ctx.name));
    if (observed.size === worlds.size && [...worlds.keys()].every(name => observed.has(name))) return true;
  });
}

function contextSnapshot(state) {
  return [...state.contexts.values()].map(({ id, name, uniqueId, origin, auxData }) => ({
    id, name, uniqueId, origin, type: auxData?.type, frameId: auxData?.frameId,
  }));
}

function assertFirst(label, state) {
  const { documentId, ...observed } = state;
  assert.ok(documentId, `${label}: no document ID`);
  assert.deepEqual(observed, { a: 'ready', b: 'ready', aVisible: false, bVisible: false, bindingVisible: false }, label);
  return documentId;
}

try {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  root = `http://127.0.0.1:${server.address().port}`;
  crossOriginRoot = root.replace('127.0.0.1', 'localhost');
  browser = spawn(process.argv[2], [
    '--headless=new', `--user-data-dir=${profile}`, '--remote-debugging-port=0',
    '--remote-debugging-address=127.0.0.1', '--no-first-run', '--no-default-browser-check',
    '--disable-background-networking', '--no-proxy-server', '--site-per-process', 'about:blank',
  ], { stdio: ['ignore', 'ignore', 'ignore'], windowsHide: true });
  browserExited = new Promise(resolve => {
    browser.once('error', error => { setupFailures.push(error); resolve(); });
    browser.once('exit', (code, signal) => {
      if (!ws) setupFailures.push(new Error(`Chrome exited before connection: ${code ?? signal}`));
      resolve();
    });
  });
  const [port, path] = await waitFor('Chrome DevToolsActivePort', async () => {
    const text = await readFile(join(profile, 'DevToolsActivePort'), 'utf8').catch(error => {
      if (error.code !== 'ENOENT') throw error;
      return '';
    });
    const [candidatePort, candidatePath] = text.trim().split(/\r?\n/);
    if (/^\d+$/.test(candidatePort) && /^\/devtools\/browser\/[\da-f-]+$/i.test(candidatePath)) {
      return [candidatePort, candidatePath];
    }
  });
  ws = new WebSocket(`ws://127.0.0.1:${port}${path}`);
  await Promise.race([
    once(ws, 'open'), delay(5000, undefined, { ref: false }).then(() => { throw new Error('DevTools socket did not open'); }),
  ]);
  ws.addEventListener('message', message);
  const version = await send('Browser.getVersion');
  await autoAttach();
  const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
  const readySession = (label, predicate) => waitFor(label, () => [...sessions].find(([, state]) => state.ready && predicate(state.targetInfo)));
  const [main] = await readySession('main target', info => info.targetId === targetId);
  const { errorText } = await send('Page.navigate', { url: `${root}/main` }, main);
  assert.ok(!errorText, errorText);
  const mainFirst = () => evaluation(main, 'window.__cemFirst');
  const original = assertFirst('top document', await waitFor('top document', mainFirst));
  assertFirst('same-site frame', await waitFor('same-site frame', () => evaluation(main, 'document.querySelector("#same")?.contentWindow.__cemFirst')));
  const [cross, crossState] = await readySession('cross-site OOPIF', info => info.type === 'iframe');
  assert.ok(crossState.waitingForDebugger, 'Expected OOPIF attached before resume');
  assertFirst('cross-site OOPIF', await waitFor('cross-site frame', () => evaluation(cross, 'window.__cemFirst')));
  await assertCurrentBindings('main initial', main);
  await assertCurrentBindings('cross-site OOPIF', cross);

  await send('Page.reload', {}, main);
  assertFirst('refreshed document', await waitFor('new top document', async () => {
    const state = await mainFirst();
    if (state && state.documentId !== original) return state;
  }));

  await evaluation(main, `void window.open(${JSON.stringify(`${root}/popup`)})`, true);
  const [popup, popupState] = await readySession('popup target', info => info.openerId === targetId);
  assert.ok(popupState.waitingForDebugger, 'Expected popup attached before resume');
  const popupInitialContexts = contextSnapshot(popupState);
  const popupInitialDefaultOrigin = popupInitialContexts.find(context => context.type === 'default')?.origin;
  const directPopup = await waitFor('popup document', () => evaluation(popup, 'window.__cemFirst'));
  assert.ok(!directPopup.aVisible && !directPopup.bVisible && !directPopup.bindingVisible);
  const popupDirectFirstScriptPassed = directPopup.a === 'ready' && directPopup.b === 'ready';
  const popupAfterFirstContexts = contextSnapshot(popupState);
  const popupContextsRecreated = popupAfterFirstContexts.some(context =>
    !popupInitialContexts.some(initial => initial.uniqueId === context.uniqueId));
  // Observe the direct popup separately: waitingForDebugger does not prove its first script was covered.
  await send('Page.reload', {}, popup);
  assertFirst('popup reload', await waitFor('reloaded popup', async () => {
    const state = await evaluation(popup, 'window.__cemFirst');
    if (state && state.documentId !== directPopup.documentId) return state;
  }));
  await assertCurrentBindings('main reloaded', main);
  await assertCurrentBindings('popup reloaded', popup);

  // Control: the same direct window.open path with an origin the initial empty
  // document cannot access. Blink should not reuse the initial window here.
  await evaluation(main, `void window.open(${JSON.stringify(`${crossOriginRoot}/cross`)})`, true);
  const [crossPopup, crossPopupState] = await readySession('cross-origin popup target', info =>
    info.openerId === targetId && info.targetId !== popupState.targetInfo.targetId);
  assert.ok(crossPopupState.waitingForDebugger, 'Expected cross-origin popup attached before resume');
  const crossPopupInitialContexts = contextSnapshot(crossPopupState);
  const crossPopupInitialDefaultOrigin = crossPopupInitialContexts.find(context => context.type === 'default')?.origin;
  const crossDirectPopup = await waitFor('cross-origin popup document', () => evaluation(crossPopup, 'window.__cemFirst'));
  const crossPopupDirectFirstScriptPassed = crossDirectPopup.a === 'ready' && crossDirectPopup.b === 'ready';
  assertFirst('cross-origin direct popup', crossDirectPopup);
  const crossPopupAfterFirstContexts = contextSnapshot(crossPopupState);
  const crossPopupContextsRecreated = crossPopupAfterFirstContexts.some(context =>
    !crossPopupInitialContexts.some(initial => initial.uniqueId === context.uniqueId));

  const { frameTree } = await send('Page.getFrameTree', {}, main);
  const frameId = frameTree.frame.id;
  const topContexts = [...sessions.get(main).contexts.values()].filter(context => context.auxData?.frameId === frameId);
  for (const [world, expected] of [['cem-fixture-a', ['boolean', 'undefined']], ['cem-fixture-b', ['undefined', 'boolean']]]) {
    const contextId = topContexts.find(context => context.name === world)?.id;
    assert.ok(contextId, `Missing context for ${world}`);
    const { result, exceptionDetails } = await send('Runtime.evaluate', {
      expression: '[typeof cemOnlyA, typeof cemOnlyB]', returnByValue: true, contextId,
    }, main);
    assert.ok(!exceptionDetails);
    assert.deepEqual(result.value, expected, `isolation after both scripts ran: ${world}`);
  }
  const late = await send('Page.createIsolatedWorld', { frameId, worldName: 'cem-late-world' }, main);
  assert.ok(late.executionContextId, 'explicit world creation failed');

  // Negative control: after checking normal visibility, place the same binding in this lab's
  // page context and replay the exact test payload. The context check must reject it.
  const defaultContextId = topContexts.find(context => context.auxData.isDefault)?.id;
  assert.ok(defaultContextId);
  await send('Runtime.addBinding', { name: binding, executionContextId: defaultContextId }, main);
  await evaluation(main, `${binding}(${JSON.stringify(probePayload)})`);
  await waitFor('untrusted binding rejected', () => rejected.find(event => event.sessionId === main && event.contextId === defaultContextId));

  const localURL = `${root}/fetch-fixture`;
  await send('Network.enable', {}, main);
  await send('Fetch.enable', { patterns: [{ urlPattern: localURL, requestStage: 'Request' }] }, main);
  try {
    const { result, exceptionDetails } = await send('Runtime.evaluate', {
      expression: `fetch(${JSON.stringify(localURL)}).then(r => r.text())`, returnByValue: true, awaitPromise: true,
    }, main);
    assert.ok(!exceptionDetails);
    assert.equal(result.value, 'local-only');
    await waitFor('correlated loopback Fetch/Network events', () => [...network.paused].find(id => network.requests.has(id) && network.responses.has(id)));
  } finally {
    await send('Fetch.disable', {}, main);
    await send('Network.disable', {}, main);
  }
  console.log(JSON.stringify({
    browser: version.product, protocol: version.protocolVersion, platform: process.platform,
    passed: [
      'first script: top, same-site frame, OOPIF, reload, popup reload',
      'two isolated globals',
      'explicit late world creation',
      'scoped bindings hidden from page and untrusted event rejected',
      'loopback Fetch pause/continue correlated with Network request and response',
      'cross-origin direct popup first script (control)',
    ],
    directPopup: {
      passed: popupDirectFirstScriptPassed,
      waitingForDebugger: popupState.waitingForDebugger,
      targetUrlAtAttach: popupState.targetInfo.url,
      initialDefaultContextOrigin: popupInitialDefaultOrigin,
      initialContexts: popupInitialContexts,
      afterFirstScriptContexts: popupAfterFirstContexts,
      contextsRecreated: popupContextsRecreated,
      a: directPopup.a, b: directPopup.b,
    },
    crossOriginPopup: {
      passed: crossPopupDirectFirstScriptPassed,
      waitingForDebugger: crossPopupState.waitingForDebugger,
      targetUrlAtAttach: crossPopupState.targetInfo.url,
      initialDefaultContextOrigin: crossPopupInitialDefaultOrigin,
      contextsRecreated: crossPopupContextsRecreated,
      a: crossDirectPopup.a, b: crossDirectPopup.b,
    },
    acceptedBindingEvents: accepted.length, rejectedBindingEvents: rejected.length,
  }, null, 2));
} finally {
  if (ws?.readyState === WebSocket.OPEN) await send('Browser.close').catch(() => {});
  ws?.close();
  if (browserExited) {
    const exited = await Promise.race([browserExited.then(() => true), delay(3000).then(() => false)]);
    if (!exited) browser.kill();
    await Promise.race([browserExited, delay(2000)]);
  }
  server.closeAllConnections();
  await new Promise(resolve => server.close(resolve));
  await rm(profile, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}
