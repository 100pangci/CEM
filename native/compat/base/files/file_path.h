// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_BASE_FILES_FILE_PATH_H_
#define CEM_COMPAT_BASE_FILES_FILE_PATH_H_

#include <string>
#include <utility>

#if IS_WIN
#error "This independent slice only implements POSIX FilePath semantics."
#endif

#ifndef FILE_PATH_LITERAL
#define FILE_PATH_LITERAL(path) path
#endif

namespace base {

class FilePath {
 public:
  using StringType = std::string;

  FilePath() = default;
  explicit FilePath(StringType path) : value_(std::move(path)) {}

  const StringType& value() const { return value_; }

 private:
  StringType value_;
};

}  // namespace base

#endif  // CEM_COMPAT_BASE_FILES_FILE_PATH_H_
