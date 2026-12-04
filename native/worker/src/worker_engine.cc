// Isolated JavaScript worker engine core (QuickJS-NG, no JNI, no host I/O).
//
// Security posture:
// - one JSRuntime/JContext per worker, one dedicated std::thread, no sharing;
// - no filesystem, network, Android, JNI or arbitrary host object bindings;
// - MV3 module workers may resolve bounded static imports only from the
//   launch's committed package snapshot;
// - fixed heap/stack/source/event/module/job/timer/console budgets enforced here;
// - every callback and script entry point is interruptible by Terminate().
//
// This file is deliberately independent from the JNI adapter so the same core
// can be exercised by host CTest without an Android runtime.

#include "cem_worker.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <utility>

#include "quickjs.h"

namespace cem::worker {
namespace {

constexpr size_t kHardMaxSourceBytes = 2u * 1024u * 1024u;
constexpr size_t kHardMaxSourceNameBytes = 128u;
constexpr size_t kHardMaxEventNameBytes = 512u;
constexpr size_t kHardMaxEventPayloadBytes = 256u * 1024u;
constexpr size_t kHardMemoryLimitBytes = 16u * 1024u * 1024u;
constexpr size_t kHardStackLimitBytes = 256u * 1024u;
constexpr uint64_t kHardStartBudgetMillis = 2000u;
constexpr uint64_t kHardEventBudgetMillis = 8000u;
constexpr uint64_t kHardIdleBudgetMillis = 1000u;
constexpr size_t kHardMaxJobsPerEvent = 4096u;
constexpr size_t kHardMaxPendingEvents = 1u;
constexpr size_t kHardMaxModules = 128u;
constexpr size_t kHardMaxModuleGraphBytes = 2u * 1024u * 1024u;
constexpr size_t kHardMaxApiRequestBytes = 64u * 1024u;
constexpr size_t kHardMaxApiReplyBytes = 256u * 1024u;
constexpr size_t kHardMaxApiSurfaceBytes = 16u * 1024u;
constexpr size_t kHardMaxIdleWorkPerSecond = 16384u;

constexpr char kPrelude[] = R"CEMJS((function () {
  'use strict';
  const g = globalThis;
  const cemNow = g.__cemNow;
  try { delete g.__cemNow; } catch (_) {}
  if (typeof cemNow !== 'function') throw new Error('timer clock missing');

  const MAX_TIMERS = 128;
  const MAX_TIMERS_PER_TURN = 64;
  const MAX_TIMER_DELAY = 300000;
  const MAX_LISTENERS = 64;
  const MAX_EVENT_TYPE_LENGTH = 256;
  const MAX_CONSOLE_BYTES = 65536;

  let nextTimerId = 1;
  let timerSeq = 0;
  const timers = new Map();
  const listeners = new Map();
  let listenerCount = 0;
  let consoleBytes = 0;
  let timerError = null;

  function requireFunction(value, name) {
    if (typeof value !== 'function') throw new TypeError(name + ' must be a function');
  }
  function delayOf(value) {
    let delay = Number(value);
    if (!Number.isFinite(delay) || delay < 0) return 0;
    delay = Math.floor(delay);
    return delay > MAX_TIMER_DELAY ? MAX_TIMER_DELAY : delay;
  }
  function addTimer(interval, handler, delay, args) {
    requireFunction(handler, 'timer callback');
    if (timers.size >= MAX_TIMERS) throw new RangeError('timer limit exceeded');
    const id = nextTimerId++;
    const millis = Math.max(delayOf(delay), 1);
    timers.set(id, {
      id: id, handler: handler, args: args, interval: interval,
      delay: millis, due: cemNow() + millis, seq: timerSeq++
    });
    return id;
  }
  function removeTimer(id) {
    timers.delete(Number(id));
  }
  function nextDue() {
    let result = -1;
    for (const timer of timers.values()) {
      if (result < 0 || timer.due < result) result = timer.due;
    }
    return result;
  }
  function runTimers(now) {
    let ran = 0;
    while (ran < MAX_TIMERS_PER_TURN) {
      let picked = null;
      for (const timer of timers.values()) {
        if (timer.due <= now && (picked === null || timer.due < picked.due ||
            (timer.due === picked.due && timer.seq < picked.seq))) {
          picked = timer;
        }
      }
      if (picked === null) break;
      if (picked.interval) {
        picked.due = now + Math.max(picked.delay, 1);
        picked.seq = timerSeq++;
      } else {
        timers.delete(picked.id);
      }
      ran++;
      try {
        picked.handler.apply(g, picked.args);
      } catch (error) {
        if (timerError === null) timerError = String(error);
      }
    }
    return ran;
  }
  function log(level, values) {
    if (consoleBytes >= MAX_CONSOLE_BYTES) return;
    let text = level ? '[' + level + ']' : '';
    for (const value of values) {
      let part;
      try { part = typeof value === 'string' ? value : String(value); }
      catch (_) { part = '<unprintable>'; }
      text += (text.length ? ' ' : '') + part;
      if (text.length > MAX_CONSOLE_BYTES / 2) {
        text = text.slice(0, MAX_CONSOLE_BYTES / 2);
      }
    }
    consoleBytes += Math.min(text.length * 2, MAX_CONSOLE_BYTES - consoleBytes);
  }

  Object.defineProperty(g, 'self', {
    value: g, writable: false, enumerable: true, configurable: false
  });
  g.addEventListener = function (type, handler) {
    if (typeof type !== 'string' || type.length === 0 || type.length > MAX_EVENT_TYPE_LENGTH) {
      throw new TypeError('invalid event type');
    }
    requireFunction(handler, 'listener');
    let list = listeners.get(type);
    if (list === undefined) {
      list = [];
      listeners.set(type, list);
    }
    if (list.indexOf(handler) >= 0) return;
    if (listenerCount >= MAX_LISTENERS) throw new RangeError('listener limit exceeded');
    list.push(handler);
    listenerCount++;
  };
  g.removeEventListener = function (type, handler) {
    const list = listeners.get(type);
    if (list === undefined) return;
    const index = list.indexOf(handler);
    if (index >= 0) {
      list.splice(index, 1);
      listenerCount--;
    }
  };
  g.setTimeout = function (handler, delay) {
    return addTimer(false, handler, delay, Array.prototype.slice.call(arguments, 2));
  };
  g.setInterval = function (handler, delay) {
    return addTimer(true, handler, delay, Array.prototype.slice.call(arguments, 2));
  };
  g.clearTimeout = function (id) { removeTimer(id); };
  g.clearInterval = function (id) { removeTimer(id); };
  g.queueMicrotask = function (handler) {
    requireFunction(handler, 'microtask');
    Promise.resolve().then(function () { handler(); });
  };
  g.console = Object.freeze({
    log: function () { log('', Array.prototype.slice.call(arguments)); },
    info: function () { log('info', Array.prototype.slice.call(arguments)); },
    warn: function () { log('warn', Array.prototype.slice.call(arguments)); },
    error: function () { log('error', Array.prototype.slice.call(arguments)); },
    debug: function () { log('debug', Array.prototype.slice.call(arguments)); }
  });

