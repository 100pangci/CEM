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
