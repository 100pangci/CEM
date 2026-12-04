// JNI adapter for the isolated QuickJS worker engine.
//
// The adapter exports exactly the five NativeWorkerEngine methods plus
// JNI_OnLoad. QuickJS, the C++ runtime and all internal helpers stay hidden.
// No Android API, filesystem or network object is exposed to JavaScript.

#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include "cem_worker.h"

namespace {

JavaVM* g_vm = nullptr;

constexpr jsize kMaxSourceBytes = 2 * 1024 * 1024;
constexpr jsize kMaxSourceNameBytes = 128;
constexpr jsize kMaxEventNameBytes = 512;
constexpr jsize kMaxEventPayloadBytes = 256 * 1024;
constexpr jsize kMaxApiRequestBytes = 64 * 1024;
constexpr jsize kMaxApiReplyBytes = 256 * 1024;
constexpr jsize kMaxApiSurfaceBytes = 16 * 1024;

class ScopedEnv {
 public:
  ScopedEnv() {
    if (g_vm == nullptr) return;
    jint result = g_vm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
    if (result == JNI_EDETACHED) {
      if (g_vm->AttachCurrentThreadAsDaemon(&env_, nullptr) == JNI_OK) {
        attached_ = true;
      } else {
        env_ = nullptr;
      }
    }
  }

  ~ScopedEnv() {
    if (attached_ && g_vm != nullptr) g_vm->DetachCurrentThread();
  }

  ScopedEnv(const ScopedEnv&) = delete;
  ScopedEnv& operator=(const ScopedEnv&) = delete;

  JNIEnv* env() const { return env_; }

