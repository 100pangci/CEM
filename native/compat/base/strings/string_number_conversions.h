// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_BASE_STRINGS_STRING_NUMBER_CONVERSIONS_H_
#define CEM_COMPAT_BASE_STRINGS_STRING_NUMBER_CONVERSIONS_H_

#include <cstdint>
#include <limits>
#include <string_view>

namespace base {

inline bool HexStringToInt(std::string_view input, int* output) {
  if (input.empty()) {
    return false;
  }
  int64_t value = 0;
  for (char c : input) {
    int digit;
    if (c >= '0' && c <= '9') {
      digit = c - '0';
    } else if (c >= 'a' && c <= 'f') {
      digit = c - 'a' + 10;
    } else if (c >= 'A' && c <= 'F') {
      digit = c - 'A' + 10;
    } else {
      return false;
    }
    if (value > (std::numeric_limits<int>::max() - digit) / 16) {
      return false;
    }
    value = value * 16 + digit;
  }
  *output = static_cast<int>(value);
  return true;
}

}  // namespace base

#endif  // CEM_COMPAT_BASE_STRINGS_STRING_NUMBER_CONVERSIONS_H_