  const apiHost = g.__cemApiHost;
  const apiSurfaceText = g.__cemApiSurface;
  try { delete g.__cemApiHost; delete g.__cemApiSurface; } catch (_) {}
  let apiLastError;
  const apiEventListeners = new Map();
  if (apiHost && typeof apiHost.request === 'function' && typeof apiSurfaceText === 'string') {
    const surface = JSON.parse(apiSurfaceText);
    const chrome = Object.create(null);
    const runtime = Object.create(null);
    const namespaces = [chrome, runtime];
    chrome.runtime = runtime;
    Object.defineProperty(runtime, 'lastError', { enumerable: true, get: function () { return apiLastError; } });

    function extractCallback(args) {
      return typeof args[args.length - 1] === 'function' ? args.pop() : undefined;
    }
    function fromCallback(promise, callback, voidResult) {
      if (callback === undefined) return voidResult ? promise.then(function () {}) : promise;
      promise.then(function (value) {
        if (voidResult) callback(); else callback(value);
      }, function (error) {
        const previous = apiLastError;
        apiLastError = Object.freeze({ message: error.message });
        try { callback(); } finally { apiLastError = previous; }
      });
      return undefined;
    }
    function putMember(path, value) {
      if (typeof path !== 'string') return false;
      const parts = path.split('.');
      if (parts.length < 2 || parts.length > 3 || parts.some(function (part) {
        return !/^[a-zA-Z][a-zA-Z0-9_]*$/.test(part) || part === 'constructor' || part === 'prototype';
      })) return false;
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
    function requestValue(method, args) {
      const reply = JSON.parse(apiHost.request.call(apiHost, JSON.stringify({ method: method, args: args })));
      if (Object.hasOwn(reply, 'error')) {
        const errors = {
          PERMISSION_DENIED: 'The extension does not have permission for this API.',
          INVALID_ARGUMENTS: 'Invalid arguments for this API.',
          LIMIT_EXCEEDED: 'Extension API request is too large.',
          QUOTA_EXCEEDED: 'Extension storage quota exceeded.',
          STORAGE_ERROR: 'Unable to commit or read extension storage.',
          API_UNAVAILABLE: 'This API is not supported.'
        };
        throw new Error(Object.hasOwn(errors, reply.error) ? errors[reply.error] : 'Extension API request failed.');
      }
      if (!Object.hasOwn(reply, 'value')) throw new Error('Invalid extension API reply.');
      return reply.value;
    }
    function asyncMethod(method, min, max, voidResult) {
      return function () {
        const args = Array.prototype.slice.call(arguments);
        const callback = extractCallback(args);
        while (args.length > min && args[args.length - 1] === undefined) args.pop();
        const result = Promise.resolve().then(function () {
          if (args.length < min || args.length > max || args.some(function (arg) { return typeof arg === 'function'; })) {
            throw new TypeError('Invalid arguments for this API.');
          }
          return requestValue(method, args);
        });
        return fromCallback(result, callback, voidResult === true);
      };
    }
    if (typeof surface.extensionId === 'string' && /^[a-p]{32}$/.test(surface.extensionId)) {
      runtime.id = surface.extensionId;
    }
    for (const method of surface.synchronous || []) {
      if (method !== 'runtime.getManifest' && method !== 'runtime.getVersion') continue;
      putMember(method, function () {
        if (arguments.length !== 0) throw new TypeError('Invalid arguments for this API.');
        // Each reply is parsed anew. A mutated manifest cannot affect the snapshot or later calls.
        return requestValue(method, []);
      });
    }
    function addApiEvent(name) {
      const listeners = new Set();
      const event = Object.freeze({
        addListener: function (listener) {
          if (typeof listener !== 'function') throw new TypeError('Expected an event listener.');
          listeners.add(listener);
        },
        removeListener: function (listener) { listeners.delete(listener); },
        hasListener: function (listener) { return listeners.has(listener); },
        hasListeners: function () { return listeners.size > 0; }
      });
      if (putMember(name, event)) apiEventListeners.set(name, listeners);
    }
    for (const row of surface.methods || []) {
      if (!Array.isArray(row) || row.length < 3 || typeof row[0] !== 'string' ||
          !Number.isInteger(row[1]) || !Number.isInteger(row[2]) || row[1] < 0 || row[2] < row[1]) continue;
      putMember(row[0], asyncMethod(row[0], row[1], row[2], row[3] === true));
    }
    for (const name of surface.events || []) addApiEvent(name);
    namespaces.forEach(function (space) { Object.freeze(space); });
    Object.defineProperty(g, 'chrome', { value: chrome });
    Object.defineProperty(g, 'browser', { value: chrome });
  }

  function dispatchApiEvent(name, payload) {
    const listeners = apiEventListeners.get(name);
    if (listeners === undefined) return false;
    let args;
    try { args = JSON.parse(payload); } catch (_) { return false; }
    if (!Array.isArray(args)) return false;
    for (const listener of Array.from(listeners)) {
      try { listener.apply(undefined, args); } catch (_) {}
    }
    // Browser API notifications are valid even when the extension has no listeners.
    return true;
  }

  function dispatch(name, payload) {
    const apiNotification = dispatchApiEvent(name, payload);
    let handlers = listeners.get(name);
    handlers = handlers === undefined ? [] : handlers.slice();
    if (name === 'message' && typeof g.onmessage === 'function') handlers.push(g.onmessage);
    if (handlers.length === 0) return apiNotification;
    const event = Object.freeze({ type: name, data: payload });
    return Promise.all(handlers.map(function (handler) {
      return Promise.resolve().then(function () { return handler.call(g, event); });
    })).then(function () { return true; });
  }

  return {
    dispatch: dispatch,
    nextTimerDue: nextDue,
    runTimers: runTimers,
    takeTimerError: function () {
      const error = timerError;
      timerError = null;
      return error;
    }
  };
})())CEMJS";

bool IsValidUtf8(const std::string& value) {
  size_t index = 0;
  while (index < value.size()) {
    const unsigned char first = static_cast<unsigned char>(value[index]);
    if (first < 0x80) {
      ++index;
      continue;
    }
    int extra = 0;
    uint32_t code_point = 0;
    if ((first & 0xE0) == 0xC0) {
      extra = 1;
      code_point = first & 0x1Fu;
      if (code_point < 2) return false;
    } else if ((first & 0xF0) == 0xE0) {
      extra = 2;
      code_point = first & 0x0Fu;
    } else if ((first & 0xF8) == 0xF0) {
      extra = 3;
      code_point = first & 0x07u;
    } else {
      return false;
    }
    if (index + static_cast<size_t>(extra) >= value.size()) return false;
    for (int offset = 1; offset <= extra; ++offset) {
      const unsigned char continuation = static_cast<unsigned char>(value[index + offset]);
      if ((continuation & 0xC0) != 0x80) return false;
      code_point = (code_point << 6) | (continuation & 0x3Fu);
    }
    if ((extra == 1 && code_point < 0x80) || (extra == 2 && code_point < 0x800) ||
        (extra == 3 && code_point < 0x10000) ||
        (code_point >= 0xD800 && code_point <= 0xDFFF) ||
        code_point > 0x10FFFF) {
      return false;
    }
    index += static_cast<size_t>(extra) + 1;
  }
  return true;
}

bool HasControlBytes(const std::string& value) {
  for (const unsigned char byte : value) {
    if (byte < 0x20 || byte == 0x7F) return true;
  }
  return false;
}

std::string TruncateAtUtf8Boundary(const std::string& value, size_t max_bytes) {
  if (value.size() <= max_bytes) return value;
  size_t cut = max_bytes;
  while (cut > 0 && (static_cast<unsigned char>(value[cut]) & 0xC0) == 0x80) --cut;
  return value.substr(0, cut);
}

