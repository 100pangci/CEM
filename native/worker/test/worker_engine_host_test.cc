// Host conformance tests for the isolated QuickJS worker engine.
//
// These tests drive cem_worker_core directly. They do not need JNI, Android,
// Chrome, Gradle, a device or network access. Every test uses fixed, small
// budgets and fails on timeout instead of hanging.

#include "cem_worker.h"

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {

using cem::worker::DeliverStatus;
using cem::worker::Engine;
using cem::worker::EventOutcome;
using cem::worker::EventSink;
using cem::worker::Limits;
using cem::worker::ModuleResolver;

int g_failures = 0;

#define REQUIRE(condition)                                                     \
  do {                                                                         \
    if (!(condition)) {                                                        \
      std::printf("  FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);       \
      ++g_failures;                                                            \
      return;                                                                  \
    }                                                                          \
  } while (false)

struct Settle {
  int64_t id = 0;
  EventOutcome outcome = EventOutcome::kRetryable;
  std::string reason;
};

class Recorder final : public EventSink {
 public:
  void OnStarted() override {
    std::lock_guard<std::mutex> lock(mutex_);
    started_ = true;
    condition_.notify_all();
  }

  void OnStartFailed(const std::string& reason) override {
    std::lock_guard<std::mutex> lock(mutex_);
    start_failed_ = true;
    start_failure_ = reason;
    condition_.notify_all();
  }

  void OnEventSettled(int64_t event_id,
                      EventOutcome outcome,
                      const std::string& reason) override {
    std::function<void(int64_t)> hook;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      settles_.push_back({event_id, outcome, reason});
      hook = on_settle_;
      condition_.notify_all();
    }
    if (hook) hook(event_id);
  }

  void OnExited(const std::string& reason) override {
    std::lock_guard<std::mutex> lock(mutex_);
    exited_ = true;
    exit_reason_ = reason;
    condition_.notify_all();
  }

  bool WaitStarted(int timeout_ms) {
    return WaitFor([this] { return started_; }, timeout_ms);
  }

  bool WaitStartFailed(int timeout_ms) {
    return WaitFor([this] { return start_failed_; }, timeout_ms);
  }

  bool WaitExited(int timeout_ms) {
    return WaitFor([this] { return exited_; }, timeout_ms);
  }

  bool WaitSettled(int64_t id, int timeout_ms) {
    return WaitFor(
        [this, id] {
          for (const Settle& settle : settles_) {
            if (settle.id == id) return true;
          }
          return false;
        },
        timeout_ms);
  }

  const Settle* Find(int64_t id) {
    std::lock_guard<std::mutex> lock(mutex_);
    for (const Settle& settle : settles_) {
      if (settle.id == id) return &settle;
    }
    return nullptr;
  }

  size_t SettleCount() {
    std::lock_guard<std::mutex> lock(mutex_);
    return settles_.size();
  }

  bool started() {
    std::lock_guard<std::mutex> lock(mutex_);
    return started_;
  }

  bool start_failed() {
    std::lock_guard<std::mutex> lock(mutex_);
    return start_failed_;
  }

  std::string start_failure() {
    std::lock_guard<std::mutex> lock(mutex_);
    return start_failure_;
  }

  std::string exit_reason() {
    std::lock_guard<std::mutex> lock(mutex_);
    return exit_reason_;
  }

  void set_on_settle(std::function<void(int64_t)> hook) {
    std::lock_guard<std::mutex> lock(mutex_);
    on_settle_ = std::move(hook);
  }

 private:
  bool WaitFor(const std::function<bool()>& predicate, int timeout_ms) {
    std::unique_lock<std::mutex> lock(mutex_);
    return condition_.wait_for(lock, std::chrono::milliseconds(timeout_ms),
                               predicate);
  }

  std::mutex mutex_;
  std::condition_variable condition_;
  bool started_ = false;
  bool start_failed_ = false;
  bool exited_ = false;
  std::string start_failure_;
  std::string exit_reason_;
  std::vector<Settle> settles_;
  std::function<void(int64_t)> on_settle_;
};

class TestModuleResolver final : public ModuleResolver {
 public:
  bool ResolveModule(const std::string& canonical_path,
                     std::string* source) override {
    calls.push_back(canonical_path);
    if (delay_millis > 0) {
      std::this_thread::sleep_for(std::chrono::milliseconds(delay_millis));
    }
    const auto found = sources.find(canonical_path);
    if (found == sources.end()) return false;
    *source = found->second;
    return true;
  }

  std::unordered_map<std::string, std::string> sources;
  std::vector<std::string> calls;
  int delay_millis = 0;
};

struct Session {
  std::shared_ptr<Recorder> sink = std::make_shared<Recorder>();
  std::shared_ptr<Engine> engine;
};

bool Create(Session* session,
            const std::string& source,
            const Limits& limits,
            std::string* error,
            bool is_module = false,
            std::shared_ptr<ModuleResolver> module_resolver = nullptr,
            const std::string& source_name = "worker.js") {
  session->engine = cem::worker::CreateEngine(source, source_name, session->sink,
                                              limits, error, is_module,
                                              std::move(module_resolver));
  return session->engine != nullptr;
}

bool CreateAndStart(Session* session,
                    const std::string& source,
                    const Limits& limits,
                    std::string* error,
                    bool is_module = false,
                    std::shared_ptr<ModuleResolver> module_resolver = nullptr,
                    const std::string& source_name = "worker.js") {
  if (!Create(session, source, limits, error, is_module,
              std::move(module_resolver), source_name)) {
    return false;
  }
  session->engine->Start();
  return true;
}

void Shutdown(Session* session) {
  session->engine->Terminate();
  if (session->sink->started()) {
    session->sink->WaitExited(3000);
  }
}

Limits FastLimits() {
  Limits limits;
  limits.start_budget_millis = 1000;
  limits.event_budget_millis = 2000;
  limits.idle_callback_budget_millis = 500;
  return limits;
}

void TestBasicDispatch() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('ping', function (event) {
      if (event.type !== 'ping') throw new Error('wrong type');
      if (event.data !== 'hello') throw new Error('wrong data');
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(41, "ping", "hello") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(41, 3000));
  const Settle* settle = session.sink->Find(41);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestSynchronousRuntimeMetadata() {
  class MetadataDispatcher final : public cem::worker::ApiDispatcher {
   public:
    bool DispatchApi(const std::string& request, std::string* reply) override {
      if (request == R"({"method":"runtime.getManifest","args":[]})") {
        *reply = R"({"value":{"version":"2","background":{"service_worker":"worker.js"}}})";
        return true;
      }
      if (request == R"({"method":"runtime.getVersion","args":[]})") {
        *reply = R"({"value":"2"})";
        return true;
      }
      return false;
    }
  };

  Session session;
  std::string error;
  session.engine = cem::worker::CreateEngine(R"JS(
    const runtime = chrome.runtime;
    if (runtime.id !== 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' || browser.runtime !== runtime) {
      throw new Error('launch identity mismatch');
    }
    if (runtime.getVersion() !== '2' || typeof runtime.getURL !== 'undefined') {
      throw new Error('unexpected runtime API surface');
    }
    const manifest = runtime.getManifest();
    manifest.background.service_worker = 'changed';
    if (runtime.getManifest().background.service_worker !== 'worker.js') {
      throw new Error('manifest not copied');
    }
    let rejected = false;
    try { runtime.getManifest('unexpected'); }
    catch (error) { rejected = error instanceof TypeError; }
    if (!rejected) throw new Error('invalid arguments accepted');
  )JS", "worker.js", session.sink, FastLimits(), &error, false, nullptr,
      std::make_shared<MetadataDispatcher>(),
      R"({"extensionId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","synchronous":["runtime.getManifest","runtime.getVersion","runtime.getURL"]})");
  REQUIRE(session.engine != nullptr);
  session.engine->Start();
  REQUIRE(session.sink->WaitStarted(3000));
  Shutdown(&session);
}

void TestOnMessageAndPersistence() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    globalThis.__count = 0;
    self.onmessage = function (event) {
      if (event.data !== 'first' && event.data !== 'second') throw new Error('bad data');
      globalThis.__count += 1;
      if (globalThis.__count > 2) throw new Error('state leaked');
    };
    self.addEventListener('count', function (event) {
      if (globalThis.__count !== 2) throw new Error('missing state: ' + globalThis.__count);
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(1, "message", "first") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(1, 3000));
  REQUIRE(session.engine->Deliver(2, "message", "second") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(2, 3000));
  REQUIRE(session.engine->Deliver(3, "count", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(3, 3000));
  REQUIRE(session.sink->Find(3)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestMissingListenerIsPermanent() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "self.addEventListener('known', function () {});",
                         limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(7, "unknown", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(7, 3000));
  const Settle* settle = session.sink->Find(7);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kPermanent);
  REQUIRE(settle->reason.find("no listener") != std::string::npos);
  Shutdown(&session);
}

void TestThrownListenerIsRetryable() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('boom', function () { throw new Error('listener failed'); });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(8, "boom", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(8, 3000));
  const Settle* settle = session.sink->Find(8);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.find("listener failed") != std::string::npos);
  Shutdown(&session);
}

void TestAsyncTimersAndMicrotasks() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('async', function (event) {
      return new Promise(function (resolve) {
        queueMicrotask(function () {
          setTimeout(function () {
            if (event.data !== 'payload') throw new Error('bad payload');
            resolve();
          }, 15);
        });
      });
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(9, "async", "payload") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(9, 3000));
  REQUIRE(session.sink->Find(9)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestSyntaxErrorFailsStart() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "function ( {", limits, &error));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(!session.sink->started());
  REQUIRE(session.sink->start_failure().find("script error") != std::string::npos);
  session.engine->Terminate();
}

void TestStartupBudget() {
  Limits limits = FastLimits();
  limits.start_budget_millis = 150;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "for (;;) {}", limits, &error));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(session.sink->start_failure().find("startup budget") != std::string::npos);
  session.engine->Terminate();
}

