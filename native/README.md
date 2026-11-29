# Independent CRX ID native slice

This directory contains a small, independently compiled slice of Chromium's
extension-ID logic. It is not a Chromium build, does not link to
`libchrome.so`, and does not expose or call any private browser ABI.

## Upstream pin

- Tag: `158.0.8127.42`
- Commit: `52bdd21723d5db0c9ab11716d38feac74828cf84`
- Device `/json/version` reported the same revision for the audited Play
  Chrome ARM64 build.
- `components/crx_file/id_util.cc` and `id_util.h` are copied byte-for-byte.
- License: BSD-3-Clause (`third_party/chromium/LICENSE`).
- Exact paths, sizes, SHA-256 values, and source URLs are in
  `third_party/chromium/UPSTREAM.json`.
- The official unit test was used only as the source of the shared vectors in
  `tests/fixtures/extension-id-vectors.tsv`; it is not vendored.

`id_util.cc` normally depends on Chromium base/crypto. The files under
`compat/` provide only the narrow declarations needed by that file, and
`src/hash.cc` provides FIPS 180-4 SHA-1/SHA-256. Those are local adapters, not
Chromium code and not an ABI claim.

## Host conformance test

```sh
cmake -S native -B native/build/host -DCMAKE_BUILD_TYPE=Release
cmake --build native/build/host --config Release --parallel
ctest --test-dir native/build/host -C Release --output-on-failure
```

On Windows with Visual Studio 2022, use `-G "Visual Studio 17 2022" -A x64` and
pass `-C Release` to `ctest`. The host build forces the POSIX `FilePath`
branch; the Android target also uses that branch.

The test checks the official `id_util_unittest.cc` vectors, the shared TSV
vectors, invalid IDs, and SHA-1/SHA-256 helper output.

## Android JNI library

```sh
cmake -S native -B native/build/android-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-28 \
  -DCMAKE_BUILD_TYPE=Release \
  -DCEM_CRX_ID_BUILD_JNI=ON
cmake --build native/build/android-arm64 --parallel
```

The result is `libcem_crx_id.so` exporting only the JNI adapter methods. It is
linked against the NDK's standard C++ runtime, not Chromium. The Kotlin bridge
at `app/src/main/java/dev/cem/runtime/install/nativebridge/ExtensionIdNative.kt`
loads it lazily and returns `null` if it is absent. No production path calls
the bridge; the Java installer verifier remains authoritative.

## Scope and non-goals

- Included: official ID derivation and validation from arbitrary bytes, for
  comparison with the Java verifier.
- Not included: CRX parsing/signature verification, manifest permission
  decisions, extension execution, Chrome process integration, or any private
  `libchrome.so` symbol.
- The slice does not authorize an extension and is not a security boundary.
