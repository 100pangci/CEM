// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_ABSL_STRINGS_ASCII_H_
#define CEM_COMPAT_ABSL_STRINGS_ASCII_H_

namespace absl {

inline unsigned char ascii_toupper(unsigned char c) {
  return (c >= 'a' && c <= 'z') ? static_cast<unsigned char>(c - 'a' + 'A') : c;
}

}  // namespace absl

#endif  // CEM_COMPAT_ABSL_STRINGS_ASCII_H_
