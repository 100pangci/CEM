// Minimal local compatibility layer for the vendored Chromium CRX ID code.
// This is not a Chromium base replacement and is not part of the browser ABI.
#ifndef CEM_COMPAT_BASE_CONTAINERS_SPAN_H_
#define CEM_COMPAT_BASE_CONTAINERS_SPAN_H_

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <type_traits>

namespace base {

template <typename T>
class span {
 public:
  using element_type = T;
  using value_type = std::remove_cv_t<T>;
  using pointer = T*;
  using size_type = std::size_t;

  constexpr span() = default;
  constexpr span(T* data, size_type size) : data_(data), size_(size) {}

  template <size_t N>
  constexpr span(T (&array)[N]) : data_(array), size_(N) {}

  template <typename U, size_t N,
            typename = std::enable_if_t<std::is_convertible_v<U*, T*>>>
  constexpr span(std::array<U, N>& array)
      : data_(array.data()), size_(N) {}

  template <typename U, size_t N,
            typename = std::enable_if_t<std::is_convertible_v<const U*, T*>>>
  constexpr span(const std::array<U, N>& array)
      : data_(array.data()), size_(N) {}

  constexpr T* data() const { return data_; }
  constexpr size_type size() const { return size_; }
  constexpr bool empty() const { return size_ == 0; }
  constexpr T& operator[](size_type index) const { return data_[index]; }
  constexpr T* begin() const { return data_; }
  constexpr T* end() const { return data_ + size_; }
  constexpr span first(size_type count) const { return span(data_, count); }

 private:
  T* data_ = nullptr;
  size_type size_ = 0;
};

template <typename CharT, typename Traits>
span<const uint8_t> as_byte_span(std::basic_string_view<CharT, Traits> value) {
  static_assert(sizeof(CharT) == 1, "as_byte_span requires byte-sized chars");
  return span<const uint8_t>(reinterpret_cast<const uint8_t*>(value.data()),
                             value.size());
}

template <typename CharT, typename Traits, typename Allocator>
span<const uint8_t> as_byte_span(
    const std::basic_string<CharT, Traits, Allocator>& value) {
  static_assert(sizeof(CharT) == 1, "as_byte_span requires byte-sized chars");
  return span<const uint8_t>(reinterpret_cast<const uint8_t*>(value.data()),
                             value.size());
}

template <typename U, size_t N>
span<const uint8_t> as_byte_span(const std::array<U, N>& value) {
  static_assert(sizeof(U) == 1, "as_byte_span requires byte-sized elements");
  return span<const uint8_t>(reinterpret_cast<const uint8_t*>(value.data()),
                             value.size());
}

}  // namespace base

#endif  // CEM_COMPAT_BASE_CONTAINERS_SPAN_H_
