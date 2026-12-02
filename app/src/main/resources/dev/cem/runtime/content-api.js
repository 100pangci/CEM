// Evaluated only by a trusted Host in an isolated extension environment. The returned function
// is the Host's event receiver; neither it nor the request channel is published on globalThis.
((metadata, request) => {
  'use strict';
  const { parse, stringify } = JSON;
  const manifestText = metadata.manifestText;
  const errorText = Object.freeze({
    INVALID_CONTEXT: 'Extension context invalidated.',
    RATE_LIMITED: 'Extension request rate limit exceeded.',
    LIMIT_EXCEEDED: 'Extension request is too large.',
    PERMISSION_DENIED: 'The extension does not have permission for this API.',
    INVALID_ARGUMENTS: 'Invalid arguments for this API.',
    STORAGE_ERROR: 'Unable to commit or read extension storage.',
    QUOTA_EXCEEDED: 'Extension storage quota exceeded.',
    MALFORMED_REQUEST: 'Invalid extension request.',
    METHOD_NOT_ALLOWED: 'This API is not supported.',
  });
  let lastError;

  function fromCallback(promise, callback, voidResult = false) {
    if (callback === undefined) return voidResult ? promise.then(() => undefined) : promise;
    promise.then(value => {
      if (voidResult) callback();
      else callback(value);
    }, error => {
      const previous = lastError;
      lastError = Object.freeze({ message: error.message });
      try { callback(); } finally { lastError = previous; }
    });
    return undefined;
  }

  function extractCallback(args) {
    return typeof args[args.length - 1] === 'function' ? args.pop() : undefined;
  }

  function storageCall(method, min, max, voidResult = false) {
    return (...args) => {
      const callback = extractCallback(args);
      const result = Promise.resolve().then(async () => {
        if (args.length < min || args.length > max) throw new TypeError('Invalid arguments for this API.');
        const reply = parse(await request(stringify({ method, args })));
        if (Object.hasOwn(reply, 'error')) {
          throw new Error(Object.hasOwn(errorText, reply.error) ? errorText[reply.error] : 'Extension API request failed.');
        }
        return reply.value;
      });
      return fromCallback(result, callback, voidResult);
    };
  }

  function makeEvent() {
    const listeners = new Set();
    return {
      publicEvent: Object.freeze({
        addListener(fn) {
          if (typeof fn !== 'function') throw new TypeError('Expected an event listener.');
          listeners.add(fn);
        },
        removeListener: fn => { listeners.delete(fn); },
        hasListener: fn => listeners.has(fn),
        hasListeners: () => listeners.size > 0,
      }),
      dispatch(argsText) {
        for (const listener of [...listeners]) {
          try { listener(...parse(argsText)); } catch (_) { /* do not block other listeners */ }
        }
      },
    };
  }

  const onMessage = makeEvent();
  const onChanged = makeEvent();
  const runtime = Object.freeze({
    id: metadata.id,
    getManifest: () => parse(manifestText),
    get lastError() { return lastError; },
    sendMessage(...args) {
      const callback = extractCallback(args);
      const error = args.length === 1 ? 'Could not establish connection. Receiving end does not exist.'
        : 'This runtime only accepts the single-message form of sendMessage.';
      return fromCallback(Promise.reject(new Error(error)), callback);
    },
    onMessage: onMessage.publicEvent,
    connect() { throw new Error('runtime.connect requires an extension page or service worker; neither is supported.'); },
  });
  const chrome = { runtime };
  if (metadata.storageAllowed) {
    chrome.storage = Object.freeze({
      local: Object.freeze({
        get: storageCall('storage.local.get', 0, 1),
        getKeys: storageCall('storage.local.getKeys', 0, 0),
        set: storageCall('storage.local.set', 1, 1, true),
        remove: storageCall('storage.local.remove', 1, 1, true),
        clear: storageCall('storage.local.clear', 0, 0, true),
        getBytesInUse: storageCall('storage.local.getBytesInUse', 0, 1),
      }),
      onChanged: onChanged.publicEvent,
    });
  }
  Object.defineProperty(globalThis, 'chrome', { value: Object.freeze(chrome) });
  return (event, argsText) => {
    if (event === 'storage.onChanged' && metadata.storageAllowed) onChanged.dispatch(argsText);
  };
})
