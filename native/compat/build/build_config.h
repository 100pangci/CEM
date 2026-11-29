// Minimal local compatibility layer for the vendored Chromium CRX ID code.
#ifndef CEM_COMPAT_BUILD_BUILD_CONFIG_H_
#define CEM_COMPAT_BUILD_BUILD_CONFIG_H_

// The independent slice targets POSIX/Android semantics. Compile with
// CEM_COMPAT_POSIX on a Windows host to exercise the same branch; the
// Windows-only FilePath normalization branch is intentionally not claimed.
#if defined(_WIN32) && !defined(CEM_COMPAT_POSIX)
#define IS_WIN 1
#else
#define IS_WIN 0
#endif

#define BUILDFLAG(flag) (flag)

#endif  // CEM_COMPAT_BUILD_BUILD_CONFIG_H_
