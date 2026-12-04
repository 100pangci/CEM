import assert from 'node:assert/strict';
import test from 'node:test';
import { loadUnpackedMethod, probeExtensionEntry, unknownControlMethod } from './chrome-extension-entry.mjs';

const cdpError = cdpCode => Object.assign(new Error('test rejection'), { cdpCode });

for (const [cdpErrorCode, dispatch] of [
  [-32601, 'method-not-found'],
  [-32602, 'parameter-validation-reached'],
  [-32000, 'inconclusive'],
]) {
  test(`classifies ${cdpErrorCode} and never sends an installation path`, async () => {
    const calls = [];
    const result = await probeExtensionEntry(async (...args) => {
      calls.push(args);
      throw cdpError(args[0] === unknownControlMethod ? -32601 : cdpErrorCode);
    });
    assert.deepEqual(calls, [[unknownControlMethod], [loadUnpackedMethod]]);
    assert.deepEqual(result, { dispatch, cdpErrorCode });
  });
}

test('failed transport and failed negative control do not report absence', async () => {
  await assert.rejects(probeExtensionEntry(async () => { throw new Error('transport lost'); }), /transport lost/);
  await assert.rejects(probeExtensionEntry(async () => { throw cdpError(-32602); }), /unknown-method control/);
});

test('accepting a command without its required path is not a passing result', async () => {
  await assert.rejects(probeExtensionEntry(async method => {
    if (method === unknownControlMethod) throw cdpError(-32601);
    return {};
  }), /Unexpected success without parameters/);
});