void TestEventBudget() {
  Limits limits = FastLimits();
  limits.event_budget_millis = 150;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('spin', function () { for (;;) {} });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(10, "spin", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(10, 3000));
  const Settle* settle = session.sink->Find(10);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.find("budget") != std::string::npos);
  Shutdown(&session);
}

void TestTerminateDuringEvent() {
  Limits limits = FastLimits();
  limits.event_budget_millis = 8000;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('spin', function () { for (;;) {} });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(11, "spin", "") == DeliverStatus::kAccepted);
  std::this_thread::sleep_for(std::chrono::milliseconds(50));
  const auto begin = std::chrono::steady_clock::now();
  session.engine->Terminate();
  REQUIRE(session.sink->WaitExited(3000));
  const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                           std::chrono::steady_clock::now() - begin)
                           .count();
  REQUIRE(elapsed < 2000);
  REQUIRE(session.sink->SettleCount() == 0);
}

void TestMicrotaskBudget() {
  Limits limits = FastLimits();
  limits.max_jobs_per_event = 64;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('chain', function () {
      function again() { Promise.resolve().then(again); }
      again();
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(12, "chain", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(12, 3000));
  const Settle* settle = session.sink->Find(12);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.find("microtask") != std::string::npos);
  Shutdown(&session);
}

void TestTimerLimit() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('timers', function () {
      for (let i = 0; i < 1000; i++) setTimeout(function () {}, 1);
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(13, "timers", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(13, 3000));
  const Settle* settle = session.sink->Find(13);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.find("timer limit") != std::string::npos);
  Shutdown(&session);
}

void TestNoAmbientPrivileges() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('ambient', function () {
      const forbidden = [
        'fetch', 'XMLHttpRequest', 'WebSocket', 'EventSource', 'importScripts',
        'require', 'process', 'std', 'os', 'chrome', 'browser', 'Android',
        'localStorage', 'sessionStorage', 'indexedDB', 'crypto', 'Deno', 'Worker',
        'SharedWorker', 'SharedArrayBuffer', 'Atomics', 'BroadcastChannel', 'navigator', 'location', 'document',
        'window', 'import', 'module', 'Buffer', 'setImmediate', '__cemNow',
        '__cemDispatch', '__cemNextTimerDue', '__cemRunTimers', '__cemTakeTimerError'
      ];
      for (const name of forbidden) {
        if (typeof globalThis[name] !== 'undefined') throw new Error('exposed ' + name);
      }
      if (self !== globalThis) throw new Error('self is not globalThis');
      if (typeof setTimeout !== 'function') throw new Error('missing timer');
      if (typeof queueMicrotask !== 'function') throw new Error('missing microtask');
      if (typeof console.log !== 'function') throw new Error('missing console');
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(14, "ambient", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(14, 3000));
  const Settle* settle = session.sink->Find(14);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestEnginesAreIsolated() {
  Limits limits = FastLimits();
  Session first;
  Session second;
  std::string error;
  REQUIRE(CreateAndStart(&first, R"JS(
    globalThis.__leak = 7;
    self.addEventListener('write', function () {});
  )JS", limits, &error));
  REQUIRE(CreateAndStart(&second, R"JS(
    self.addEventListener('read', function () {
      if (typeof globalThis.__leak !== 'undefined') throw new Error('cross-worker leak');
    });
  )JS", limits, &error));
  REQUIRE(first.sink->WaitStarted(3000));
  REQUIRE(second.sink->WaitStarted(3000));
  REQUIRE(first.engine->Deliver(15, "write", "") == DeliverStatus::kAccepted);
  REQUIRE(first.sink->WaitSettled(15, 3000));
  REQUIRE(second.engine->Deliver(16, "read", "") == DeliverStatus::kAccepted);
  REQUIRE(second.sink->WaitSettled(16, 3000));
  REQUIRE(second.sink->Find(16)->outcome == EventOutcome::kCompleted);
  Shutdown(&first);
  Shutdown(&second);
}

void TestInvalidSourceRejected() {
  Session session;
  std::string error;
  const std::string invalid_utf8 = std::string("\xC3\x28", 2);
  REQUIRE(!Create(&session, invalid_utf8, FastLimits(), &error));
  REQUIRE(!error.empty());

  Limits small = FastLimits();
  small.max_source_bytes = 8;
  REQUIRE(!Create(&session, "0123456789", small, &error));
  REQUIRE(!error.empty());
}

void TestInvalidEventRejected() {
  Limits limits = FastLimits();
  limits.max_event_payload_bytes = 8;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('ok', function () {});
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(0, "ok", "") == DeliverStatus::kInvalid);
  REQUIRE(session.engine->Deliver(17, "", "") == DeliverStatus::kInvalid);
  REQUIRE(session.engine->Deliver(18, "bad\nname", "") == DeliverStatus::kInvalid);
  REQUIRE(session.engine->Deliver(19, "ok", std::string("\xC3\x28", 2)) ==
          DeliverStatus::kInvalid);
  REQUIRE(session.engine->Deliver(20, "ok", "123456789") == DeliverStatus::kInvalid);
  Shutdown(&session);
}

void TestReentrantDeliver() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('first', function () {});
    self.addEventListener('second', function () {});
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  session.sink->set_on_settle([&session](int64_t id) {
    if (id == 21) {
      const DeliverStatus status = session.engine->Deliver(22, "second", "");
      if (status != DeliverStatus::kAccepted) {
        std::printf("  reentrant deliver rejected: %d\n", static_cast<int>(status));
        ++g_failures;
      }
    }
  });
  REQUIRE(session.engine->Deliver(21, "first", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(21, 3000));
  REQUIRE(session.sink->WaitSettled(22, 3000));
  REQUIRE(session.sink->Find(22)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestUnicodePayload() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('unicode', function (event) {
      if (event.data !== '你好🙂') throw new Error('bad unicode');
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  const std::string payload = "\xE4\xBD\xA0\xE5\xA5\xBD\xF0\x9F\x99\x82";
  REQUIRE(session.engine->Deliver(23, "unicode", payload) == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(23, 3000));
  REQUIRE(session.sink->Find(23)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestIdleTimerRateLimit() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    for (let i = 0; i < 128; i++) {
      setInterval(function () {
        for (let j = 0; j < 16; j++) queueMicrotask(function () {});
      }, 1);
    }
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.sink->WaitExited(3000));
  REQUIRE(session.sink->exit_reason().find("idle execution budget") !=
          std::string::npos);
}

void TestIdleTimerRunsBetweenEvents() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    setTimeout(function () { globalThis.__idleFired = true; }, 10);
    self.addEventListener('check', function () {
      if (globalThis.__idleFired !== true) throw new Error('idle timer did not run');
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  std::this_thread::sleep_for(std::chrono::milliseconds(100));
  REQUIRE(session.engine->Deliver(24, "check", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(24, 3000));
  REQUIRE(session.sink->Find(24)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestStaticModuleGraph() {
  Limits limits = FastLimits();
  auto resolver = std::make_shared<TestModuleResolver>();
  resolver->sources["scripts/lib/register.js"] = R"JS(
    import { expected } from '../expected.js';
    export function install() {
      self.addEventListener('ping', function (event) {
        if (event.data !== expected) throw new Error('bad imported value');
      });
    }
  )JS";
  resolver->sources["scripts/expected.js"] =
      "export const expected = 'hello';";
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session,
                         "import { install } from './lib/register.js'; await Promise.resolve(); install();",
                         limits, &error, true, resolver, "scripts/worker.js"));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(resolver->calls.size() == 2);
  REQUIRE(session.engine->Deliver(28, "ping", "hello") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(28, 3000));
  REQUIRE(session.sink->Find(28)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestModulePathCannotEscapePackage() {
  Limits limits = FastLimits();
  auto resolver = std::make_shared<TestModuleResolver>();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "import '../../outside.js';", limits, &error,
                         true, resolver, "scripts/worker.js"));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(session.sink->start_failure().find("package") != std::string::npos);
  REQUIRE(resolver->calls.empty());
  session.engine->Terminate();
}

void TestModuleCountBudget() {
  Limits limits = FastLimits();
  limits.max_modules = 2;
  auto resolver = std::make_shared<TestModuleResolver>();
  resolver->sources["a.js"] = "export const a = 1;";
  resolver->sources["b.js"] = "export const b = 2;";
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session,
                         "import './a.js'; import './b.js';", limits, &error,
                         true, resolver));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(session.sink->start_failure().find("module count budget") !=
          std::string::npos);
  REQUIRE(resolver->calls.size() == 1);
  session.engine->Terminate();
}

void TestModuleGraphByteBudget() {
  Limits limits = FastLimits();
  limits.max_module_graph_bytes = 96;
  auto resolver = std::make_shared<TestModuleResolver>();
  resolver->sources["large.js"] =
      "export const text = '" + std::string(96, 'x') + "';";
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "import './large.js';", limits, &error,
                         true, resolver));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(session.sink->start_failure().find("module graph byte budget") !=
          std::string::npos);
  session.engine->Terminate();
}

void TestModuleResolutionUsesStartupBudget() {
  Limits limits = FastLimits();
  limits.start_budget_millis = 100;
  auto resolver = std::make_shared<TestModuleResolver>();
  resolver->sources["delayed.js"] = "export const ready = true;";
  resolver->delay_millis = 150;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, "import './delayed.js';", limits, &error,
                         true, resolver));
  REQUIRE(session.sink->WaitStartFailed(3000));
  REQUIRE(session.sink->start_failure().find("startup budget exceeded") !=
          std::string::npos);
  REQUIRE(resolver->calls.size() == 1);
  session.engine->Terminate();
}

void TestDynamicImportIsRejected() {
  Limits limits = FastLimits();
  auto resolver = std::make_shared<TestModuleResolver>();
  resolver->sources["later.js"] = "export const value = 1;";
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('dynamic', function () {
      return import('./later.js');
    });
  )JS", limits, &error, true, resolver));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(29, "dynamic", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(29, 3000));
  const Settle* settle = session.sink->Find(29);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.find("dynamic import is unsupported") !=
          std::string::npos);
  REQUIRE(resolver->calls.empty());
  Shutdown(&session);
}

