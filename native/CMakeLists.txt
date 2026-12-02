cmake_minimum_required(VERSION 3.22)

project(cem_crx_id LANGUAGES CXX)

# The slice is built either as a host test (Windows/Linux) or as an Android
# JNI library. It never links against libchrome.so or any Chromium build tree.
if(ANDROID)
  set(_cem_jni_default ON)
  set(_cem_host_test_default OFF)
else()
  set(_cem_jni_default OFF)
  set(_cem_host_test_default ON)
endif()

option(CEM_CRX_ID_BUILD_JNI "Build the Android JNI shared library" ${_cem_jni_default})
option(CEM_CRX_ID_BUILD_HOST_TEST "Build the host conformance test" ${_cem_host_test_default})

add_library(cem_crx_id STATIC
  src/hash.cc
  third_party/chromium/components/crx_file/id_util.cc
)
target_compile_features(cem_crx_id PUBLIC cxx_std_17)
target_include_directories(cem_crx_id PUBLIC
  ${CMAKE_CURRENT_SOURCE_DIR}/compat
  ${CMAKE_CURRENT_SOURCE_DIR}/third_party/chromium
)
set_target_properties(cem_crx_id PROPERTIES
  POSITION_INDEPENDENT_CODE ON
  CXX_VISIBILITY_PRESET hidden
  VISIBILITY_INLINES_HIDDEN ON
)

if(NOT ANDROID)
  target_compile_definitions(cem_crx_id PRIVATE CEM_COMPAT_POSIX=1)
endif()

if(MSVC)
  target_compile_options(cem_crx_id PRIVATE /W3 /utf-8 /Zc:externConstexpr)
else()
  target_compile_options(cem_crx_id PRIVATE -Wall -Wextra)
endif()

if(CEM_CRX_ID_BUILD_JNI)
  if(NOT ANDROID)
    message(FATAL_ERROR "CEM_CRX_ID_BUILD_JNI requires the Android NDK toolchain")
  endif()
  add_library(cem_crx_id_jni SHARED src/jni_bridge.cc)
  target_link_libraries(cem_crx_id_jni PRIVATE cem_crx_id)
  # Do not export the statically linked C++ runtime or any internal helper.
  target_link_options(cem_crx_id_jni PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/cem_crx_id.map"
  )
  set_target_properties(cem_crx_id_jni PROPERTIES
    OUTPUT_NAME cem_crx_id
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
  )
endif()

if(CEM_CRX_ID_BUILD_HOST_TEST)
  if(ANDROID)
    message(FATAL_ERROR "CEM_CRX_ID_BUILD_HOST_TEST cannot target Android")
  endif()
  add_executable(cem_crx_id_host_test test/id_util_host_test.cc)
  target_link_libraries(cem_crx_id_host_test PRIVATE cem_crx_id)
  if(MSVC)
    target_compile_definitions(cem_crx_id_host_test PRIVATE CEM_COMPAT_POSIX=1)
    target_compile_options(cem_crx_id_host_test PRIVATE /W3 /utf-8)
  else()
    target_compile_definitions(cem_crx_id_host_test PRIVATE CEM_COMPAT_POSIX=1)
    target_compile_options(cem_crx_id_host_test PRIVATE -Wall -Wextra)
  endif()
  enable_testing()
  add_test(NAME cem_crx_id_host_test
    COMMAND cem_crx_id_host_test
      ${CMAKE_CURRENT_SOURCE_DIR}/../tests/fixtures/extension-id-vectors.tsv
  )
endif()

# New, independent worker slice. Existing targets above are unchanged.
option(CEM_WORKER_BUILD_NATIVE "Build the isolated QuickJS worker engine" ON)
if(CEM_WORKER_BUILD_NATIVE)
  add_subdirectory(worker)
endif()