std::string CopyBoundedUtf8(const char* value, size_t length, size_t max_bytes) {
  if (value == nullptr || max_bytes == 0) return {};
  const size_t copy_bytes = std::min(length, max_bytes + 4u);
  return TruncateAtUtf8Boundary(std::string(value, copy_bytes), max_bytes);
}

std::string SanitizeReason(const std::string& raw) {
  std::string cleaned;
  cleaned.reserve(std::min<size_t>(raw.size(), 512));
  for (const char character : raw) {
    const unsigned char byte = static_cast<unsigned char>(character);
    if (byte == '\n' || byte == '\r' || byte == '\t') {
      cleaned.push_back(' ');
    } else if (byte < 0x20 || byte == 0x7F) {
      cleaned.push_back('?');
    } else {
      cleaned.push_back(character);
    }
    if (cleaned.size() >= 512) break;
  }
  return TruncateAtUtf8Boundary(cleaned, 512);
}

int64_t NowMillis() {
  using Clock = std::chrono::steady_clock;
  return std::chrono::duration_cast<std::chrono::milliseconds>(
             Clock::now().time_since_epoch())
      .count();
}

enum class InterruptCause : int {
  kNone = 0,
  kStop = 1,
  kBudget = 2,
};

enum class JobStatus {
  kIdle,
  kStop,
  kBudget,
  kException,
};

struct Outcome {
  EventOutcome kind = EventOutcome::kRetryable;
  std::string reason;
  bool interrupted = false;
};

struct PendingEvent {
  int64_t id = 0;
  std::string name;
  std::string payload;
};

bool IsSafeModulePathText(std::string_view path) {
  if (path.empty() || path.size() > kHardMaxSourceNameBytes) return false;
  for (const unsigned char byte : path) {
    if (byte < 0x21 || byte > 0x7E || byte == '\\' || byte == '%' ||
        byte == '?' || byte == '#' || byte == ':') {
      return false;
    }
  }
  return true;
}

bool IsCanonicalModulePath(std::string_view path) {
  if (!IsSafeModulePathText(path) || path.front() == '/' || path.back() == '/') {
    return false;
  }
  size_t segment_start = 0;
  while (segment_start < path.size()) {
    const size_t separator = path.find('/', segment_start);
    const size_t end = separator == std::string_view::npos ? path.size() : separator;
    const std::string_view segment = path.substr(segment_start, end - segment_start);
    if (segment.empty() || segment == "." || segment == "..") return false;
    if (separator == std::string_view::npos) break;
    segment_start = separator + 1;
  }
  return true;
}

bool NormalizeModulePath(std::string_view base_path,
                         std::string_view specifier,
                         std::string* normalized) {
  if (!IsCanonicalModulePath(base_path) || !IsSafeModulePathText(specifier) ||
      specifier.back() == '/' ||
      !(specifier.substr(0, 2) == "./" || specifier.substr(0, 3) == "../")) {
    return false;
  }

  const size_t base_separator = base_path.rfind('/');
  std::string result = base_separator == std::string_view::npos
                           ? std::string()
                           : std::string(base_path.substr(0, base_separator));
  size_t segment_start = 0;
  while (segment_start < specifier.size()) {
    const size_t separator = specifier.find('/', segment_start);
    const size_t end = separator == std::string_view::npos ? specifier.size() : separator;
    const std::string_view segment = specifier.substr(segment_start, end - segment_start);
    if (segment.empty()) return false;
    if (segment == ".") {
      // Relative imports use a leading dot segment; interior dot segments are
      // normalized like extension resource URLs.
    } else if (segment == "..") {
      if (result.empty()) return false;
      const size_t parent_separator = result.rfind('/');
      if (parent_separator == std::string::npos) {
        result.clear();
      } else {
        result.resize(parent_separator);
      }
    } else {
      if (!result.empty()) result.push_back('/');
      result.append(segment.data(), segment.size());
    }
    if (separator == std::string_view::npos) break;
    segment_start = separator + 1;
  }
  if (!IsCanonicalModulePath(result)) return false;
  *normalized = std::move(result);
  return true;
}

