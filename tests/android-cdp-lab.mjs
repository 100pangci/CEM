// Android CDP transport lab: official ADB forward -> Chrome DevTools browser socket.
//
// Safety contract (keep if extending this file):
// * Never call /json/list, /json/new, Target.getTargets or browser-level setAutoAttach.
//   Those would expose the daily profile's tab URLs, which this lab must not read.
// * Only create and attach to a target inside a fresh disposable browser context
//   (off-the-record). Fail closed if the context cannot be created; never fall back
//   to the default profile.
// * Reserve ports with `tcp:0` and remove only the exact ports ADB assigned to us.
//   Never use --remove-all and never touch forwards/reverses this process did not create.
// * Browser metadata GETs use only fixed loopback paths with redirects disabled.
//   The advertised WebSocket must be ws://127.0.0.1:<same port>/devtools/browser[/<guid>].
// * Consume Runtime events only from the fixture target's flattened session.
// * Do not restart, force-stop, root, hook or change Chrome settings/data.
//
// Usage: node tests/android-cdp-lab.mjs <serial> [--multi-world | --browser-entry | --request-fixture | --extension-webui | --extension-entry]
//   --multi-world also validates two isolated worlds, a MAIN-world replay
//   negative control and old-context invalidation across reload and navigation.
//   --browser-entry checks the existing browser endpoint with /json/version and
//   Browser.getVersion. It does not enumerate, attach to, create or navigate any page.
//   --request-fixture verifies an exact loopback request in the disposable target
//   using CDP Fetch. It is transport evidence only; it does not run CEM DNR.
//   --extension-webui visits only fixed browser-internal pages in a disposable
//   context, without starting a server, reading extension lists or changing flags.
//   --extension-entry tests CDP dispatch without the required installation path.
//   It is browser-socket only; no target operations, installation or extension list.

import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { createServer, get as httpGet } from 'node:http';
import { once } from 'node:events';
import { loadUnpackedMethod, probeExtensionEntry, unknownControlMethod } from './chrome-extension-entry.mjs';

const args = process.argv.slice(2);
const positional = args.filter(arg => !arg.startsWith('--'));
const options = args.filter(arg => arg.startsWith('--'));
const SERIAL = positional[0];
const MODES = ['--multi-world', '--browser-entry', '--request-fixture', '--extension-webui', '--extension-entry'];
if (positional.length !== 1 || !SERIAL || options.length > 1 ||
    options.some(arg => !MODES.includes(arg)) || !/^[\w.:[\]-]+$/.test(SERIAL)) {
  throw new Error(`Usage: node tests/android-cdp-lab.mjs <serial> [${MODES.join(' | ')}]`);
}
const MULTI_WORLD = options.includes('--multi-world');
const BROWSER_ENTRY = options.includes('--browser-entry');
const REQUEST_FIXTURE = options.includes('--request-fixture');
const EXTENSION_WEBUI = options.includes('--extension-webui');
const EXTENSION_ENTRY = options.includes('--extension-entry');
const EMPTY_PARAMS = Object.freeze({});

const BINDING = 'cemFixtureBinding';
const BINDING_PREFIX = 'cem-check-only';
const TIMEOUT = 8000;
const ADB_TIMEOUT = 15000;
const LETTERS = MULTI_WORLD ? ['a', 'b'] : ['a'];
const ALL_LETTERS = ['a', 'b'];
const WORLDS = new Map(LETTERS.map(letter => [`cem-lab-${letter}`, letter]));

const sleep = ms => new Promise(resolve => {
  const timer = setTimeout(resolve, ms);
  timer.unref?.();
});
const withTimeout = (promise, label, ms = TIMEOUT) => Promise.race([
  promise,
  sleep(ms).then(() => { throw new Error(`Timed out: ${label}`); }),
]);

function adb(...parts) {
  try {
    return execFileSync('adb', ['-s', SERIAL, ...parts], {
      encoding: 'utf8', timeout: ADB_TIMEOUT, stdio: ['ignore', 'pipe', 'pipe'],
    }).replace(/\r/g, '');
  } catch (error) {
    // Keep the owned port for recovery, but never report the serial or raw ADB stderr.
    const operation = parts[1] === '--remove' ? parts.join(' ')
      : parts[0] === 'shell' ? `shell ${parts[1]}` : parts[0];
    const outcome = Number.isInteger(error.status) ? `exit ${error.status}` : error.code ?? 'unknown error';
    throw new Error(`ADB ${operation} failed (${outcome})`);
  }
}

