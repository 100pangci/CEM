// Isolated JavaScript worker engine core.
//
// The engine embeds QuickJS-NG in one dedicated native thread per worker. It
// has no JNI dependency, no Android API access, no arbitrary filesystem or
// network access. Script bytes are supplied by the caller. A host may install a
// bounded API surface backed by an injected dispatcher; the engine does not
// choose the methods or authority itself.
//
// Callback contract:
// - All callbacks run on the engine thread, except OnExited which may also run
//   synchronously from Start() when the engine was already terminated.
// - Exactly one of OnStartFailed or OnStarted is reported. OnExited is reported
//   at most once and only after OnStarted (or when Terminate raced Start).
// - Callbacks are never invoked while the engine's internal mutex is held, so
//   the sink may re-enter Deliver()/Terminate() from the callback thread.
// - Terminate() is idempotent, does not join the engine thread, and may be
//   called from any thread.

#ifndef CEM_WORKER_CEM_WORKER_H_
#define CEM_WORKER_CEM_WORKER_H_

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>

namespace cem::worker {

// Hard per-worker bounds. The JNI adapter always uses these values; host tests
// may shrink them to exercise failure paths without changing production limits.
struct Limits {
  size_t max_source_bytes = 2u * 1024u * 1024u;
  size_t max_source_name_bytes = 128u;
  size_t max_event_name_bytes = 512u;
  size_t max_event_payload_bytes = 256u * 1024u;
  size_t memory_limit_bytes = 16u * 1024u * 1024u;
  size_t stack_limit_bytes = 256u * 1024u;
  uint64_t start_budget_millis = 2000u;
  uint64_t event_budget_millis = 8000u;
  uint64_t idle_callback_budget_millis = 1000u;
  size_t max_jobs_per_event = 4096u;
  size_t max_pending_events = 1u;
  size_t max_modules = 128u;  // Includes the module worker entry point.
  // Includes the entry script and every statically imported module.
  size_t max_module_graph_bytes = 2u * 1024u * 1024u;
};

enum class EventOutcome : int {
  kCompleted = 0,
  kRetryable = 1,
  kPermanent = 2,
};

enum class DeliverStatus {
  kAccepted = 0,
  // The event id, name or payload violated a fixed bound. Do not retry.
  kInvalid = 1,
  // The engine is stopping or already finished. The event was not queued.
  kUnavailable = 2,
};

class EventSink {
 public:
  virtual ~EventSink() = default;
  virtual void OnStarted() = 0;
  virtual void OnStartFailed(const std::string& reason) = 0;
  virtual void OnEventSettled(int64_t event_id,
                              EventOutcome outcome,
                              const std::string& reason) = 0;
  virtual void OnExited(const std::string& reason) = 0;
};

class ModuleResolver {
 public:
  virtual ~ModuleResolver() = default;

  // Resolves a canonical extension-relative resource path (for example,
  // "scripts/helper.js"). Implementations must read only the launch's
  // committed resource snapshot and must not perform blocking I/O.
  virtual bool ResolveModule(const std::string& canonical_path,
                             std::string* source) = 0;
};

class ApiDispatcher {
 public:
  virtual ~ApiDispatcher() = default;

  // Dispatches one JSON request from the supplied API surface. Implementations
  // must bound their wait and return a JSON reply no larger than 256 KiB.
  virtual bool DispatchApi(const std::string& request,
                           std::string* reply) = 0;
};

class Engine {
 public:
  virtual ~Engine() = default;

  // Starts the dedicated engine thread. Idempotent. The engine keeps itself
  // alive until the thread has finished, even if the caller drops its handle.
  virtual void Start() = 0;

  // Queues one event. Delivery is serialized by the caller; at most one event
  // may be pending in addition to the event currently being processed.
  virtual DeliverStatus Deliver(int64_t event_id,
                                std::string event_name,
                                std::string payload) = 0;

  // Requests interruption and eventual OnExited. Idempotent, non-blocking.
  virtual void Terminate() = 0;
};

// Returns nullptr and sets |error| for invalid source bytes, source name or
// sink. Source must be strict UTF-8 and within |limits.max_source_bytes|. When
// |is_module| is true, the source name must be a canonical package-relative path
// and |module_resolver| must resolve only resources from the same committed
// package snapshot. When |api_dispatcher| is non-null and |api_surface| is a
// bounded JSON description, the prelude exposes the declared async methods and
// supported synchronous metadata methods, routing requests through the dispatcher.
std::shared_ptr<Engine> CreateEngine(
    std::string source,
    std::string source_name,
    std::shared_ptr<EventSink> sink,
    const Limits& limits,
    std::string* error,
    bool is_module = false,
    std::shared_ptr<ModuleResolver> module_resolver = nullptr,
    std::shared_ptr<ApiDispatcher> api_dispatcher = nullptr,
    std::string api_surface = {});

}  // namespace cem::worker

#endif  // CEM_WORKER_CEM_WORKER_H_