class EngineImpl final : public Engine,
                         public std::enable_shared_from_this<EngineImpl> {
 public:
  EngineImpl(std::string source,
             std::string source_name,
             std::shared_ptr<EventSink> sink,
             Limits limits,
             bool is_module,
             std::shared_ptr<ModuleResolver> module_resolver,
             std::shared_ptr<ApiDispatcher> api_dispatcher,
             std::string api_surface)
      : source_(std::move(source)),
        source_name_(std::move(source_name)),
        sink_(std::move(sink)),
        limits_(limits),
        is_module_(is_module),
        module_resolver_(std::move(module_resolver)),
        api_dispatcher_(std::move(api_dispatcher)),
        api_surface_(std::move(api_surface)),
        module_count_(is_module ? 1u : 0u),
        module_graph_bytes_loaded_(source_.size()) {}

  ~EngineImpl() override {
    Terminate();
    std::thread thread;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      thread = std::move(thread_);
    }
    if (thread.joinable()) {
      if (thread.get_id() == std::this_thread::get_id()) {
        thread.detach();
      } else {
        thread.join();
      }
    }
  }

  void Start() override {
    // Keep self alive across thread creation and synchronous error callbacks;
    // the manager may release its native handle from OnStartFailed().
    const std::shared_ptr<EngineImpl> keep_alive = shared_from_this();
    bool report_early_exit = false;
    std::string thread_error;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      if (started_) return;
      started_ = true;
      if (stop_requested_.load(std::memory_order_relaxed)) {
        finished_ = true;
        report_early_exit = true;
      } else {
        try {
          thread_ = std::thread([keep_alive] { keep_alive->Run(); });
        } catch (const std::exception& error) {
          finished_ = true;
          start_reported_ = true;
          thread_error = SanitizeReason(error.what());
        } catch (...) {
          finished_ = true;
          start_reported_ = true;
          thread_error = "engine thread creation failed";
        }
      }
    }
    if (report_early_exit) {
      sink_->OnExited("terminated before start");
    } else if (!thread_error.empty()) {
      sink_->OnStartFailed("engine thread creation failed: " + thread_error);
    }
  }

  DeliverStatus Deliver(int64_t event_id,
                        std::string event_name,
                        std::string payload) override {
    if (!ValidEvent(event_id, event_name, payload)) return DeliverStatus::kInvalid;
    std::lock_guard<std::mutex> lock(mutex_);
    if (stop_requested_.load(std::memory_order_relaxed) || finished_ || !started_) {
      return DeliverStatus::kUnavailable;
    }
    if (pending_.size() >= limits_.max_pending_events) {
      return DeliverStatus::kUnavailable;
    }
    PendingEvent pending;
    pending.id = event_id;
    pending.name = std::move(event_name);
    pending.payload = std::move(payload);
    pending_.push_back(std::move(pending));
    condition_.notify_all();
    return DeliverStatus::kAccepted;
  }

  void Terminate() override {
    stop_requested_.store(true, std::memory_order_relaxed);
    condition_.notify_all();
  }

 private:
  bool ValidEvent(int64_t event_id,
                  const std::string& event_name,
                  const std::string& payload) const {
    return event_id > 0 && !event_name.empty() &&
           event_name.size() <= limits_.max_event_name_bytes &&
           IsValidUtf8(event_name) && !HasControlBytes(event_name) &&
           payload.size() <= limits_.max_event_payload_bytes &&
           IsValidUtf8(payload);
  }

  void Run() noexcept {
    try {
      RunInner();
    } catch (const std::exception& error) {
      ReportFatal(std::string("engine internal error: ") + error.what());
    } catch (...) {
      ReportFatal("engine internal error");
    }
  }

  void ReportFatal(const std::string& reason) {
    Cleanup();
    if (start_reported_) {
      sink_->OnExited(SanitizeReason(reason));
    } else {
      start_reported_ = true;
      sink_->OnStartFailed(SanitizeReason(reason));
    }
    std::lock_guard<std::mutex> lock(mutex_);
    finished_ = true;
  }

  // Termination raced startup: the manager may be STARTING or STOPPING and
  // ignores a start failure in both cases. Report only the exit.
  void ReportEarlyExit() {
    Cleanup();
    if (start_reported_) {
      sink_->OnExited("terminated");
    } else {
      start_reported_ = true;
      sink_->OnExited("terminated before start");
    }
    std::lock_guard<std::mutex> lock(mutex_);
    finished_ = true;
  }

  static char* NormalizeModule(JSContext* context,
                               const char* base_name,
                               const char* module_name,
                               void* opaque) {
    auto* engine = static_cast<EngineImpl*>(opaque);
    if (base_name == nullptr || module_name == nullptr) {
      JS_ThrowTypeError(context, "invalid module specifier");
      return nullptr;
    }
    try {
      std::string normalized;
      if (!NormalizeModulePath(base_name, module_name, &normalized)) {
        JS_ThrowTypeError(context,
                          "module specifier must stay inside the package");
        return nullptr;
      }
      char* result = static_cast<char*>(js_malloc(context, normalized.size() + 1));
      if (result == nullptr) return nullptr;
      std::copy(normalized.begin(), normalized.end(), result);
      result[normalized.size()] = '\0';
      return result;
    } catch (...) {
      JS_ThrowOutOfMemory(context);
      return nullptr;
    }
  }

  static JSModuleDef* LoadModule(JSContext* context,
                                 const char* module_name,
                                 void* opaque,
                                 JSValueConst attributes) {
    auto* engine = static_cast<EngineImpl*>(opaque);
    if (EngineImpl::CheckImportAttributes(context, engine, attributes) < 0) {
      return nullptr;
    }
    return engine->ResolveModule(context, module_name);
  }

  static int CheckImportAttributes(JSContext* context,
                                   void* /*opaque*/,
                                   JSValueConst attributes) {
    if (JS_IsUndefined(attributes)) return 0;
    if (!JS_IsObject(attributes)) {
      JS_ThrowTypeError(context, "module import attributes are unsupported");
      return -1;
    }
    JSPropertyEnum* properties = nullptr;
    uint32_t property_count = 0;
    if (JS_GetOwnPropertyNames(context, &properties, &property_count, attributes,
                               JS_GPN_STRING_MASK | JS_GPN_ENUM_ONLY) < 0) {
      return -1;
    }
    JS_FreePropertyEnum(context, properties, property_count);
    if (property_count != 0) {
      JS_ThrowTypeError(context, "module import attributes are unsupported");
      return -1;
    }
    return 0;
  }

  static void RejectDynamicImport(JSContext* context,
                                  const char* /*base_name*/,
                                  const char* /*module_name*/,
                                  JSValue token,
                                  JSValueConst /*attributes*/,
                                  void* /*opaque*/) {
    JS_ThrowTypeError(context, "dynamic import is unsupported in workers");
    JSValue exception = JS_GetException(context);
    if (JS_FinishDynamicImport(context, token, JS_EXCEPTION, exception) < 0) {
      JSValue pending = JS_GetException(context);
      JS_FreeValue(context, pending);
    }
  }

  JSModuleDef* ResolveModule(JSContext* context, const char* module_name) {
    if (module_name == nullptr ||
        !IsCanonicalModulePath(module_name) || module_resolver_ == nullptr) {
      JS_ThrowReferenceError(context, "module resource is unavailable");
      return nullptr;
    }
    if (module_count_ >= limits_.max_modules) {
      JS_ThrowRangeError(context, "module count budget exceeded");
      return nullptr;
    }
    ++module_count_;

    std::string source;
    bool resolved = false;
    try {
      resolved = module_resolver_->ResolveModule(module_name, &source);
    } catch (...) {
      JS_ThrowInternalError(context, "module resolver failed");
      return nullptr;
    }
    if (stop_requested_.load(std::memory_order_relaxed)) {
      interrupt_cause_.store(static_cast<int>(InterruptCause::kStop),
                             std::memory_order_relaxed);
      JS_ThrowTypeError(context, "worker stopped during module resolution");
      return nullptr;
    }
    const int64_t deadline = deadline_millis_.load(std::memory_order_relaxed);
    if (deadline >= 0 && NowMillis() >= deadline) {
      interrupt_cause_.store(static_cast<int>(InterruptCause::kBudget),
                             std::memory_order_relaxed);
      JS_ThrowRangeError(context, "startup budget exceeded during module resolution");
      return nullptr;
    }
    if (!resolved) {
      JS_ThrowReferenceError(context, "module resource is unavailable");
      return nullptr;
    }
    if (!IsValidUtf8(source)) {
      JS_ThrowTypeError(context, "module source is not valid UTF-8");
      return nullptr;
    }
    if (module_graph_bytes_loaded_ > limits_.max_module_graph_bytes ||
        source.size() > limits_.max_module_graph_bytes - module_graph_bytes_loaded_) {
      JS_ThrowRangeError(context, "module graph byte budget exceeded");
      return nullptr;
    }
    module_graph_bytes_loaded_ += source.size();

    JSValue compiled = JS_Eval(context, source.data(), source.size(), module_name,
                               JS_EVAL_TYPE_MODULE | JS_EVAL_FLAG_COMPILE_ONLY);
    if (JS_IsException(compiled)) return nullptr;
    if (!JS_IsModule(compiled)) {
      JS_FreeValue(context, compiled);
      JS_ThrowTypeError(context, "module compilation returned invalid data");
      return nullptr;
    }
    return static_cast<JSModuleDef*>(JS_VALUE_GET_PTR(compiled));
  }

  void RunInner() {
    if (stop_requested_.load(std::memory_order_relaxed)) {
      ReportEarlyExit();
      return;
    }
    runtime_ = JS_NewRuntime();
    if (runtime_ == nullptr) {
      ReportFatal("runtime allocation failed");
      return;
    }
    if (is_module_) {
      JS_SetModuleLoaderFunc2(runtime_, &EngineImpl::NormalizeModule,
                              &EngineImpl::LoadModule,
                              &EngineImpl::CheckImportAttributes, this);
      JS_SetDynamicImportFunc(runtime_, &EngineImpl::RejectDynamicImport, this);
    }
    JS_SetMemoryLimit(runtime_, limits_.memory_limit_bytes);
    JS_SetMaxStackSize(runtime_, limits_.stack_limit_bytes);
    JS_SetCanBlock(runtime_, false);
    JS_SetInterruptHandler(runtime_, &EngineImpl::InterruptHandler, this);
    JS_UpdateStackTop(runtime_);

    context_ = JS_NewContext(runtime_);
    if (context_ == nullptr) {
      ReportFatal("context allocation failed");
      return;
    }
    JS_SetContextOpaque(context_, this);
    if (!RemoveGlobal("SharedArrayBuffer") || !RemoveGlobal("Atomics") ||
        !RemoveGlobal("WebAssembly")) {
      ReportFatal("worker intrinsic setup failed");
      return;
    }
    if (!InstallPrelude()) {
      ReportFatal("worker prelude failed");
      return;
    }

    const int64_t start_deadline = NowMillis() + static_cast<int64_t>(limits_.start_budget_millis);
    SetDeadline(start_deadline);
    JS_UpdateStackTop(runtime_);
    const int eval_flags = is_module_ ? JS_EVAL_TYPE_MODULE : JS_EVAL_TYPE_GLOBAL;
    JSValue evaluated = JS_Eval(context_, source_.data(), source_.size(),
                                source_name_.c_str(), eval_flags);
    const bool eval_exception = JS_IsException(evaluated);
    std::string eval_reason;
    if (eval_exception) eval_reason = TakeException(context_);

    if (stop_requested_.load(std::memory_order_relaxed)) {
      if (!eval_exception) JS_FreeValue(context_, evaluated);
      ClearDeadline();
      ReportEarlyExit();
      return;
    }
    if (eval_exception) {
      ClearDeadline();
      if (interrupt_cause_.load(std::memory_order_relaxed) ==
          static_cast<int>(InterruptCause::kBudget)) {
        eval_reason = "startup budget exceeded";
      }
      ReportFatal("script error: " + eval_reason);
      return;
    }

    if (is_module_ && JS_IsPromise(evaluated)) {
      const Outcome module_outcome = AwaitPromise(evaluated, start_deadline);
      JS_FreeValue(context_, evaluated);
      if (stop_requested_.load(std::memory_order_relaxed) || module_outcome.interrupted) {
        ClearDeadline();
        ReportEarlyExit();
        return;
      }
      if (module_outcome.kind != EventOutcome::kCompleted) {
        ClearDeadline();
        if (NowMillis() >= start_deadline ||
            module_outcome.reason == "event budget exceeded") {
          ReportFatal("startup budget exceeded");
        } else if (module_outcome.reason == "microtask budget exceeded") {
          ReportFatal("startup microtask budget exceeded");
        } else {
          ReportFatal("startup module evaluation failed: " + module_outcome.reason);
        }
        return;
      }
    } else {
      JS_FreeValue(context_, evaluated);
    }
    ClearDeadline();

    size_t jobs = 0;
    JobStatus startup_jobs = RunJobs(start_deadline, &jobs, limits_.max_jobs_per_event);
    if (stop_requested_.load(std::memory_order_relaxed)) {
      ReportEarlyExit();
      return;
    }
    if (startup_jobs == JobStatus::kBudget) {
      ReportFatal("startup microtask budget exceeded");
      return;
    }
    if (startup_jobs == JobStatus::kException) {
      const std::string job_reason = TakeException(context_);
      if (interrupt_cause_.load(std::memory_order_relaxed) ==
          static_cast<int>(InterruptCause::kBudget)) {
        ReportFatal("startup budget exceeded");
      } else {
        ReportFatal("startup microtask failed: " + job_reason);
      }
      return;
    }

    start_reported_ = true;
    sink_->OnStarted();
    const std::string exit_reason = RunLoop();
    Cleanup();
    {
      std::lock_guard<std::mutex> lock(mutex_);
      finished_ = true;
    }
    sink_->OnExited(SanitizeReason(exit_reason));
  }

  std::string RunLoop() {
    std::string exit_reason = "engine stopped";
    for (;;) {
      if (stop_requested_.load(std::memory_order_relaxed)) {
        exit_reason = "terminated";
        break;
      }

      const int64_t next_due = NextTimerDue();
      bool pending_ready = false;
      {
        std::lock_guard<std::mutex> lock(mutex_);
        pending_ready = !pending_.empty();
      }
      if (!pending_ready && next_due >= 0 && next_due <= NowMillis()) {
        if (!RunIdleTimers()) {
          exit_reason = stop_requested_.load(std::memory_order_relaxed)
                            ? "terminated"
                            : "idle execution budget exceeded";
          break;
        }
        continue;
      }

      PendingEvent pending;
      bool has_event = false;
      {
        std::unique_lock<std::mutex> lock(mutex_);
        const auto ready = [this] {
          return stop_requested_.load(std::memory_order_relaxed) || !pending_.empty();
        };
        if (!ready()) {
          if (next_due >= 0) {
            const int64_t wait = std::max<int64_t>(1, next_due - NowMillis());
            condition_.wait_for(lock, std::chrono::milliseconds(wait), ready);
          } else {
            condition_.wait(lock, ready);
          }
        }
        if (stop_requested_.load(std::memory_order_relaxed)) {
          exit_reason = "terminated";
          break;
        }
        if (!pending_.empty()) {
          pending = std::move(pending_.front());
          pending_.pop_front();
          has_event = true;
        }
      }
      if (!has_event) continue;

      const int64_t deadline =
          NowMillis() + static_cast<int64_t>(limits_.event_budget_millis);
      SetDeadline(deadline);
      const Outcome outcome = ProcessEvent(pending, deadline);
      ClearDeadline();
      if (outcome.interrupted) {
        exit_reason = "terminated";
        break;
      }
      sink_->OnEventSettled(pending.id, outcome.kind, SanitizeReason(outcome.reason));
    }
    return exit_reason;
  }

  bool RunIdleTimers() {
    const int64_t deadline =
        NowMillis() + static_cast<int64_t>(limits_.idle_callback_budget_millis);
    SetDeadline(deadline);
    bool healthy = true;
    size_t idle_timer_callbacks = 0;
    const int64_t now = NowMillis();
    JS_UpdateStackTop(runtime_);
    JSValue timer_result = CallRunTimers(now);
    if (JS_IsException(timer_result)) {
      TakeException(context_);
      healthy = false;
    } else {
      int64_t callbacks = 0;
      if (JS_ToInt64(context_, &callbacks, timer_result) < 0 || callbacks < 0) {
        TakeException(context_);
        healthy = false;
      } else {
        idle_timer_callbacks = static_cast<size_t>(callbacks);
      }
      JS_FreeValue(context_, timer_result);
    }
    TakeTimerError();
    size_t jobs = 0;
    const JobStatus job_status = RunJobs(deadline, &jobs, limits_.max_jobs_per_event);
    if (job_status == JobStatus::kException) {
      TakeException(context_);
      healthy = false;
    } else if (job_status == JobStatus::kBudget) {
      healthy = false;
    } else if (job_status == JobStatus::kStop) {
      healthy = false;
    }
    const int64_t work_now = NowMillis();
    if (idle_work_window_start_millis_ == 0 ||
        work_now - idle_work_window_start_millis_ >= 1000) {
      idle_work_window_start_millis_ = work_now;
      idle_work_in_window_ = 0;
    }
    if (idle_timer_callbacks > kHardMaxIdleWorkPerSecond - idle_work_in_window_ ||
        jobs > kHardMaxIdleWorkPerSecond - idle_work_in_window_ - idle_timer_callbacks) {
      healthy = false;
    } else {
      idle_work_in_window_ += idle_timer_callbacks + jobs;
    }
    ClearDeadline();
    if (!healthy &&
        interrupt_cause_.load(std::memory_order_relaxed) ==
            static_cast<int>(InterruptCause::kStop)) {
      return false;
    }
    return !stop_requested_.load(std::memory_order_relaxed) && healthy;
  }

  Outcome ProcessEvent(const PendingEvent& pending, int64_t deadline) {
    JS_UpdateStackTop(runtime_);
    JSValue name = JS_NewStringLen(context_, pending.name.data(), pending.name.size());
    JSValue payload = JS_NewStringLen(context_, pending.payload.data(), pending.payload.size());
    if (JS_IsException(name) || JS_IsException(payload)) {
      JS_FreeValue(context_, name);
      JS_FreeValue(context_, payload);
      return {EventOutcome::kRetryable,
              "event string allocation failed: " + TakeException(context_), false};
    }
    JSValue arguments[2] = {name, payload};
    JSValue result = JS_Call(context_, dispatch_function_, JS_UNDEFINED, 2, arguments);
    JS_FreeValue(context_, name);
    JS_FreeValue(context_, payload);

    if (JS_IsException(result)) {
      const std::string reason = InterruptReasonOr(TakeException(context_));
      if (stop_requested_.load(std::memory_order_relaxed)) {
        return {EventOutcome::kRetryable, "terminated", true};
      }
      return {EventOutcome::kRetryable, reason, false};
    }
    if (JS_IsBool(result)) {
      const bool has_listener = JS_ToBool(context_, result) != 0;
      JS_FreeValue(context_, result);
      if (!has_listener) {
        return {EventOutcome::kPermanent, "no listener", false};
      }
      return {EventOutcome::kCompleted, "", false};
    }
    if (!JS_IsPromise(result)) {
      JS_FreeValue(context_, result);
      return {EventOutcome::kCompleted, "", false};
    }
    const Outcome outcome = AwaitPromise(result, deadline);
    JS_FreeValue(context_, result);
    return outcome;
  }

  Outcome AwaitPromise(JSValue promise, int64_t deadline) {
    size_t jobs = 0;
    for (;;) {
      if (stop_requested_.load(std::memory_order_relaxed)) {
        return {EventOutcome::kRetryable, "terminated", true};
      }
      const JobStatus job_status = RunJobs(deadline, &jobs, limits_.max_jobs_per_event);
      if (job_status == JobStatus::kStop) {
        return {EventOutcome::kRetryable, "terminated", true};
      }
      if (job_status == JobStatus::kBudget) {
        if (NowMillis() >= deadline) {
          return {EventOutcome::kRetryable, "event budget exceeded", false};
        }
        return {EventOutcome::kRetryable, "microtask budget exceeded", false};
      }
      if (job_status == JobStatus::kException) {
        const std::string reason = TakeException(context_);
        if (stop_requested_.load(std::memory_order_relaxed)) {
          return {EventOutcome::kRetryable, "terminated", true};
        }
        return {EventOutcome::kRetryable, InterruptReasonOr(reason), false};
      }

      const JSPromiseStateEnum state = JS_PromiseState(context_, promise);
      if (state == JS_PROMISE_FULFILLED) {
        JSValue value = JS_PromiseResult(context_, promise);
        JS_FreeValue(context_, value);
        return {EventOutcome::kCompleted, "", false};
      }
      if (state == JS_PROMISE_REJECTED) {
        JSValue value = JS_PromiseResult(context_, promise);
        const std::string reason = ValueToReason(value);
        JS_FreeValue(context_, value);
        return {EventOutcome::kRetryable,
                reason.empty() ? "event promise rejected" : reason, false};
      }
      if (state != JS_PROMISE_PENDING) {
        return {EventOutcome::kRetryable, "dispatch did not return a promise", false};
      }

      const int64_t now = NowMillis();
      if (now >= deadline) {
        return {EventOutcome::kRetryable, "event budget exceeded", false};
      }
      const int64_t due = NextTimerDue();
      if (due < 0) {
        return {EventOutcome::kRetryable, "event promise did not settle", false};
      }
      if (due > now) {
        if (due >= deadline) {
          if (!WaitForStop(deadline)) {
            return {EventOutcome::kRetryable, "terminated", true};
          }
          return {EventOutcome::kRetryable, "event budget exceeded", false};
        }
        if (!WaitForStop(due)) {
          return {EventOutcome::kRetryable, "terminated", true};
        }
        continue;
      }

      JS_UpdateStackTop(runtime_);
      JSValue next = CallRunTimers(now);
      if (JS_IsException(next)) {
        const std::string reason = InterruptReasonOr(TakeException(context_));
        if (stop_requested_.load(std::memory_order_relaxed)) {
          return {EventOutcome::kRetryable, "terminated", true};
        }
        return {EventOutcome::kRetryable, "timer execution failed: " + reason, false};
      }
      JS_FreeValue(context_, next);
      const std::string timer_error = TakeTimerError();
      if (!timer_error.empty()) {
        return {EventOutcome::kRetryable, "timer callback failed: " + timer_error, false};
      }
    }
  }

  JobStatus RunJobs(int64_t deadline, size_t* executed, size_t max_jobs) {
    for (;;) {
      if (stop_requested_.load(std::memory_order_relaxed)) return JobStatus::kStop;
      if (NowMillis() >= deadline) return JobStatus::kBudget;
      JS_UpdateStackTop(runtime_);
      JSContext* job_context = nullptr;
      const int result = JS_ExecutePendingJob(runtime_, &job_context);
      if (result < 0) return JobStatus::kException;
      if (result == 0) return JobStatus::kIdle;
      ++(*executed);
      if (*executed > max_jobs) return JobStatus::kBudget;
    }
  }

  int64_t NextTimerDue() {
    JS_UpdateStackTop(runtime_);
    JSValue result = JS_Call(context_, next_timer_due_function_, JS_UNDEFINED, 0, nullptr);
    if (JS_IsException(result)) {
      TakeException(context_);
      return -1;
    }
    int64_t due = -1;
    if (JS_ToInt64(context_, &due, result) < 0) {
      TakeException(context_);
      due = -1;
    }
    JS_FreeValue(context_, result);
    return due;
  }

  JSValue CallRunTimers(int64_t now) {
    JSValue argument = JS_NewInt64(context_, now);
    JSValue result = JS_Call(context_, run_timers_function_, JS_UNDEFINED, 1, &argument);
    JS_FreeValue(context_, argument);
    return result;
  }

  std::string TakeTimerError() {
    JS_UpdateStackTop(runtime_);
    JSValue result =
        JS_Call(context_, take_timer_error_function_, JS_UNDEFINED, 0, nullptr);
    if (JS_IsException(result)) {
      TakeException(context_);
      return {};
    }
    std::string error;
    if (JS_IsString(result)) {
      size_t length = 0;
      const char* text = JS_ToCStringLen(context_, &length, result);
      if (text != nullptr) {
        error = CopyBoundedUtf8(text, length, 512);
        JS_FreeCString(context_, text);
      } else {
        TakeException(context_);
      }
    }
    JS_FreeValue(context_, result);
    return SanitizeReason(error);
  }

  bool WaitForStop(int64_t deadline) {
    std::unique_lock<std::mutex> lock(mutex_);
    while (!stop_requested_.load(std::memory_order_relaxed)) {
      const int64_t now = NowMillis();
      if (now >= deadline) return true;
      condition_.wait_for(lock, std::chrono::milliseconds(deadline - now));
    }
    return false;
  }

  std::string InterruptReasonOr(const std::string& fallback) const {
    const int cause = interrupt_cause_.load(std::memory_order_relaxed);
    if (cause == static_cast<int>(InterruptCause::kBudget)) return "event budget exceeded";
    if (cause == static_cast<int>(InterruptCause::kStop)) return "terminated";
    return fallback;
  }

  bool RemoveGlobal(const char* name) {
    JSValue global = JS_GetGlobalObject(context_);
    if (JS_IsException(global)) {
      TakeException(context_);
      return false;
    }
    JSAtom atom = JS_NewAtom(context_, name);
    if (atom == JS_ATOM_NULL) {
      JS_FreeValue(context_, global);
      TakeException(context_);
      return false;
    }
    const int exists = JS_HasProperty(context_, global, atom);
    if (exists < 0) {
      JS_FreeAtom(context_, atom);
      JS_FreeValue(context_, global);
      TakeException(context_);
      return false;
    }
    if (exists == 0) {
      JS_FreeAtom(context_, atom);
      JS_FreeValue(context_, global);
      return true;
    }
    const int result = JS_DeleteProperty(context_, global, atom, 0);
    JS_FreeAtom(context_, atom);
    JS_FreeValue(context_, global);
    if (result < 0) {
      TakeException(context_);
      return false;
    }
    return result != 0;
  }

  bool InstallPrelude() {
    JSValue global = JS_GetGlobalObject(context_);
    if (JS_IsException(global)) {
      TakeException(context_);
      return false;
    }
    if (JS_SetPropertyStr(context_, global, "__cemNow",
                          JS_NewCFunction(context_, &EngineImpl::NowFunction, "__cemNow", 0)) <
        0) {
      JS_FreeValue(context_, global);
      TakeException(context_);
      return false;
    }
    if (api_dispatcher_ != nullptr && !api_surface_.empty()) {
      JSValue api_host = JS_NewObject(context_);
      if (JS_IsException(api_host)) {
        JS_FreeValue(context_, global);
        TakeException(context_);
        return false;
      }
      if (JS_SetPropertyStr(context_, api_host, "request",
                            JS_NewCFunction(context_, &EngineImpl::ApiRequestFunction,
                                            "__cemApiRequest", 1)) < 0) {
        JS_FreeValue(context_, api_host);
        JS_FreeValue(context_, global);
        TakeException(context_);
        return false;
      }
      if (JS_SetPropertyStr(context_, global, "__cemApiHost", api_host) < 0 ||
          JS_SetPropertyStr(context_, global, "__cemApiSurface",
                            JS_NewStringLen(context_, api_surface_.data(),
                                            api_surface_.size())) < 0) {
        JS_FreeValue(context_, global);
        TakeException(context_);
        return false;
      }
    }
    JS_FreeValue(context_, global);

    JS_UpdateStackTop(runtime_);
    JSValue helpers =
        JS_Eval(context_, kPrelude, sizeof(kPrelude) - 1, "<cem-worker-prelude>",
                JS_EVAL_TYPE_GLOBAL);
    if (JS_IsException(helpers)) {
      TakeException(context_);
      return false;
    }
    dispatch_function_ = JS_GetPropertyStr(context_, helpers, "dispatch");
    next_timer_due_function_ = JS_GetPropertyStr(context_, helpers, "nextTimerDue");
    run_timers_function_ = JS_GetPropertyStr(context_, helpers, "runTimers");
    take_timer_error_function_ = JS_GetPropertyStr(context_, helpers, "takeTimerError");
    JS_FreeValue(context_, helpers);
    if (JS_IsException(dispatch_function_) || JS_IsException(next_timer_due_function_) ||
        JS_IsException(run_timers_function_) || JS_IsException(take_timer_error_function_) ||
        !JS_IsFunction(context_, dispatch_function_) ||
        !JS_IsFunction(context_, next_timer_due_function_) ||
        !JS_IsFunction(context_, run_timers_function_) ||
        !JS_IsFunction(context_, take_timer_error_function_)) {
      TakeException(context_);
      return false;
    }
    return true;
  }

  static void ClearPendingException(JSContext* context) {
    JS_FreeValue(context, JS_GetException(context));
  }

  std::string TakeException(JSContext* context) {
    JSValue exception = JS_GetException(context);
    std::string text;
    if (JS_IsError(exception)) {
      JSValue message = JS_GetPropertyStr(context, exception, "message");
      if (JS_IsException(message)) {
        ClearPendingException(context);
      } else {
        size_t length = 0;
        const char* raw = JS_ToCStringLen(context, &length, message);
        if (raw != nullptr) {
          text = CopyBoundedUtf8(raw, length, 512);
          JS_FreeCString(context, raw);
        } else {
          ClearPendingException(context);
        }
        JS_FreeValue(context, message);
      }
      JSValue stack = JS_GetPropertyStr(context, exception, "stack");
      if (JS_IsException(stack)) {
        ClearPendingException(context);
      } else {
        if (JS_IsString(stack)) {
          size_t length = 0;
          const char* raw = JS_ToCStringLen(context, &length, stack);
          if (raw != nullptr) {
            if (!text.empty() && text.size() < 512) text.append(" | ");
            if (text.size() < 512) {
              text.append(CopyBoundedUtf8(raw, length, 512 - text.size()));
            }
            JS_FreeCString(context, raw);
          } else {
            ClearPendingException(context);
          }
        }
        JS_FreeValue(context, stack);
      }
    } else {
      JSValue string = JS_ToString(context, exception);
      if (JS_IsException(string)) {
        ClearPendingException(context);
      } else {
        size_t length = 0;
        const char* raw = JS_ToCStringLen(context, &length, string);
        if (raw != nullptr) {
          text = CopyBoundedUtf8(raw, length, 512);
          JS_FreeCString(context, raw);
        } else {
          ClearPendingException(context);
        }
        JS_FreeValue(context, string);
      }
    }
    JS_FreeValue(context, exception);
    return SanitizeReason(text.empty() ? "script exception" : text);
  }

  std::string ValueToReason(JSValue value) {
    JSValue string = JS_ToString(context_, value);
    if (JS_IsException(string)) {
      TakeException(context_);
      return {};
    }
    size_t length = 0;
    const char* raw = JS_ToCStringLen(context_, &length, string);
    std::string text;
    if (raw != nullptr) {
      text = CopyBoundedUtf8(raw, length, 512);
      JS_FreeCString(context_, raw);
    } else {
      TakeException(context_);
    }
    JS_FreeValue(context_, string);
    return SanitizeReason(text);
  }

  void Cleanup() noexcept {
    if (context_ != nullptr) {
      const auto release = [this](JSValue* value) {
        if (!JS_IsException(*value)) JS_FreeValue(context_, *value);
        *value = JS_UNDEFINED;
      };
      release(&dispatch_function_);
      release(&next_timer_due_function_);
      release(&run_timers_function_);
      release(&take_timer_error_function_);
      JS_FreeContext(context_);
      context_ = nullptr;
    }
    if (runtime_ != nullptr) {
      JS_FreeRuntime(runtime_);
      runtime_ = nullptr;
    }
  }

  void SetDeadline(int64_t deadline) {
    interrupt_cause_.store(static_cast<int>(InterruptCause::kNone),
                           std::memory_order_relaxed);
    deadline_millis_.store(deadline, std::memory_order_relaxed);
  }

  void ClearDeadline() {
    deadline_millis_.store(-1, std::memory_order_relaxed);
  }

  static int InterruptHandler(JSContext* /*context*/, void* opaque) {
    auto* engine = static_cast<EngineImpl*>(opaque);
    if (engine->stop_requested_.load(std::memory_order_relaxed)) {
      engine->interrupt_cause_.store(static_cast<int>(InterruptCause::kStop),
                                     std::memory_order_relaxed);
      return 1;
    }
    const int64_t deadline = engine->deadline_millis_.load(std::memory_order_relaxed);
    if (deadline >= 0 && NowMillis() >= deadline) {
      engine->interrupt_cause_.store(static_cast<int>(InterruptCause::kBudget),
                                     std::memory_order_relaxed);
      return 1;
    }
    return 0;
  }

  static JSValue ApiRequestFunction(JSContext* context,
                                    JSValueConst /*this_value*/,
                                    int argc,
                                    JSValueConst* argv) {
    auto* engine = static_cast<EngineImpl*>(JS_GetContextOpaque(context));
    if (engine == nullptr || engine->api_dispatcher_ == nullptr) {
      return JS_ThrowInternalError(context, "extension API bridge is unavailable");
    }
    if (argc != 1 || !JS_IsString(argv[0])) {
      return JS_ThrowTypeError(context, "extension API request must be a JSON string");
    }
    size_t request_size = 0;
    const char* request_text = JS_ToCStringLen(context, &request_size, argv[0]);
    if (request_text == nullptr) return JS_EXCEPTION;
    if (request_size > kHardMaxApiRequestBytes) {
      JS_FreeCString(context, request_text);
      // Preserve the same wire error as the owner without crossing JNI/Binder.
      return JS_NewString(context, "{\"error\":\"LIMIT_EXCEEDED\"}");
    }
    if (request_size == 0) {
      JS_FreeCString(context, request_text);
      return JS_ThrowTypeError(context, "extension API request is empty");
    }
    std::string request(request_text, request_size);
    JS_FreeCString(context, request_text);
    if (!IsValidUtf8(request)) {
      return JS_ThrowTypeError(context, "extension API request is not valid UTF-8");
    }

    std::string reply;
    bool dispatched = false;
    try {
      dispatched = engine->api_dispatcher_->DispatchApi(request, &reply);
    } catch (...) {
      dispatched = false;
    }
    if (!dispatched) {
      return JS_ThrowInternalError(context, "extension API request failed");
    }
    if (reply.empty() || reply.size() > kHardMaxApiReplyBytes ||
        !IsValidUtf8(reply)) {
      return JS_ThrowRangeError(context, "extension API reply is invalid or too large");
    }
    return JS_NewStringLen(context, reply.data(), reply.size());
  }

  static JSValue NowFunction(JSContext* context,
                             JSValueConst /*this_val*/,
                             int /*argc*/,
                             JSValueConst* /*argv*/) {
    return JS_NewInt64(context, NowMillis());
  }

  const std::string source_;
  const std::string source_name_;
  const std::shared_ptr<EventSink> sink_;
  const Limits limits_;
  const bool is_module_;
  const std::shared_ptr<ModuleResolver> module_resolver_;
  const std::shared_ptr<ApiDispatcher> api_dispatcher_;
  const std::string api_surface_;
  size_t module_count_ = 0;
  size_t module_graph_bytes_loaded_ = 0;

  std::mutex mutex_;
  std::condition_variable condition_;
  std::deque<PendingEvent> pending_;
  std::thread thread_;
  bool started_ = false;
  bool finished_ = false;
  bool start_reported_ = false;
  std::atomic<bool> stop_requested_{false};
  std::atomic<int> interrupt_cause_{static_cast<int>(InterruptCause::kNone)};
  std::atomic<int64_t> deadline_millis_{-1};
  int64_t idle_work_window_start_millis_ = 0;
  size_t idle_work_in_window_ = 0;

  // Engine-thread-only state.
  JSRuntime* runtime_ = nullptr;
  JSContext* context_ = nullptr;
  JSValue dispatch_function_ = JS_UNDEFINED;
  JSValue next_timer_due_function_ = JS_UNDEFINED;
  JSValue run_timers_function_ = JS_UNDEFINED;
  JSValue take_timer_error_function_ = JS_UNDEFINED;
};

}  // namespace