function assignedPort(output, label) {  const lines = output.trim().split(/\r?\n/).filter(Boolean);
  if (lines.length !== 1 || !/^\d{1,5}$/.test(lines[0])) {
    throw new Error(`${label} did not report exactly one numeric port: ${JSON.stringify(output.trim())}`);
  }
  const port = Number(lines[0]);
  if (port < 1 || port > 65535) throw new Error(`${label} reported an invalid port: ${port}`);
  return port;
}

// tcp:0 lets ADB pick a free port and print it; we only ever remove that exact port.
function reserveReverse(hostPort) {
  return assignedPort(
    adb('reverse', '--no-rebind', 'tcp:0', `tcp:${hostPort}`), 'adb reverse tcp:0');
}

function reserveForward() {
  return assignedPort(
    adb('forward', '--no-rebind', 'tcp:0', 'localabstract:chrome_devtools_remote'),
    'adb forward tcp:0');
}

// Direct TCP to 127.0.0.1, no proxy, no redirect following, bounded body.
function getLoopbackJson(port, path) {
  if (path !== '/json/version') throw new Error('Unsupported DevTools metadata request');
  const maxBytes = 65536;
  return new Promise((resolve, reject) => {
    const request = httpGet({
      host: '127.0.0.1', port, path, agent: false,
      headers: { Accept: 'application/json', Connection: 'close' },
    }, response => {
      if (response.statusCode !== 200) {
        response.resume();
        reject(new Error(`HTTP ${response.statusCode}`));
        return;
      }
      if (!/^application\/json\b/i.test(response.headers['content-type'] ?? '')) {
        response.resume();
        reject(new Error('response is not JSON'));
        return;
      }
      const chunks = [];
      let size = 0;
      response.on('data', chunk => {
        size += chunk.length;
        if (size > maxBytes) {
          response.destroy(new Error('response too large'));
          return;
        }
        chunks.push(chunk);
      });
      response.on('error', reject);
      response.on('end', () => {
        try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))); } catch (error) { reject(error); }
      });
    });
    request.setTimeout(TIMEOUT, () => request.destroy(new Error('request timeout')));
    request.on('error', reject);
  });
}

// Fixture page. The first inline script records what the isolated world did before it ran.
// At document_start documentElement can still be null, so the isolated world sets an
// attribute from a synchronous listener during the page's own first event dispatch.
const PAGE = `<!doctype html><meta charset="utf-8"><title>CEM Android CDP lab</title>
<script>
  document.dispatchEvent(new Event('cem:first-script'));
  window.__cemFirst = Object.freeze({
    a: document.documentElement.getAttribute('data-cem-a'),
    b: document.documentElement.getAttribute('data-cem-b'),
    aVisible: typeof window.cemOnlyA !== 'undefined',
    bVisible: typeof window.cemOnlyB !== 'undefined',
    bindingVisible: typeof window.${BINDING} !== 'undefined',
    documentId: crypto.randomUUID(),
  });
</script><h1>CEM Android CDP lab</h1>`;

function injectedFor(letter) {
  return `
  window.cemOnly${letter.toUpperCase()} = true;
  if (typeof window.${BINDING} === 'function') window.${BINDING}(${JSON.stringify(`${BINDING_PREFIX}:${letter}`)});
  document.addEventListener('cem:first-script', () => {
    document.documentElement.setAttribute('data-cem-${letter}', 'ready');
  }, { once: true });
`;
}

