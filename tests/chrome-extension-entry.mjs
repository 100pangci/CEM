// Fixed, non-installing probe shared by the desktop control and Android browser lab.
export const loadUnpackedMethod = 'Extensions.loadUnpacked';
export const unknownControlMethod = 'CemTransportProbe.noSuchMethod';

async function rejectionCode(send, method) {
  try {
    // The protocol requires params.path. Do not supply a path, even an empty one.
    await send(method);
  } catch (error) {
    if (Number.isInteger(error?.cdpCode)) return error.cdpCode;
    throw error;
  }
  throw new Error(`Unexpected success without parameters: ${method}`);
}

export async function probeExtensionEntry(send) {
  if (await rejectionCode(send, unknownControlMethod) !== -32601) {
    throw new Error('Browser endpoint did not reject the unknown-method control as expected');
  }
  const cdpErrorCode = await rejectionCode(send, loadUnpackedMethod);
  const dispatch = cdpErrorCode === -32601 ? 'method-not-found'
    : cdpErrorCode === -32602 ? 'parameter-validation-reached'
      : 'inconclusive';
  return { dispatch, cdpErrorCode };
}
