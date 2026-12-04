// Read-only marker audit for an already extracted Chromium GRIT v5 data pack.
// No resource is executed or written back. An invalid pack/decode yields no report.
import { closeSync, fstatSync, openSync, readSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { brotliDecompressSync, gunzipSync } from 'node:zlib';

const PAK_LIMIT = 64 * 1024 ** 2;
const RESOURCE_LIMIT = 16 * 1024 ** 2;
const DECODE_BUDGET = 256 * 1024 ** 2;
const V5_HEADER = 12;
const RESOURCE_ENTRY = 6;
const ALIAS_ENTRY = 4;
const BROTLI_HEADER = 8;
const MARKERS = [
  'chrome-urls-app',
  'extensions-manager',
  'developerPrivate.getExtensionsInfo',
];

function check(ok, reason) {
  if (!ok) throw new Error(reason);
}

function decodeResource(bytes, limit) {
  if (bytes.length >= 3 && bytes[0] === 0x1f && bytes[1] === 0x8b && bytes[2] === 8) {
    return { bytes: gunzipSync(bytes, { maxOutputLength: Math.max(1, limit) }), kind: 'gzip' };
  }
  if (bytes.length >= BROTLI_HEADER && bytes[0] === 0x1e && bytes[1] === 0x9b) {
    const declared = bytes.readUIntLE(2, 6);
    check(declared <= limit, 'Brotli size exceeds the scan budget');
    const decoded = brotliDecompressSync(bytes.subarray(BROTLI_HEADER), {
      maxOutputLength: Math.max(1, declared),
    });
    check(decoded.length === declared, 'Brotli size differs from the resource header');
    return { bytes: decoded, kind: 'brotli' };
  }
  return { bytes, kind: 'raw' };
}

export function scanPack(pack) {
  check(pack.length >= V5_HEADER && pack.length <= PAK_LIMIT, 'Data pack size out of bounds');
  check(pack.readUInt32LE(0) === 5 && pack[4] <= 2 && !pack[5] && !pack[6] && !pack[7],
    'Unsupported data pack header');
  const resources = pack.readUInt16LE(8);
  const aliases = pack.readUInt16LE(10);
  const entry = n => V5_HEADER + n * RESOURCE_ENTRY;
  const aliasTable = entry(resources + 1);
  const payloadOffset = aliasTable + aliases * ALIAS_ENTRY;
  check(payloadOffset <= pack.length && pack.readUInt32LE(entry(0) + 2) === payloadOffset,
    'Invalid data pack table size');
  check(pack.readUInt16LE(entry(resources)) === 0 &&
    pack.readUInt32LE(entry(resources) + 2) === pack.length, 'Invalid data pack sentinel');

  const canonical = new Set();
  const compression = { raw: 0, gzip: 0, brotli: 0 };
  const markerResourceIds = Object.fromEntries(MARKERS.map(marker => [marker, []]));
  let previousId = 0;
  let decodedBytes = 0;
  for (let i = 0; i < resources; i++) {
    const id = pack.readUInt16LE(entry(i));
    const start = pack.readUInt32LE(entry(i) + 2);
    const end = pack.readUInt32LE(entry(i + 1) + 2);
    check(id > previousId && start >= payloadOffset && start <= end && end <= pack.length,
      'Invalid resource ID or offset');
    previousId = id;
    canonical.add(id);
    const limit = Math.min(RESOURCE_LIMIT, DECODE_BUDGET - decodedBytes);
    const decoded = decodeResource(pack.subarray(start, end), limit);
    check(decoded.bytes.length <= limit, 'Decoded size exceeds the scan budget');
    decodedBytes += decoded.bytes.length;
    compression[decoded.kind]++;
    for (const marker of MARKERS) {
      if (decoded.bytes.includes(marker)) markerResourceIds[marker].push(id);
    }
  }
  previousId = 0;
  for (let i = 0; i < aliases; i++) {
    const offset = aliasTable + i * ALIAS_ENTRY;
    const id = pack.readUInt16LE(offset);
    check(id > previousId && !canonical.has(id) && pack.readUInt16LE(offset + 2) < resources,
      'Invalid resource alias');
    previousId = id;
  }
  return { resources, aliases, compression, decodedBytes, markerResourceIds };
}

function readPack(path) {
  const fd = openSync(path, 'r');
  try {
    const stat = fstatSync(fd);
    check(stat.isFile() && stat.size >= V5_HEADER && stat.size <= PAK_LIMIT, 'Data pack size out of bounds');
    const bytes = Buffer.allocUnsafe(stat.size);
    let offset = 0;
    while (offset < bytes.length) {
      const count = readSync(fd, bytes, offset, bytes.length - offset, offset);
      check(count > 0, 'Data pack truncated during read');
      offset += count;
    }
    check(fstatSync(fd).size === bytes.length, 'Data pack size changed during read');
    return bytes;
  } finally {
    closeSync(fd);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  check(process.argv.length === 3, 'Usage: node tools/chrome-webui-pak.mjs <extracted-v5-pak>');
  console.log(JSON.stringify(scanPack(readPack(process.argv[2])), null, 2));
}