const requests = Object.fromEntries(LETTERS.map(letter => [letter, 0]));
const requestStages = ['baseline', 'blocked', 'restored'];
const requestPath = REQUEST_FIXTURE ? `/cem-request-${randomBytes(16).toString('hex')}` : null;
const arrivals = Object.fromEntries(requestStages.map(name => [name, { page: 0, candidate: 0, control: 0 }]));
let expectedPause;
let unexpectedPause = false;
function serveRequestFixture(req, res) {
  for (const stage of requestStages) {
    const root = `${requestPath}/${stage}`;
    if (req.method !== 'GET' || ![root, `${root}/candidate`, `${root}/control`].includes(req.url)) continue;
    const kind = req.url === root ? 'page' : req.url.slice(root.length + 1);
    arrivals[stage][kind]++;
    if (kind !== 'page') return res.writeHead(204, { 'Cache-Control': 'no-store' }).end();
    return res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' }).end(`
      <!doctype html><meta charset=utf-8><title>CEM loopback request fixture</title><body>
      <script>
      const paths = ${JSON.stringify([`${root}/candidate`, `${root}/control`])};
      const result = response => response.status === 'fulfilled' ? (response.value.ok ? 'ok' : 'http-error')
        : response.reason instanceof TypeError ? 'network-error' : 'other-error';
      Promise.allSettled(paths.map(path => fetch(path, {cache:'no-store', signal:AbortSignal.timeout(6000)})))
        .then(responses => window.__cemRequestResult = {stage:${JSON.stringify(stage)}, results:responses.map(result)});
      </script>`);
  }
  return res.writeHead(404, { 'Cache-Control': 'no-store' }).end();
}
let fixturePort = 0;
let fixtureListening = false;
const server = createServer((req, res) => {
  if (REQUEST_FIXTURE) return serveRequestFixture(req, res);
  const letter = req.url?.startsWith('/') ? req.url.slice(1) : '';
  if (!LETTERS.includes(letter) || req.url !== `/${letter}`) {
    res.writeHead(404, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }).end('not found');
    return;
  }
  requests[letter]++;
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(PAGE);
});

let ws;
let localPort;
let devicePort;
let browserContextId;
let targetId;
let pageSessionId;
let sequence = 0;
let deviceProperties;
const pending = new Map();
const contexts = new Map(); // executionContextId -> context description (fixture session only)
const bindingEvents = [];

function send(method, params = EMPTY_PARAMS, sessionId) {
  if (BROWSER_ENTRY || EXTENSION_ENTRY) {
    const allowed = method === 'Browser.getVersion' ||
      (EXTENSION_ENTRY && (method === loadUnpackedMethod || method === unknownControlMethod));
    if (!allowed || sessionId !== undefined || params !== EMPTY_PARAMS) {
      throw new Error('Browser endpoint probes only allow fixed browser-socket commands without parameters');
    }
  }
  const id = ++sequence;
  return withTimeout(new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    ws.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }));
  }), `CDP ${method}`);
}

function onMessage(event) {
  const message = JSON.parse(event.data);
  if (message.id) {
    const call = pending.get(message.id);
    if (!call) return;
    pending.delete(message.id);
    if (message.error) {
      const detail = EXTENSION_ENTRY ? 'Browser endpoint rejected command'
        : `${message.error.message}${message.error.data ? `: ${message.error.data}` : ''}`;
      call.reject(Object.assign(new Error(detail), { cdpCode: message.error.code }));
    } else call.resolve(message.result);
    return;
  }
  // Events from any other target must not mutate lab state.
  if (!pageSessionId || message.sessionId !== pageSessionId) return;
  if (REQUEST_FIXTURE && message.method === 'Fetch.requestPaused') {
    if (expectedPause && !expectedPause.id && message.params.request?.url === expectedPause.url &&
        message.params.request.method === 'GET' && typeof message.params.requestId === 'string' &&
        message.params.responseStatusCode === undefined) {
      expectedPause.id = message.params.requestId;
    } else {
      unexpectedPause = true;
    }
    return;
  }
  if (message.method === 'Runtime.executionContextCreated') {
    contexts.set(message.params.context.id, message.params.context);
  } else if (message.method === 'Runtime.executionContextDestroyed') {
    contexts.delete(message.params.executionContextId);
  } else if (message.method === 'Runtime.executionContextsCleared') {
    contexts.clear();
  } else if (message.method === 'Runtime.bindingCalled' &&
             message.params.name === BINDING &&
             message.params.payload.startsWith(`${BINDING_PREFIX}:`)) {
    const context = contexts.get(message.params.executionContextId);
    bindingEvents.push({
      uniqueId: context?.uniqueId,
      contextId: message.params.executionContextId,
      payload: message.params.payload,
    });
  }
}

function acceptedBinding(event) {
  const context = contexts.get(event.contextId);
  const letter = context && WORLDS.get(context.name);
  return Boolean(letter && event.uniqueId && event.uniqueId === context.uniqueId) &&
    context.auxData?.type === 'isolated' && event.payload === `${BINDING_PREFIX}:${letter}`;
}

async function waitFor(label, read, timeout = TIMEOUT) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const value = await read();
    if (value !== undefined) return value;
    await sleep(50);
  }
  throw new Error(`Timed out: ${label}`);
}

async function evaluate(sessionId, expression, contextId) {
  const { result, exceptionDetails } = await send('Runtime.evaluate', {
    expression, returnByValue: true, ...(contextId ? { contextId } : {}),
  }, sessionId);
  if (exceptionDetails) throw new Error(`Fixture JS: ${exceptionDetails.text}`);
  return result.value;
}

async function currentFirst(sessionId) {
  // The context is torn down between navigations; a failed poll simply means "not yet".
  try { return await evaluate(sessionId, 'window.__cemFirst'); } catch { return undefined; }
}

function validateWebSocketUrl(raw) {
  if (typeof raw !== 'string') throw new Error('DevTools did not advertise a websocket URL');
  const url = new URL(raw); // throws on garbage
  if (url.protocol !== 'ws:' || url.hostname !== '127.0.0.1' ||
      Number(url.port) !== localPort || url.username || url.password ||
      url.search || url.hash) {
    throw new Error('DevTools advertised a non-strict-loopback websocket URL');
  }
  // Fixed browser endpoint, optionally with a per-browser GUID. No page targets.
  if (!/^\/devtools\/browser(?:\/[0-9a-f-]{8,})?$/i.test(url.pathname)) {
    throw new Error(`Unexpected DevTools websocket path: ${url.pathname}`);
  }
  return url;
}

async function cleanup() {
  const errors = [];
  const attempt = async (label, fn) => {
    try { await fn(); } catch (error) { errors.push(`${label}: ${String(error.message).split('\n')[0]}`); }
  };

  if (ws?.readyState === WebSocket.OPEN && browserContextId) {
    // disposeOnDetach is a second line of defence if either call fails.
    if (targetId) {
      await attempt('close target', () => withTimeout(send('Target.closeTarget', { targetId }), 'cleanup closeTarget', 3000));
    }
    await attempt('dispose context', () => withTimeout(
      send('Target.disposeBrowserContext', { browserContextId }), 'cleanup disposeBrowserContext', 3000));
  }
  await attempt('close websocket', async () => {
    if (!ws || ws.readyState === WebSocket.CLOSED) return;
    const closed = new Promise(resolve => {
      ws.addEventListener('close', resolve, { once: true });
      ws.addEventListener('error', resolve, { once: true });
    });
    ws.close();
    await withTimeout(closed, 'cleanup websocket close', 3000);
  });
  await attempt('remove forward', () => {
    // Only the exact port ADB assigned to this process.
    if (localPort) adb('forward', '--remove', `tcp:${localPort}`);
  });
  await attempt('remove reverse', () => {
    if (devicePort) adb('reverse', '--remove', `tcp:${devicePort}`);
  });
  await attempt('close fixture server', async () => {
    if (!fixtureListening) return;
    await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  });
  return errors;
}

async function openBrowserEndpoint() {
  localPort = reserveForward(); // recorded only after tcp:0 reported success
  let version;
  try {
    version = await withTimeout(getLoopbackJson(localPort, '/json/version'), 'DevTools /json/version');
  } catch (error) {
    throw new Error(`DevTools /json/version unavailable: ${error.message}`);
  }
  if (typeof version.Browser !== 'string') throw new Error('DevTools version payload is incomplete');
  const wsUrl = validateWebSocketUrl(version.webSocketDebuggerUrl);

  ws = new WebSocket(wsUrl.href);
  ws.addEventListener('error', () => {}); // keep late socket errors from becoming uncaught
  ws.addEventListener('message', onMessage);
  await withTimeout(new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve, { once: true });
    ws.addEventListener('error', () => reject(new Error('DevTools websocket failed to open')), { once: true });
  }), 'DevTools websocket open');

  const browserVersion = await send('Browser.getVersion');
  if (browserVersion.product !== version.Browser) throw new Error('DevTools version and WebSocket disagree');
  return { browserVersion, wsUrl };
}

async function runBrowserEntry() {
  const { browserVersion, wsUrl } = await openBrowserEndpoint();
  console.log(JSON.stringify({
    mode: 'browser-entry',
    device: { ...deviceProperties, chrome: browserVersion.product },
    browserSocketReachable: true,
    browserWebSocketUsesGuid: wsUrl.pathname !== '/devtools/browser',
    protocolVersion: browserVersion.protocolVersion,
    chromiumRevision: typeof browserVersion.revision === 'string' && /^@?[a-f0-9]{40}$/i.test(browserVersion.revision)
      ? browserVersion.revision.replace(/^@/, '').toLowerCase()
      : null,
    pageTargetsEnumeratedOrAttached: false,
    productionIdentityVerified: false,
  }, null, 2));
}

async function runExtensionEntry() {
  const { browserVersion } = await openBrowserEndpoint();
  const extensionEntry = await probeExtensionEntry(send);
  console.log(JSON.stringify({
    mode: 'extension-entry',
    device: { ...deviceProperties, chrome: browserVersion.product },
    browserSocketReachable: true,
    unknownMethodNegativeControl: true,
    extensionEntry,
    pageTargetsEnumeratedOrAttached: false,
    installationPathSent: false,
    nativeExtensionInstallationVerified: false,
  }, null, 2));
}

async function openDisposableTarget() {
  const policy = adb('shell', 'dumpsys', 'window', 'policy');
  if (!/^[ \t]*inputRestricted=false[ \t]*$/m.test(policy)) {
    throw new Error('Unable to verify device is unlocked; fixture target was not created');
  }
  if (!EXTENSION_WEBUI) {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    fixtureListening = true;
    fixturePort = server.address().port;
    devicePort = reserveReverse(fixturePort);
  }
  const { browserVersion, wsUrl } = await openBrowserEndpoint();
  const context = await send('Target.createBrowserContext', { disposeOnDetach: true });
  browserContextId = context.browserContextId;
  if (!browserContextId) throw new Error('Chrome refused an isolated browser context');
  const created = await send('Target.createTarget', {
    url: 'about:blank', browserContextId, newWindow: false,
  });
  if (!created.targetId) throw new Error('Chrome did not supply a fixture target ID');
  const { targetInfo } = await send('Target.getTargetInfo', { targetId: created.targetId });
  if (targetInfo?.targetId !== created.targetId || targetInfo?.type !== 'page' ||
      targetInfo.browserContextId !== browserContextId) {
    throw new Error('Chrome did not confirm ownership by the disposable context');
  }
  targetId = created.targetId;
  const attached = await send('Target.attachToTarget', { targetId, flatten: true });
  pageSessionId = attached.sessionId;
  if (!pageSessionId) throw new Error('Could not attach to the isolated fixture target');
  await send('Page.enable', {}, pageSessionId);
  return { browserVersion, wsUrl };
}

async function runExtensionWebUi() {
  const { browserVersion } = await openDisposableTarget();

  async function inspect(url, readFacts) {
    const navigation = await send('Page.navigate', { url }, pageSessionId);
    if (navigation.errorText) {
      return {
        status: 'navigation-error',
        error: /^net::ERR_[A-Z0-9_]+$/.test(navigation.errorText) ? navigation.errorText : null,
      };
    }
    if (!navigation.frameId || !navigation.loaderId) return { status: 'no-new-document' };
    return await waitFor('internal document commit', async () => {
      const { frameTree } = await send('Page.getFrameTree', {}, pageSessionId);
      const frame = frameTree?.frame;
      if (frame?.id !== navigation.frameId || frame.loaderId !== navigation.loaderId) return undefined;
      if (frame.url !== url || frame.unreachableUrl) return { status: 'different-document' };
      // No content, installed-extension lists, or metadata are read. Also check the URL
      // inside the context so a navigation between the two protocol calls yields nothing.
      const result = await evaluate(pageSessionId, `location.href === ${JSON.stringify(url)} &&
        document.readyState === 'complete' ? (${readFacts}) : null`);
      if (result === null) return undefined;
      return { status: 'committed', ...result };
    });
  }

  // Chrome's registry page renders disabled registrations as text rather than
  // links. Without a known entry, don't mistake a pending list for a negative.
  const control = await inspect('chrome://chrome-urls/', `(() => {
    const root = document.querySelector('chrome-urls-app')?.shadowRoot;
    const rows = [...(root?.querySelectorAll('li') ?? [])];
    const find = url => rows.find(row => {
      const text = row.textContent.trim();
      return text === url || text === url.slice(0, -1);
    });
    if (!find('chrome://chrome-urls/')) return { extensionRegistration: 'unobserved' };
    const entry = find('chrome://extensions/');
    const linked = entry?.querySelector('a[href="chrome://extensions/"], a[href="chrome://extensions"]');
    return { extensionRegistration: !entry ? 'not-listed' : linked ? 'linked' : 'plain-text' };
  })()`);
  if (control.status !== 'committed') {
    throw new Error(`Browser-internal navigation control did not commit: ${control.status}`);
  }
  const extensions = await inspect('chrome://extensions/', `{
    managerElement: Boolean(document.querySelector('extensions-manager')),
    developerPrivateMethod: typeof globalThis.chrome?.developerPrivate?.getExtensionsInfo === 'function'
  }`);
  console.log(JSON.stringify({
    mode: 'extension-webui',
    device: { ...deviceProperties, chrome: browserVersion.product },
    profileScope: 'disposable-off-the-record',
    control,
    extensions,
    regularProfileTested: false,
    extensionInstallationAttempted: false,
  }, null, 2));
}

async function runRequestFixture() {
  const { browserVersion } = await openDisposableTarget();
  const origin = `http://127.0.0.1:${devicePort}`;
  const roundMs = {};
  let explicitBlocks = 0;
  for (const stage of requestStages) {
    const started = performance.now();
    const url = `${origin}${requestPath}/${stage}`;
    const block = stage === 'blocked';
    if (block) {
      expectedPause = { url: `${url}/candidate`, id: null };
      await send('Fetch.enable', {
        patterns: [{ urlPattern: expectedPause.url, requestStage: 'Request' }],
      }, pageSessionId);
    }
    try {
      const navigation = await send('Page.navigate', { url }, pageSessionId);
      if (navigation.errorText || !navigation.loaderId) throw new Error(`Fixture navigation failed: ${stage}`);
      if (block) {
        const id = await waitFor('exact candidate request to pause', () => expectedPause.id ?? undefined);
        await send('Fetch.failRequest', { requestId: id, errorReason: 'BlockedByClient' }, pageSessionId);
        explicitBlocks++;
      }
      const outcome = await waitFor('fixture page request results', async () => {
        try {
          const value = await evaluate(pageSessionId, 'window.__cemRequestResult');
          return value?.stage === stage ? value.results : undefined;
        } catch { return undefined; }
      });
      if (outcome[0] !== (block ? 'network-error' : 'ok') || outcome[1] !== 'ok') {
        throw new Error(`Unexpected page outcomes: ${stage}`);
      }
    } finally {
      if (block && ws.readyState === WebSocket.OPEN) await send('Fetch.disable', {}, pageSessionId);
      expectedPause = undefined;
    }
    roundMs[stage] = Math.round(performance.now() - started);
  }
  const passed = !unexpectedPause && explicitBlocks === 1 && requestStages.every(stage =>
    arrivals[stage].page === 1 && arrivals[stage].control === 1 &&
    arrivals[stage].candidate === (stage === 'blocked' ? 0 : 1));
  console.log(JSON.stringify({
    mode: 'request-fixture', device: { ...deviceProperties, chrome: browserVersion.product },
    disposableTargetAttested: true, exactLoopbackRequestOnly: true, explicitBlocks, arrivals, roundMs,
    cemDnrUsed: false, productionNetworkVerified: false, result: passed ? 'pass' : 'fail',
  }, null, 2));
  if (!passed) process.exitCode = 1;
}

async function runFixture() {
  const { browserVersion, wsUrl } = await openDisposableTarget();
  await send('Runtime.enable', {}, pageSessionId);
  const scriptIdentifiers = [];
  for (const [world, letter] of WORLDS) {
    await send('Runtime.addBinding', { name: BINDING, executionContextName: world }, pageSessionId);
    const { identifier } = await send('Page.addScriptToEvaluateOnNewDocument', {
      worldName: world, source: injectedFor(letter),
    }, pageSessionId);
    scriptIdentifiers.push(identifier);
  }

  await send('Page.navigate', { url: `http://127.0.0.1:${devicePort}/a` }, pageSessionId);

  const first = await waitFor('first fixture document', async () => {
    const value = await currentFirst(pageSessionId);
    return value && requests.a >= 1 ? value : undefined;
  });
  const firstBindings = await waitFor('accepted isolated binding in each World', () => {
    const accepted = bindingEvents.filter(acceptedBinding);
    return LETTERS.every(letter => accepted.some(event => event.payload === `${BINDING_PREFIX}:${letter}`))
      ? accepted : undefined;
  }, 3000);
  // Snapshot before reload clears the per-document context table.
  const firstBindingContext = contexts.get(firstBindings[0].contextId);
  const firstWorldIdentities = new Set(firstBindings.map(event => event.uniqueId));

  for (const [world] of WORLDS) {
    await waitFor(`isolated world ${world}`, () =>
      [...contexts.values()].find(ctx => ctx.name === world));
  }
  const isolatedWorlds = {};
  for (const [world, letter] of WORLDS) {
    const contextDescription = [...contexts.values()].find(ctx => ctx.name === world);
    const values = await evaluate(pageSessionId,
      `[typeof cemOnlyA, typeof cemOnlyB, document.documentElement.getAttribute('data-cem-a'),
        document.documentElement.getAttribute('data-cem-b'), typeof ${BINDING}]`,
      contextDescription.id);
    isolatedWorlds[world] = {
      cemOnlyA: values[0], cemOnlyB: values[1], domA: values[2], domB: values[3], binding: values[4],
    };
    const peers = ALL_LETTERS.filter(other => other !== letter);
    const own = letter.toUpperCase();
    const peerGlobalsHidden = peers.every(other =>
      isolatedWorlds[world][`cemOnly${other.toUpperCase()}`] === 'undefined');
    isolatedWorlds[world].ownGlobalVisible = isolatedWorlds[world][`cemOnly${own}`] === 'boolean';
    isolatedWorlds[world].ownDomMarkerReady = isolatedWorlds[world][`dom${own}`] === 'ready';
    isolatedWorlds[world].peerGlobalsHidden = peerGlobalsHidden;
  }

  const domMarkersReady = LETTERS.every(letter => first[letter] === 'ready');
  const mainWorldIsolated = first.aVisible === false && first.bVisible === false &&
    first.bindingVisible === false;
  const worldsIsolated = LETTERS.every(letter => {
    const value = isolatedWorlds[`cem-lab-${letter}`];
    return value.ownGlobalVisible && value.ownDomMarkerReady && value.peerGlobalsHidden &&
      value.binding === 'function';
  });
  const injectedBeforeFirstScript = domMarkersReady && mainWorldIsolated && worldsIsolated;

  // Lab-only negative control: place the same binding name in the page's MAIN world and
  // replay the exact payload. It must be classified as rejected by context identity.
  let mainReplayRejected = null;
  if (MULTI_WORLD) {
    const { frameTree } = await send('Page.getFrameTree', {}, pageSessionId);
    const frameId = frameTree.frame.id;
    const mainContext = [...contexts.values()].find(ctx =>
      ctx.auxData?.isDefault && ctx.auxData?.frameId === frameId);
    if (!mainContext) throw new Error('Could not locate the MAIN-world context');
    const before = bindingEvents.length;
    await send('Runtime.addBinding', { name: BINDING, executionContextId: mainContext.id }, pageSessionId);
    await evaluate(pageSessionId, `${BINDING}(${JSON.stringify(`${BINDING_PREFIX}:a`)})`, mainContext.id);
    mainReplayRejected = await waitFor('MAIN replay classified as rejected', () =>
      bindingEvents.slice(before).some(event => event.uniqueId === mainContext.uniqueId &&
        event.payload === `${BINDING_PREFIX}:a` && !acceptedBinding(event)) ? true : undefined, 3000)
      .catch(() => false);
  }

  // Reload must get a new document but the same guarantee on every navigation.
  const beforeReload = bindingEvents.length;
  await send('Page.reload', {}, pageSessionId);
  const reloaded = await waitFor('reloaded fixture document', async () => {
    const value = await currentFirst(pageSessionId);
    return value && value.documentId !== first.documentId ? value : undefined;
  });
  function allBindingsSince(index, excluded) {
    const accepted = bindingEvents.slice(index).filter(event => acceptedBinding(event) && !excluded.has(event.uniqueId));
    return LETTERS.every(letter => accepted.some(event => event.payload === `${BINDING_PREFIX}:${letter}`))
      ? accepted : undefined;
  }
  async function rejectedContextIds(identities) {
    for (const uniqueContextId of identities) {
      try {
        await send('Runtime.evaluate', { expression: 'true', uniqueContextId, returnByValue: true }, pageSessionId);
        return false;
      } catch (error) {
        if (!/context.*(not found|destroyed)|cannot find.*context/i.test(String(error.message))) return false;
      }
    }
    return true;
  }
  function validDocument(page) {
    return LETTERS.every(letter => page[letter] === 'ready') && !page.aVisible && !page.bVisible && !page.bindingVisible;
  }
  const reloadedBindings = await waitFor('binding after reload in every world', () =>
    allBindingsSince(beforeReload, firstWorldIdentities));
  const reloadInvalidates = firstBindings.every(event => !acceptedBinding(event)) &&
    (!MULTI_WORLD || await rejectedContextIds(firstWorldIdentities));
  const reloadPassed = validDocument(reloaded) && reloadInvalidates;
  let navigationPassed = null;
  if (MULTI_WORLD) {
    const reloadIdentities = new Set(reloadedBindings.map(event => event.uniqueId));
    const beforeNavigation = bindingEvents.length;
    await send('Page.navigate', { url: `http://127.0.0.1:${devicePort}/b` }, pageSessionId);
    const next = await waitFor('navigated fixture document', async () => {
      const value = await currentFirst(pageSessionId);
      return value && requests.b > 0 && value.documentId !== reloaded.documentId ? value : undefined;
    });
    await waitFor('binding after navigation in every world', () =>
      allBindingsSince(beforeNavigation, new Set([...firstWorldIdentities, ...reloadIdentities])));
    navigationPassed = validDocument(next) && reloadedBindings.every(event => !acceptedBinding(event)) &&
      await rejectedContextIds(reloadIdentities);
  }

  const report = {
    device: { ...deviceProperties, chrome: browserVersion.product },
    transport: {
      officialAdbForward: true,
      adbAssignedLocalPort: localPort,
      adbForwardBindsLoopback: true,
      abstractSocket: 'localabstract:chrome_devtools_remote',
      browserWebSocketPath: wsUrl.pathname,
      browserGuidInPath: /^\/devtools\/browser\/[0-9a-f-]{8,}$/i.test(wsUrl.pathname),
      jsonVersionOnly: true,
      jsonVersionTransport: 'node:http',
      jsonVersionRedirects: 'not-followed',
    },
    isolation: {
      freshDisposableBrowserContext: Boolean(browserContextId),
      contextUsedForFixtureTarget: true,
      dailyTargetsEnumerated: false,
      jsonListRequested: false,
      targetGetTargetsCalled: false,
      browserAutoAttachUsed: false,
      fixtureSessionOnlyRuntimeEvents: true,
    },
    fixture: {
      multiWorld: MULTI_WORLD,
      worlds: [...WORLDS.keys()],
      requests,
      scriptIdentifiers: scriptIdentifiers.map(Boolean),
      firstScriptSawInjectedDomMarkers: domMarkersReady,
      mainWorldSawIsolatedGlobals: !mainWorldIsolated,
      mainWorldSawBinding: first.bindingVisible !== false,
      isolatedWorlds,
      bindingAccepted: firstBindings.length >= LETTERS.length,
      initialBindingsInEveryWorld: true,
      bindingContextName: firstBindingContext?.name ?? null,
      bindingContextIsIsolated: firstBindingContext?.auxData?.type === 'isolated',
      mainReplayRejected,
      injectedBeforeFirstScript,
      reloadPassed,
      reloadInvalidates,
      navigationPassed,
      documentIdsDiffer: reloaded.documentId !== first.documentId,
    },
    result: injectedBeforeFirstScript && reloadPassed && firstBindings.length >= LETTERS.length &&
      (!MULTI_WORLD || (mainReplayRejected === true && navigationPassed === true)) ? 'pass' : 'fail',
  };
  console.log(JSON.stringify(report, null, 2));
  if (report.result !== 'pass') process.exitCode = 1;
}

let failure;
let cleanupErrors = [];
try {
  deviceProperties = {
    android: adb('shell', 'getprop', 'ro.build.version.release').trim(),
    sdk: adb('shell', 'getprop', 'ro.build.version.sdk').trim(),
  };
  if (BROWSER_ENTRY) await runBrowserEntry();
  else if (EXTENSION_ENTRY) await runExtensionEntry();
  else if (REQUEST_FIXTURE) await runRequestFixture();
  else if (EXTENSION_WEBUI) await runExtensionWebUi();
  else await runFixture();
} catch (error) {
  failure = error;
} finally {
  cleanupErrors = await cleanup();
  if (cleanupErrors.length) {
    console.error('cleanup failed:', cleanupErrors.join('; '));
    process.exitCode = 1;
  }
}
if (failure) {
  console.error(failure.stack ?? failure.message);
  process.exitCode = 1;
}
if (process.exitCode) console.error('Lab failed');
