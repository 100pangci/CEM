// Independent SHA-1/SHA-256 adapter for the vendored Chromium CRX ID slice.
// Implemented from FIPS 180-4; it does not link to Chromium's crypto library.
#include "base/hash/sha1.h"
#include "crypto/hash.h"

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace {

constexpr uint32_t RotateRight(uint32_t value, unsigned bits) {
  return (value >> bits) | (value << (32 - bits));
}

constexpr uint32_t RotateLeft(uint32_t value, unsigned bits) {
  return (value << bits) | (value >> (32 - bits));
}

uint32_t LoadBigEndian32(const uint8_t* data) {
  return (static_cast<uint32_t>(data[0]) << 24) |
         (static_cast<uint32_t>(data[1]) << 16) |
         (static_cast<uint32_t>(data[2]) << 8) |
         static_cast<uint32_t>(data[3]);
}

void StoreBigEndian32(uint32_t value, uint8_t* out) {
  out[0] = static_cast<uint8_t>(value >> 24);
  out[1] = static_cast<uint8_t>(value >> 16);
  out[2] = static_cast<uint8_t>(value >> 8);
  out[3] = static_cast<uint8_t>(value);
}

void StoreBigEndian64(uint64_t value, uint8_t* out) {
  for (int i = 7; i >= 0; --i) {
    out[i] = static_cast<uint8_t>(value);
    value >>= 8;
  }
}

void Sha256Block(const uint8_t* block, uint32_t state[8]) {
  static constexpr uint32_t kRoundConstants[64] = {
      0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
      0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
      0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
      0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
      0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
      0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
      0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
      0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
      0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
      0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
      0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};

  uint32_t w[64];
  for (int i = 0; i < 16; ++i) {
    w[i] = LoadBigEndian32(block + i * 4);
  }
  for (int i = 16; i < 64; ++i) {
    const uint32_t s0 =
        RotateRight(w[i - 15], 7) ^ RotateRight(w[i - 15], 18) ^ (w[i - 15] >> 3);
    const uint32_t s1 =
        RotateRight(w[i - 2], 17) ^ RotateRight(w[i - 2], 19) ^ (w[i - 2] >> 10);
    w[i] = w[i - 16] + s0 + w[i - 7] + s1;
  }

  uint32_t a = state[0];
  uint32_t b = state[1];
  uint32_t c = state[2];
  uint32_t d = state[3];
  uint32_t e = state[4];
  uint32_t f = state[5];
  uint32_t g = state[6];
  uint32_t h = state[7];

  for (int i = 0; i < 64; ++i) {
    const uint32_t sigma1 =
        RotateRight(e, 6) ^ RotateRight(e, 11) ^ RotateRight(e, 25);
    const uint32_t choice = (e & f) ^ (~e & g);
    const uint32_t temp1 = h + sigma1 + choice + kRoundConstants[i] + w[i];
    const uint32_t sigma0 =
        RotateRight(a, 2) ^ RotateRight(a, 13) ^ RotateRight(a, 22);
    const uint32_t majority = (a & b) ^ (a & c) ^ (b & c);
    const uint32_t temp2 = sigma0 + majority;

    h = g;
    g = f;
    f = e;
    e = d + temp1;
    d = c;
    c = b;
    b = a;
    a = temp1 + temp2;
  }

  state[0] += a;
  state[1] += b;
  state[2] += c;
  state[3] += d;
  state[4] += e;
  state[5] += f;
  state[6] += g;
  state[7] += h;
}

void Sha1Block(const uint8_t* block, uint32_t state[5]) {
  uint32_t w[80];
  for (int i = 0; i < 16; ++i) {
    w[i] = LoadBigEndian32(block + i * 4);
  }
  for (int i = 16; i < 80; ++i) {
    w[i] = RotateLeft(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
  }

  uint32_t a = state[0];
  uint32_t b = state[1];
  uint32_t c = state[2];
  uint32_t d = state[3];
  uint32_t e = state[4];

  for (int i = 0; i < 80; ++i) {
    uint32_t f;
    uint32_t k;
    if (i < 20) {
      f = (b & c) | ((~b) & d);
      k = 0x5a827999;
    } else if (i < 40) {
      f = b ^ c ^ d;
      k = 0x6ed9eba1;
    } else if (i < 60) {
      f = (b & c) | (b & d) | (c & d);
      k = 0x8f1bbcdc;
    } else {
      f = b ^ c ^ d;
      k = 0xca62c1d6;
    }
    const uint32_t temp = RotateLeft(a, 5) + f + e + k + w[i];
    e = d;
    d = c;
    c = RotateLeft(b, 30);
    b = a;
    a = temp;
  }

  state[0] += a;
  state[1] += b;
  state[2] += c;
  state[3] += d;
  state[4] += e;
}

std::array<uint8_t, 32> Sha256(base::span<const uint8_t> input) {
  uint32_t state[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                       0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
  const uint8_t* data = input.data();
  const size_t size = input.size();
  const size_t full_blocks = size / 64;
  for (size_t i = 0; i < full_blocks; ++i) {
    Sha256Block(data + i * 64, state);
  }

  uint8_t tail[128] = {};
  const size_t remainder = size % 64;
  std::memcpy(tail, data + full_blocks * 64, remainder);
  tail[remainder] = 0x80;
  const size_t tail_blocks = (remainder + 1 + 8 > 64) ? 2 : 1;
  StoreBigEndian64(static_cast<uint64_t>(size) * 8,
                   tail + tail_blocks * 64 - 8);
  for (size_t i = 0; i < tail_blocks; ++i) {
    Sha256Block(tail + i * 64, state);
  }

  std::array<uint8_t, 32> digest{};
  for (int i = 0; i < 8; ++i) {
    StoreBigEndian32(state[i], digest.data() + i * 4);
  }
  return digest;
}

std::array<uint8_t, 20> Sha1(base::span<const uint8_t> input) {
  uint32_t state[5] = {0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476,
                       0xc3d2e1f0};
  const uint8_t* data = input.data();
  const size_t size = input.size();
  const size_t full_blocks = size / 64;
  for (size_t i = 0; i < full_blocks; ++i) {
    Sha1Block(data + i * 64, state);
  }

  uint8_t tail[128] = {};
  const size_t remainder = size % 64;
  std::memcpy(tail, data + full_blocks * 64, remainder);
  tail[remainder] = 0x80;
  const size_t tail_blocks = (remainder + 1 + 8 > 64) ? 2 : 1;
  StoreBigEndian64(static_cast<uint64_t>(size) * 8,
                   tail + tail_blocks * 64 - 8);
  for (size_t i = 0; i < tail_blocks; ++i) {
    Sha1Block(tail + i * 64, state);
  }

  std::array<uint8_t, 20> digest{};
  for (int i = 0; i < 5; ++i) {
    StoreBigEndian32(state[i], digest.data() + i * 4);
  }
  return digest;
}

}  // namespace

namespace crypto::hash {

std::array<uint8_t, 32> Sha256(base::span<const uint8_t> input) {
  return ::Sha256(input);
}

}  // namespace crypto::hash

namespace base {

std::array<uint8_t, 20> SHA1Hash(span<const uint8_t> input) {
  return ::Sha1(input);
}

}  // namespace base
