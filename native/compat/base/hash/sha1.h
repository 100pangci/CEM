// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_BASE_HASH_SHA1_H_
#define CEM_COMPAT_BASE_HASH_SHA1_H_

#include <array>
#include <cstdint>

#include "base/containers/span.h"

namespace base {

std::array<uint8_t, 20> SHA1Hash(span<const uint8_t> input);

}  // namespace base

#endif  // CEM_COMPAT_BASE_HASH_SHA1_H_
