// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_BASE_STRINGS_STRING_UTIL_H_
#define CEM_COMPAT_BASE_STRINGS_STRING_UTIL_H_

#include <cstdint>
#include <string>

#include "base/containers/span.h"

namespace base {

inline char ToLowerASCII(char c) {
  return (c >= 'A' && c <= 'Z') ? static_cast<char>(c - 'A' + 'a') : c;
}

// Chromium's base::HexEncode produces uppercase hexadecimal.
inline std::string HexEncode(span<const uint8_t> input) {
  static constexpr char kHex[] = "0123456789ABCDEF";
  std::string result;
  result.resize(input.size() * 2);
  for (size_t i = 0; i < input.size(); ++i) {
    result[2 * i] = kHex[input[i] >> 4];
    result[2 * i + 1] = kHex[input[i] & 0x0f];
  }
  return result;
}

}  // namespace base

#endif  // CEM_COMPAT_BASE_STRINGS_STRING_UTIL_H_