std::shared_ptr<Engine> CreateEngine(
    std::string source,
    std::string source_name,
    std::shared_ptr<EventSink> sink,
    const Limits& limits,
    std::string* error,
    bool is_module,
    std::shared_ptr<ModuleResolver> module_resolver,
    std::shared_ptr<ApiDispatcher> api_dispatcher,
    std::string api_surface) {
  const auto fail = [error](const char* reason) -> std::shared_ptr<Engine> {
    if (error != nullptr) *error = reason;
    return nullptr;
  };
  if (source.size() > limits.max_source_bytes) {
    return fail("source exceeds the fixed byte limit");
  }
  if (!IsValidUtf8(source)) return fail("source is not valid UTF-8");
  if (source_name.empty() || source_name.size() > limits.max_source_name_bytes) {
    return fail("source name is empty or too long");
  }
  for (const unsigned char byte : source_name) {
    if (byte < 0x20 || byte > 0x7E) return fail("source name must be printable ASCII");
  }
  if (is_module && !IsCanonicalModulePath(source_name)) {
    return fail("module source name must be a canonical package path");
  }
  if (is_module && module_resolver == nullptr) {
    return fail("module resolver is required");
  }
  if (is_module && source.size() > limits.max_module_graph_bytes) {
    return fail("module graph exceeds the fixed byte limit");
  }
  if (api_surface.size() > kHardMaxApiSurfaceBytes) {
    return fail("worker API surface exceeds the fixed byte limit");
  }
  if (!IsValidUtf8(api_surface)) {
    return fail("worker API surface is not valid UTF-8");
  }
  if (!api_surface.empty() && api_dispatcher == nullptr) {
    return fail("worker API dispatcher is required for a non-empty surface");
  }
  if (sink == nullptr) return fail("event sink is required");
  if (limits.memory_limit_bytes == 0 || limits.stack_limit_bytes == 0 ||
      limits.start_budget_millis == 0 || limits.event_budget_millis == 0 ||
      limits.idle_callback_budget_millis == 0 || limits.max_jobs_per_event == 0 ||
      limits.max_pending_events == 0 || limits.max_event_name_bytes == 0 ||
      limits.max_modules == 0 || limits.max_module_graph_bytes == 0) {
    return fail("worker limits must be positive");
  }
  if (limits.max_source_bytes > kHardMaxSourceBytes ||
      limits.max_source_name_bytes > kHardMaxSourceNameBytes ||
      limits.max_event_name_bytes > kHardMaxEventNameBytes ||
      limits.max_event_payload_bytes > kHardMaxEventPayloadBytes ||
      limits.memory_limit_bytes > kHardMemoryLimitBytes ||
      limits.stack_limit_bytes > kHardStackLimitBytes ||
      limits.start_budget_millis > kHardStartBudgetMillis ||
      limits.event_budget_millis > kHardEventBudgetMillis ||
      limits.idle_callback_budget_millis > kHardIdleBudgetMillis ||
      limits.max_jobs_per_event > kHardMaxJobsPerEvent ||
      limits.max_pending_events > kHardMaxPendingEvents ||
      limits.max_modules > kHardMaxModules ||
      limits.max_module_graph_bytes > kHardMaxModuleGraphBytes) {
    return fail("worker limits exceed hard production caps");
  }
  if (error != nullptr) error->clear();
  return std::make_shared<EngineImpl>(std::move(source), std::move(source_name),
                                      std::move(sink), limits, is_module,
                                      std::move(module_resolver),
                                      std::move(api_dispatcher),
                                      std::move(api_surface));
}

}  // namespace cem::worker
