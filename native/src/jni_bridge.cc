// JNI adapter for the independently built Chromium CRX ID slice.
// This is an optional producer/validator of extension IDs. It does not load
// Chromium, call private browser ABIs, or grant extension execution.
#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "base/containers/span.h"
#include "components/crx_file/id_util.h"

namespace {

constexpr jsize kMaxInputBytes = 1024 * 1024;
constexpr jsize kMaxIdChars = 128;

bool CopyAsciiString(JNIEnv* env, jstring value, std::string* out) {
  if (value == nullptr) {
    return false;
  }
  const jsize length = env->GetStringLength(value);
  if (length < 0 || length > kMaxIdChars) {
    return false;
  }
  std::vector<jchar> chars(static_cast<size_t>(length));
  if (length > 0) {
    env->GetStringRegion(value, 0, length, chars.data());
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return false;
    }
  }
  out->clear();
  out->reserve(static_cast<size_t>(length));
  for (jchar c : chars) {
    if (c == 0 || c > 0x7f) {
      return false;
    }
    out->push_back(static_cast<char>(c));
  }
  return true;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cem_runtime_install_nativebridge_ExtensionIdNative_nativeDeriveExtensionId(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray input) {
  if (input == nullptr) {
    return nullptr;
  }
  const jsize size = env->GetArrayLength(input);
  if (size < 0 || size > kMaxInputBytes) {
    return nullptr;
  }
  std::vector<uint8_t> bytes(static_cast<size_t>(size));
  if (size > 0) {
    env->GetByteArrayRegion(input, 0, size,
                            reinterpret_cast<jbyte*>(bytes.data()));
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      return nullptr;
    }
  }
  const std::string id = crx_file::id_util::GenerateId(
      base::span<const uint8_t>(bytes.data(), bytes.size()));
  return env->NewStringUTF(id.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cem_runtime_install_nativebridge_ExtensionIdNative_nativeIsValidExtensionId(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring id) {
  std::string value;
  if (!CopyAsciiString(env, id, &value)) {
    return JNI_FALSE;
  }
  return crx_file::id_util::IdIsValid(value) ? JNI_TRUE : JNI_FALSE;
}
