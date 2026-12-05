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
    API_UNAVAILABLE: 'This API is not supported.',
    CAPABILITY_UNAVAILABLE: 'The required browser capability is unavailable.',
    NO_RECEIVER: 'Could not establish connection. Receiving end does not exist.',
    CONSENT_REQUIRED: 'This API requires confirmation in the CEM manager.',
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

  function asyncMethod(method, min, max, voidResult = false) {
    return (...args) => {
      const callback = extractCallback(args);
      // An omitted trailing optional parameter is equivalent to undefined.
      while (args.length > min && args[args.length - 1] === undefined) args.pop();
      const result = Promise.resolve().then(async () => {
        if (args.length < min || args.length > max || args.some(arg => typeof arg === 'function')) {
          throw new TypeError('Invalid arguments for this API.');
        }
        const reply = parse(await request(stringify({ method, args })));
        if (Object.hasOwn(reply, 'error')) {
          throw new Error(Object.hasOwn(errorText, reply.error) ? errorText[reply.error] : 'Extension API request failed.');
        }
        if (!Object.hasOwn(reply, 'value')) throw new Error('Invalid extension API reply.');
        return reply.value;
      });
      return fromCallback(result, callback, voidResult);
    };
  }

  function formatMessage(message, placeholders, substitutions, escapeLt) {
    let output = '';
    const max = 1 << 20;
    // Keep expansions bounded even if an extension repeats a large substitution many times.
    const append = value => {
      if (output.length + value.length > max) throw new RangeError('Localized message too large.');
      output += value;
    };
    function expand(text, named) {
      // Matches only validated template syntax. Substitution text is never reinterpreted.
      const parts = named ? /\$\$|\$[1-9]|\$[a-zA-Z0-9_@]+\$|</g : /\$\$|\$[1-9]/g;
      let end = 0;
      for (const { 0: value, index } of text.matchAll(parts)) {
        append(text.slice(end, index));
        end = index + value.length;
        if (value === '$$') append('$');
        else if (value[0] === '$' && value.length === 2) append(substitutions[Number(value[1]) - 1] ?? value);
        else if (value === '<') append(escapeLt ? '&lt;' : '<');
        else {
          const name = value.slice(1, -1).toLowerCase();
          if (placeholders && Object.hasOwn(placeholders, name)) expand(placeholders[name], false);
          else append(value);
        }
      }
      append(text.slice(end));
    }
    expand(message, true);
    return output;
  }

  const runtime = {
    id: metadata.id,
    getManifest: () => parse(manifestText),
    get lastError() { return lastError; },
  };
  const chrome = Object.assign(Object.create(null), { runtime });
  const receivers = new Map();
  const namespaces = [chrome, runtime];

  // Scope, permissions and handler selection are provided by the trusted host, not
  // the extension. Do not mirror the entire upstream schema into an active realm.
  function putMember(path, value) {
    if (typeof path !== 'string') return false;
    const parts = path.split('.');
    if (parts.length < 2 || parts.length > 3 || parts.some(part =>
      !/^[a-zA-Z][a-zA-Z0-9_]*$/.test(part) || part === 'constructor' || part === 'prototype')) return false;
    let space = chrome;
    for (const part of parts.slice(0, -1)) {
      if (!Object.hasOwn(space, part)) {
        space[part] = Object.create(null);
        namespaces.push(space[part]);
      }
      space = space[part];
      if (!namespaces.includes(space)) return false;
    }
    const key = parts[parts.length - 1];
    if (Object.hasOwn(space, key)) return false;
    space[key] = value;
    return true;
  }

  function addEvent(name) {
    const listeners = new Set();
    const event = Object.freeze({
      addListener(fn) {
        if (typeof fn !== 'function') throw new TypeError('Expected an event listener.');
        listeners.add(fn);
      },
      removeListener: fn => { listeners.delete(fn); },
      hasListener: fn => listeners.has(fn),
      hasListeners: () => listeners.size > 0,
    });
    if (putMember(name, event)) receivers.set(name, args => {
      for (const listener of [...listeners]) {
        try { listener(...args); } catch (_) { /* do not block other listeners */ }
      }
    });
  }

  const legacyMethods = metadata.storageAllowed ? [
    ['storage.local.get', 0, 1], ['storage.local.getKeys', 0, 0],
    ['storage.local.set', 1, 1, true], ['storage.local.remove', 1, 1, true],
    ['storage.local.clear', 0, 0, true], ['storage.local.getBytesInUse', 0, 1],
  ] : [];
  const surface = metadata.apiSurface;
  for (const row of surface?.methods ?? legacyMethods) {
    if (!Array.isArray(row)) continue;
    const [name, min, max, voidResult] = row;
    if (!Number.isInteger(min) || !Number.isInteger(max) || min < 0 || max < min) continue;
    putMember(name, asyncMethod(name, min, max, voidResult));
  }
  for (const name of surface?.events ?? (metadata.storageAllowed ? ['storage.onChanged'] : [])) addEvent(name);
  const synchronous = new Set(surface?.synchronous ?? []);
  if (synchronous.has('runtime.getVersion')) putMember('runtime.getVersion', () => parse(manifestText).version);
  const resourceBase = metadata.extensionResourceBase;
  if (synchronous.has('runtime.getURL') && /^[a-p]{32}$/.test(metadata.id) && [
    `chrome-extension://${metadata.id}/`, `https://${metadata.id}.cem-extension.invalid/`,
  ].includes(resourceBase)) putMember('runtime.getURL', path => {
    if (typeof path !== 'string' || path.length > 8192 || /[\x00-\x1f\x7f]/.test(path)) {
      throw new TypeError('Expected a relative extension resource path.');
    }
    return resourceBase + path.replace(/^\//, '');
  });
  const locale = metadata.i18n;
  if (locale && typeof locale.uiLanguage === 'string') {
    if (synchronous.has('i18n.getUILanguage')) putMember('i18n.getUILanguage', () => locale.uiLanguage);
    if (synchronous.has('i18n.getMessage') && locale.messages) putMember('i18n.getMessage', (name, substitutions, options) => {
      if (typeof name !== 'string' || name.length > 4096) return undefined;
      const values = typeof substitutions === 'string' ? [substitutions] : substitutions ?? [];
      if (!Array.isArray(values) || values.length > 9 || !values.every(value => typeof value === 'string')) return undefined;
      if (options != null && (typeof options !== 'object' || Array.isArray(options) ||
          (options.escapeLt !== undefined && typeof options.escapeLt !== 'boolean'))) return undefined;
      const key = name.toLowerCase();
      if (!Object.hasOwn(locale.messages, key)) return '';
      const { message, placeholders } = locale.messages[key];
      return formatMessage(message, placeholders, values, options?.escapeLt === true);
    });
  }

  // Preserve meaningful errors for common legacy methods when no service is registered.
  putMember('runtime.sendMessage', (...args) => {
    const callback = extractCallback(args);
    const error = args.length === 1 ? errorText.NO_RECEIVER
      : 'This runtime only accepts the single-message form of sendMessage.';
    return fromCallback(Promise.reject(new Error(error)), callback);
  });
  if (!surface) addEvent('runtime.onMessage');
  putMember('runtime.connect', () => { throw new Error(errorText.API_UNAVAILABLE); });
  for (const namespace of namespaces) Object.freeze(namespace);
  // Configurable and writable so a trusted host that shares one isolated world across
  // installations can point files at their own binding. The page's main world cannot see it.
  Object.defineProperty(globalThis, 'chrome', { value: chrome, configurable: true, writable: true });
  return (event, argsText) => {
    const receiver = receivers.get(event);
    if (receiver) {
      const args = parse(argsText);
      if (Array.isArray(args)) receiver(args);
    }
  };
})
