import assert from 'node:assert/strict';
import test from 'node:test';
import { brotliCompressSync, gzipSync } from 'node:zlib';
import { scanPack } from '../tools/chrome-webui-pak.mjs';

function packedBrotli(text, declared = Buffer.byteLength(text)) {
  const header = Buffer.from([0x1e, 0x9b, 0, 0, 0, 0, 0, 0]);
  header.writeUIntLE(declared, 2, 6);
  return Buffer.concat([header, brotliCompressSync(text)]);
}

function makePack(resources, aliases = []) {
  const table = Buffer.alloc(12 + 6 * (resources.length + 1) + 4 * aliases.length);
  table.writeUInt32LE(5, 0);
  table[4] = 1;
  table.writeUInt16LE(resources.length, 8);
  table.writeUInt16LE(aliases.length, 10);
  let offset = table.length;
  for (const [index, resource] of resources.entries()) {
    table.writeUInt16LE(index + 1, 12 + index * 6);
    table.writeUInt32LE(offset, 14 + index * 6);
    offset += resource.length;
  }
  table.writeUInt32LE(offset, 14 + resources.length * 6);
  for (const [index, [id, target]] of aliases.entries()) {
    const pos = 12 + 6 * (resources.length + 1) + index * 4;
    table.writeUInt16LE(id, pos);
    table.writeUInt16LE(target, pos + 2);
  }
  return Buffer.concat([table, ...resources]);
}

test('finds fixed markers in raw, gzip and Brotli resources without duplicating aliases', () => {
  const pack = makePack([
    Buffer.from('<chrome-urls-app>'), gzipSync('extensions-manager'), packedBrotli('developerPrivate.getExtensionsInfo'),
  ], [[51, 1]]);
  const result = scanPack(pack);
  assert.equal(result.resources, 3);
  assert.equal(result.aliases, 1);
  assert.deepEqual(result.compression, { raw: 1, gzip: 1, brotli: 1 });
  assert.deepEqual(result.markerResourceIds, {
    'chrome-urls-app': [1], 'extensions-manager': [2], 'developerPrivate.getExtensionsInfo': [3],
  });
});

test('rejects invalid offset, alias and trailing data', () => {
  const pack = makePack([Buffer.from('a'), Buffer.from('b')]);
  const wrongOffset = Buffer.from(pack);
  wrongOffset.writeUInt32LE(pack.length + 1, 20);
  assert.throws(() => scanPack(wrongOffset), /resource ID or offset/);
  assert.throws(() => scanPack(makePack([Buffer.from('a')], [[2, 1]])), /invalid resource alias/i);
  assert.throws(() => scanPack(Buffer.concat([pack, Buffer.from('c')])), /invalid data pack sentinel/i);
});

test('refuses broken compressed resources and oversized declared output', () => {
  assert.throws(() => scanPack(makePack([packedBrotli('abc', 4)])), /size differs/);
  assert.throws(() => scanPack(makePack([packedBrotli('abc', 17 * 1024 ** 2)])), /exceeds/);
  assert.throws(() => scanPack(makePack([gzipSync('abc').subarray(0, 6)])));
});

test('handles deliberately empty packs and does not infer an extension from a URL', () => {
  assert.equal(scanPack(makePack([])).resources, 0);
  const result = scanPack(makePack([Buffer.from('chrome://extensions/')])).markerResourceIds;
  assert.ok(Object.values(result).every(ids => ids.length === 0));
});