 private:
  JNIEnv* env_ = nullptr;
  bool attached_ = false;
};

// QuickJS produces valid UTF-8. The engine sanitizes and bounds reason strings;
// this decoder additionally replaces malformed sequences so a JNI callback can
// never be crashed by unexpected bytes.
std::u16string DecodeUtf8(const std::string& value) {
  std::u16string result;
  result.reserve(value.size());
  size_t index = 0;
  while (index < value.size()) {
    const unsigned char first = static_cast<unsigned char>(value[index]);
    uint32_t code_point = 0;
    size_t length = 0;
    if (first < 0x80) {
      code_point = first;
      length = 1;
    } else if ((first & 0xE0) == 0xC0) {
      code_point = first & 0x1Fu;
      length = 2;
    } else if ((first & 0xF0) == 0xE0) {
      code_point = first & 0x0Fu;
      length = 3;
    } else if ((first & 0xF8) == 0xF0) {
      code_point = first & 0x07u;
      length = 4;
    } else {
      result.push_back(0xFFFD);
      ++index;
      continue;
    }
    if (index + length > value.size()) {
      result.push_back(0xFFFD);
      break;
    }
    bool valid = true;
    for (size_t offset = 1; offset < length; ++offset) {
      const unsigned char next =
          static_cast<unsigned char>(value[index + offset]);
      if ((next & 0xC0) != 0x80) {
        valid = false;
        break;
      }
      code_point = (code_point << 6) | (next & 0x3Fu);
    }
    const bool overlong = (length == 2 && code_point < 0x80) ||
                          (length == 3 && code_point < 0x800) ||
                          (length == 4 && code_point < 0x10000);
    if (!valid || overlong || code_point > 0x10FFFF ||
        (code_point >= 0xD800 && code_point <= 0xDFFF)) {
      result.push_back(0xFFFD);
      ++index;
      continue;
    }
    if (code_point <= 0xFFFF) {
      result.push_back(static_cast<char16_t>(code_point));
    } else {
      const uint32_t adjusted = code_point - 0x10000;
      result.push_back(static_cast<char16_t>(0xD800 + (adjusted >> 10)));
      result.push_back(static_cast<char16_t>(0xDC00 + (adjusted & 0x3FF)));
    }
    index += length;
  }
  return result;
}

jstring NewStringUtf8(JNIEnv* env,
                      const std::string& value,
                      size_t max_chars = 4096) {
  const std::u16string utf16 = DecodeUtf8(value);
  if (utf16.size() > max_chars) {
    return env->NewString(reinterpret_cast<const jchar*>(utf16.data()),
                          static_cast<jsize>(max_chars));
  }
  return env->NewString(reinterpret_cast<const jchar*>(utf16.data()),
                        static_cast<jsize>(utf16.size()));
}

bool CopyBytes(JNIEnv* env, jbyteArray array, jsize max_bytes, std::string* out);

class JniSink final : public cem::worker::EventSink,
                      public cem::worker::ModuleResolver,
                      public cem::worker::ApiDispatcher {
 public:
  static std::shared_ptr<JniSink> Create(JNIEnv* env,
                                         jobject callback,
                                         std::string* error) {
    if (callback == nullptr) {
      if (error != nullptr) *error = "callback is required";
      return nullptr;
    }
    jclass callback_class = env->GetObjectClass(callback);
    if (callback_class == nullptr) {
      env->ExceptionClear();
      if (error != nullptr) *error = "callback class unavailable";
      return nullptr;
    }
    const jmethodID on_started =
        env->GetMethodID(callback_class, "onStarted", "()V");
    const jmethodID on_start_failed = env->GetMethodID(
        callback_class, "onStartFailed", "(Ljava/lang/String;)V");
    const jmethodID on_event_settled = env->GetMethodID(
        callback_class, "onEventSettled", "(JILjava/lang/String;)V");
    const jmethodID on_exited =
        env->GetMethodID(callback_class, "onExited", "(Ljava/lang/String;)V");
    const jmethodID resolve_module =
        env->GetMethodID(callback_class, "resolveModule", "(Ljava/lang/String;)[B");
    const jmethodID dispatch_api =
        env->GetMethodID(callback_class, "dispatchApi", "(Ljava/lang/String;)[B");
    env->DeleteLocalRef(callback_class);
    if (env->ExceptionCheck() != JNI_FALSE) {
      env->ExceptionClear();
    }
    if (on_started == nullptr || on_start_failed == nullptr ||
        on_event_settled == nullptr || on_exited == nullptr ||
        resolve_module == nullptr || dispatch_api == nullptr) {
      if (error != nullptr) *error = "callback methods unavailable";
      return nullptr;
    }
    jobject global = env->NewGlobalRef(callback);
    if (global == nullptr) {
      if (error != nullptr) *error = "callback global reference failed";
      return nullptr;
    }
    auto sink = std::shared_ptr<JniSink>(new JniSink());
    sink->callback_ = global;
    sink->on_started_ = on_started;
    sink->on_start_failed_ = on_start_failed;
    sink->on_event_settled_ = on_event_settled;
    sink->on_exited_ = on_exited;
    sink->resolve_module_ = resolve_module;
    sink->dispatch_api_ = dispatch_api;
    if (error != nullptr) error->clear();
    return sink;
  }

  ~JniSink() override {
    if (callback_ == nullptr) return;
    ScopedEnv scoped;
    if (scoped.env() != nullptr) {
      scoped.env()->DeleteGlobalRef(callback_);
    }
    callback_ = nullptr;
  }

  JniSink(const JniSink&) = delete;
  JniSink& operator=(const JniSink&) = delete;

  void OnStarted() override {
    ScopedEnv scoped;
    if (scoped.env() == nullptr) return;
    scoped.env()->CallVoidMethod(callback_, on_started_);
    ClearException(scoped.env());
  }

  void OnStartFailed(const std::string& reason) override {
    ScopedEnv scoped;
    if (scoped.env() == nullptr) return;
    jstring text = NewStringUtf8(scoped.env(), reason);
    scoped.env()->CallVoidMethod(callback_, on_start_failed_, text);
    if (text != nullptr) scoped.env()->DeleteLocalRef(text);
    ClearException(scoped.env());
  }

  void OnEventSettled(int64_t event_id,
                      cem::worker::EventOutcome outcome,
                      const std::string& reason) override {
    ScopedEnv scoped;
    if (scoped.env() == nullptr) return;
    jstring text = NewStringUtf8(scoped.env(), reason);
    scoped.env()->CallVoidMethod(callback_, on_event_settled_,
                                 static_cast<jlong>(event_id),
                                 static_cast<jint>(outcome), text);
    if (text != nullptr) scoped.env()->DeleteLocalRef(text);
    ClearException(scoped.env());
  }

  void OnExited(const std::string& reason) override {
    ScopedEnv scoped;
    if (scoped.env() == nullptr) return;
    jstring text = NewStringUtf8(scoped.env(), reason);
    scoped.env()->CallVoidMethod(callback_, on_exited_, text);
    if (text != nullptr) scoped.env()->DeleteLocalRef(text);
    ClearException(scoped.env());
  }

  bool ResolveModule(const std::string& canonical_path,
                     std::string* source) override;
  bool DispatchApi(const std::string& request,
                   std::string* reply) override {
    if (reply == nullptr || request.empty() ||
        request.size() > static_cast<size_t>(kMaxApiRequestBytes)) {
      return false;
    }
    ScopedEnv scoped;
    JNIEnv* env = scoped.env();
    if (env == nullptr) return false;
    jstring text = NewStringUtf8(env, request, kMaxApiRequestBytes);
    if (text == nullptr) {
      ClearException(env);
      return false;
    }
    auto bytes = static_cast<jbyteArray>(
        env->CallObjectMethod(callback_, dispatch_api_, text));
    env->DeleteLocalRef(text);
    if (env->ExceptionCheck() != JNI_FALSE) {
      env->ExceptionClear();
      if (bytes != nullptr) env->DeleteLocalRef(bytes);
      return false;
    }
    if (bytes == nullptr) return false;
    const bool copied = CopyBytes(env, bytes, kMaxApiReplyBytes, reply);
    env->DeleteLocalRef(bytes);
    ClearException(env);
    return copied;
  }

 private:
  JniSink() = default;

  static void ClearException(JNIEnv* env) {
    if (env->ExceptionCheck() != JNI_FALSE) env->ExceptionClear();
  }

  jobject callback_ = nullptr;
  jmethodID on_started_ = nullptr;
  jmethodID on_start_failed_ = nullptr;
  jmethodID on_event_settled_ = nullptr;
  jmethodID on_exited_ = nullptr;
  jmethodID resolve_module_ = nullptr;
  jmethodID dispatch_api_ = nullptr;
};

struct NativeHandle {
  std::shared_ptr<cem::worker::Engine> engine;
};

NativeHandle* FromHandle(jlong handle) {
  return reinterpret_cast<NativeHandle*>(static_cast<intptr_t>(handle));
}

bool CopyBytes(JNIEnv* env,
               jbyteArray array,
               jsize max_bytes,
               std::string* out) {
  if (array == nullptr) return false;
  const jsize size = env->GetArrayLength(array);
  if (size < 0 || size > max_bytes) return false;
  out->resize(static_cast<size_t>(size));
  if (size > 0) {
    env->GetByteArrayRegion(array, 0, size,
                            reinterpret_cast<jbyte*>(out->data()));
    if (env->ExceptionCheck() != JNI_FALSE) {
      env->ExceptionClear();
      return false;
    }
  }
  return true;
}

bool JniSink::ResolveModule(const std::string& canonical_path,
                            std::string* source) {
  if (source == nullptr || canonical_path.empty() ||
      canonical_path.size() > kMaxSourceNameBytes) {
    return false;
  }
  for (const unsigned char byte : canonical_path) {
    if (byte < 0x21 || byte > 0x7E) return false;
  }

  ScopedEnv scoped;
  JNIEnv* env = scoped.env();
  if (env == nullptr) return false;
  jstring path = NewStringUtf8(env, canonical_path);
  if (path == nullptr) {
    ClearException(env);
    return false;
  }
  auto bytes = static_cast<jbyteArray>(
      env->CallObjectMethod(callback_, resolve_module_, path));
  env->DeleteLocalRef(path);
  if (env->ExceptionCheck() != JNI_FALSE) {
    env->ExceptionClear();
    if (bytes != nullptr) env->DeleteLocalRef(bytes);
    return false;
  }
  if (bytes == nullptr) return false;

  const bool copied = CopyBytes(env, bytes, kMaxSourceBytes, source);
  env->DeleteLocalRef(bytes);
  ClearException(env);
  return copied;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
  g_vm = vm;
  return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_cem_runtime_worker_NativeWorkerEngine_nativeCreate(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray source,
    jbyteArray source_name,
    jboolean is_module,
    jbyteArray api_surface_bytes,
    jobject callback) {
  try {
    std::string script;
    std::string name;
    std::string api_surface;
    if (!CopyBytes(env, source, kMaxSourceBytes, &script)) return 0;
    if (!CopyBytes(env, source_name, kMaxSourceNameBytes, &name)) return 0;
    if (!CopyBytes(env, api_surface_bytes, kMaxApiSurfaceBytes, &api_surface)) return 0;
    if (name.empty()) return 0;
    std::string error;
    std::shared_ptr<JniSink> sink = JniSink::Create(env, callback, &error);
    if (sink == nullptr) return 0;
    std::shared_ptr<cem::worker::ModuleResolver> module_resolver = sink;
    std::shared_ptr<cem::worker::ApiDispatcher> api_dispatcher =
        api_surface.empty() ? nullptr : sink;
    std::shared_ptr<cem::worker::Engine> engine = cem::worker::CreateEngine(
        std::move(script), std::move(name), std::move(sink),
        cem::worker::Limits(), &error, is_module != JNI_FALSE,
        std::move(module_resolver), std::move(api_dispatcher),
        std::move(api_surface));
    if (engine == nullptr) return 0;
    auto* handle = new (std::nothrow) NativeHandle();
    if (handle == nullptr) return 0;
    handle->engine = std::move(engine);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(handle));
  } catch (...) {
    return 0;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cem_runtime_worker_NativeWorkerEngine_nativeStart(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
  try {
    NativeHandle* native = FromHandle(handle);
    if (native != nullptr && native->engine != nullptr) {
      native->engine->Start();
    }
  } catch (...) {
  }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_cem_runtime_worker_NativeWorkerEngine_nativeDeliver(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jlong event_id,
    jbyteArray event_name,
    jbyteArray payload) {
  try {
    NativeHandle* native = FromHandle(handle);
    if (native == nullptr || native->engine == nullptr) return 2;
    std::string name;
    std::string data;
    if (!CopyBytes(env, event_name, kMaxEventNameBytes, &name)) return 1;
    if (!CopyBytes(env, payload, kMaxEventPayloadBytes, &data)) return 1;
    const cem::worker::DeliverStatus status =
        native->engine->Deliver(static_cast<int64_t>(event_id), std::move(name),
                                std::move(data));
    return static_cast<jint>(status);
  } catch (...) {
    return 2;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cem_runtime_worker_NativeWorkerEngine_nativeTerminate(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
  try {
    NativeHandle* native = FromHandle(handle);
    if (native != nullptr && native->engine != nullptr) {
      native->engine->Terminate();
    }
  } catch (...) {
  }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cem_runtime_worker_NativeWorkerEngine_nativeRelease(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
  try {
    delete FromHandle(handle);
  } catch (...) {
  }
}