void TestConsoleIsBounded() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('log', function () {
      const text = 'x'.repeat(10000);
      for (let i = 0; i < 100; i++) console.log(text);
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(25, "log", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(25, 3000));
  REQUIRE(session.sink->Find(25)->outcome == EventOutcome::kCompleted);
  Shutdown(&session);
}

void TestMemoryLimit() {
  Limits limits = FastLimits();
  limits.memory_limit_bytes = 4u * 1024u * 1024u;
  limits.event_budget_millis = 4000;
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('allocate', function () {
      const keep = [];
      for (;;) keep.push(new Array(10000).fill(1.5));
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(26, "allocate", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(26, 5000));
  const Settle* settle = session.sink->Find(26);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(!settle->reason.empty());
  Shutdown(&session);
}

void TestWorkerHardCapsCannotBeRaised() {
  Session session;
  std::string error;
  Limits limits = FastLimits();
  limits.memory_limit_bytes = 16u * 1024u * 1024u + 1u;
  REQUIRE(!Create(&session, "", limits, &error));
  REQUIRE(error.find("hard production caps") != std::string::npos);

  limits = FastLimits();
  limits.max_event_payload_bytes = 256u * 1024u + 1u;
  REQUIRE(!Create(&session, "", limits, &error));
  REQUIRE(error.find("hard production caps") != std::string::npos);

  limits = FastLimits();
  limits.max_pending_events = 2;
  REQUIRE(!Create(&session, "", limits, &error));
  REQUIRE(error.find("hard production caps") != std::string::npos);

  limits = FastLimits();
  limits.max_modules = 128 + 1;
  REQUIRE(!Create(&session, "", limits, &error));
  REQUIRE(error.find("hard production caps") != std::string::npos);

  limits = FastLimits();
  limits.max_module_graph_bytes = 2u * 1024u * 1024u + 1u;
  REQUIRE(!Create(&session, "", limits, &error));
  REQUIRE(error.find("hard production caps") != std::string::npos);
}

void TestErrorReasonsAreBounded() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(CreateAndStart(&session, R"JS(
    self.addEventListener('large-error', function () {
      throw new Error('x'.repeat(100000));
    });
  )JS", limits, &error));
  REQUIRE(session.sink->WaitStarted(3000));
  REQUIRE(session.engine->Deliver(27, "large-error", "") == DeliverStatus::kAccepted);
  REQUIRE(session.sink->WaitSettled(27, 3000));
  const Settle* settle = session.sink->Find(27);
  REQUIRE(settle != nullptr);
  REQUIRE(settle->outcome == EventOutcome::kRetryable);
  REQUIRE(settle->reason.size() <= 512);
  Shutdown(&session);
}

void TestTerminateBeforeStart() {
  Limits limits = FastLimits();
  Session session;
  std::string error;
  REQUIRE(Create(&session, "self.addEventListener('x', function () {});", limits, &error));
  session.engine->Terminate();
  session.engine->Start();
  REQUIRE(session.sink->WaitExited(3000));
  REQUIRE(!session.sink->started());
  REQUIRE(!session.sink->start_failed());
}

struct TestCase {
  const char* name;
  void (*run)();
};

}  // namespace

int main() {
  const TestCase tests[] = {
      {"basic_dispatch", TestBasicDispatch},
      {"synchronous_runtime_metadata", TestSynchronousRuntimeMetadata},
      {"onmessage_and_persistence", TestOnMessageAndPersistence},
      {"missing_listener_is_permanent", TestMissingListenerIsPermanent},
      {"thrown_listener_is_retryable", TestThrownListenerIsRetryable},
      {"async_timers_and_microtasks", TestAsyncTimersAndMicrotasks},
      {"syntax_error_fails_start", TestSyntaxErrorFailsStart},
      {"startup_budget", TestStartupBudget},
      {"event_budget", TestEventBudget},
      {"terminate_during_event", TestTerminateDuringEvent},
      {"microtask_budget", TestMicrotaskBudget},
      {"timer_limit", TestTimerLimit},
      {"no_ambient_privileges", TestNoAmbientPrivileges},
      {"engines_are_isolated", TestEnginesAreIsolated},
      {"invalid_source_rejected", TestInvalidSourceRejected},
      {"invalid_event_rejected", TestInvalidEventRejected},
      {"reentrant_deliver", TestReentrantDeliver},
      {"unicode_payload", TestUnicodePayload},
      {"idle_timer_rate_limit", TestIdleTimerRateLimit},
      {"idle_timer_runs_between_events", TestIdleTimerRunsBetweenEvents},
      {"static_module_graph", TestStaticModuleGraph},
      {"module_path_cannot_escape_package", TestModulePathCannotEscapePackage},
      {"module_count_budget", TestModuleCountBudget},
      {"module_graph_byte_budget", TestModuleGraphByteBudget},
      {"module_resolution_uses_startup_budget", TestModuleResolutionUsesStartupBudget},
      {"dynamic_import_is_rejected", TestDynamicImportIsRejected},
      {"console_is_bounded", TestConsoleIsBounded},
      {"memory_limit", TestMemoryLimit},
      {"hard_caps_cannot_be_raised", TestWorkerHardCapsCannotBeRaised},
      {"error_reasons_are_bounded", TestErrorReasonsAreBounded},
      {"terminate_before_start", TestTerminateBeforeStart},
  };

  for (const TestCase& test : tests) {
    std::printf("[ RUN  ] %s\n", test.name);
    const int before = g_failures;
    test.run();
    if (g_failures == before) {
      std::printf("[ PASS ] %s\n", test.name);
    } else {
      std::printf("[ FAIL ] %s\n", test.name);
    }
  }
  if (g_failures != 0) {
    std::printf("%d worker host test failure(s)\n", g_failures);
    return 1;
  }
  std::printf("worker host tests: PASS\n");
  return 0;
}
