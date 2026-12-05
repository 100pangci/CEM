// Exercises the real binding script with a CEM-owned fake host, not Chrome.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { Script, createContext } from 'node:vm';

const binding = new Script(readFileSync(new URL('../app/src/main/resources/dev/cem/runtime/content-api.js', import.meta.url), 'utf8'));
const id = 'a'.repeat(32);
function realm(metadata, rpc) {
  const context = createContext();
  const receiver = binding.runInContext(context)({ id, manifestText: '{"version":"1.2.3"}', ...metadata }, rpc);
  return { chrome: context.chrome, receiver };
}

test('actual routes control exposure; optional parameters and void callbacks are honored', async () => {
  const requests = [];
  const { chrome } = realm({ apiSurface: { methods: [
    ['runtime.getPlatformInfo', 0, 0, false],
    ['storage.local.set', 1, 1, true],
    ['storage.local.get', 0, 1, false],
  ] } }, wire => {
    const request = JSON.parse(wire);
    requests.push(request);
    return JSON.stringify({ value: request.method === 'runtime.getPlatformInfo' ? { os: 'android' } : null });
  });
  assert.equal(chrome.runtime.id, id);
  assert.equal(chrome.runtime.getManifest().version, '1.2.3');
  assert.equal((await chrome.runtime.getPlatformInfo()).os, 'android');
  assert.equal(chrome.tabs, undefined);
  assert.equal(chrome.storage.local.getBytesInUse, undefined);
  await chrome.storage.local.get(undefined);
  assert.deepEqual(requests.at(-1).args, []);
  assert.equal(await chrome.storage.local.set({ key: true }), undefined);
  await new Promise(resolve => chrome.storage.local.set({ key: false }, (...args) => {
    assert.equal(args.length, 0);
    assert.equal(chrome.runtime.lastError, undefined);
    resolve();
  }));
  await assert.rejects(chrome.storage.local.set(), { name: 'TypeError' });
  assert.equal(requests.length, 4);
});

test('handler errors fail promises and only set lastError inside callbacks', async () => {
  const { chrome } = realm({ apiSurface: { methods: [['storage.session.get', 0, 1, false]] } }, async () =>
    '{"error":"PERMISSION_DENIED"}');
  await assert.rejects(chrome.storage.session.get(), /does not have permission/);
  await new Promise(resolve => {
    assert.equal(chrome.storage.session.get(() => {
      assert.match(chrome.runtime.lastError.message, /does not have permission/);
      resolve();
    }), undefined);
  });
  assert.equal(chrome.runtime.lastError, undefined);
});

test('two installations can share one isolated world and each keeps its own binding', async () => {
  // The module host may evaluate several installations in the same isolated world. Each install
  // swaps globalThis.chrome; a content file then sees the binding installed for it.
  const context = createContext();
  const firstReceiver = binding.runInContext(context)(
    { id: 'a'.repeat(32), manifestText: '{"version":"1"}', apiSurface: { events: ['storage.onChanged'] } },
    async () => JSON.stringify({ value: 'first' }),
  );
  const firstChrome = context.chrome;
  const secondReceiver = binding.runInContext(context)(
    { id: 'b'.repeat(32), manifestText: '{"version":"2"}', apiSurface: { events: ['storage.onChanged'] } },
    async () => JSON.stringify({ value: 'second' }),
  );
  // The last installation owns the world-global binding.
  assert.equal(context.chrome.runtime.id, 'b'.repeat(32));
  // A binding captured by the first installation still sees its own id and listeners.
  assert.equal(firstChrome.runtime.id, 'a'.repeat(32));
  const seen = [];
  firstChrome.storage.onChanged.addListener(changes => seen.push(changes));
  secondReceiver('storage.onChanged', '[{"x":{"newValue":2}},"local"]');
  firstReceiver('storage.onChanged', '[{"x":{"newValue":1}},"local"]');
  // Cross-realm objects compare by structure only through JSON, not deepStrictEqual.
  assert.equal(JSON.stringify(seen), '[{"x":{"newValue":1}}]');
  // Storage-less bindings expose the declared event but no storage.local method.
  assert.equal(firstChrome.storage.local, undefined);
  assert.equal(typeof firstChrome.storage.onChanged.addListener, 'function');
});

test('trusted host dispatches only events in the declared delivery surface', () => {
  const { chrome, receiver } = realm({ apiSurface: { events: ['storage.onChanged', 'runtime.onInstalled'] } }, () => {
    throw new Error('unexpected request');
  });
  const seen = [];
  assert.equal(chrome.runtime.onStartup, undefined);
  const record = (changes, area) => seen.push([changes.count.newValue, area]);
  chrome.storage.onChanged.addListener(() => { throw new Error('other listener failed'); });
  chrome.storage.onChanged.addListener(record);
  receiver('storage.onChanged', '[{"count":{"newValue":1}},"session"]');
  chrome.storage.onChanged.removeListener(record);
  receiver('storage.onChanged', '[{"count":{"newValue":2}},"session"]');
  receiver('runtime.onStartup', 'not parsed for unregistered events');
  assert.deepEqual(seen, [[1, 'session']]);
  assert.equal(Object.isFrozen(chrome.storage), true);
});
