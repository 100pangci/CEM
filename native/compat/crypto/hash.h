// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_CRYPTO_HASH_H_
#define CEM_COMPAT_CRYPTO_HASH_H_

#include <array>
#include <cstdint>

#include "base/containers/span.h"

namespace crypto::hash {

std::array<uint8_t, 32> Sha256(base::span<const uint8_t> input);

}  // namespace crypto::hash

#endif  // CEM_COMPAT_CRYPTO_HASH_H_
