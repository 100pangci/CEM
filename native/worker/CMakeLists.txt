# Independent isolated JS worker engine.
#
# This subdirectory only adds new targets. It does not change the existing
# cem_crx_id library, JNI bridge or host test. It can also be configured by
# itself with `cmake -S native/worker -B native/build/worker-host`.

if(CMAKE_SOURCE_DIR STREQUAL CMAKE_CURRENT_SOURCE_DIR)
  cmake_minimum_required(VERSION 3.22)
  project(cem_worker LANGUAGES C CXX)
endif()

# The root project enables C++ only; the QuickJS amalgamation is C.
enable_language(C)

if(ANDROID)
  set(_cem_worker_jni_default ON)
  set(_cem_worker_host_test_default OFF)
else()
  set(_cem_worker_jni_default OFF)
  set(_cem_worker_host_test_default ON)
endif()

option(CEM_WORKER_BUILD_JNI "Build the Android JNI shared library" ${_cem_worker_jni_default})
option(CEM_WORKER_BUILD_HOST_TEST "Build the host conformance test" ${_cem_worker_host_test_default})

set(_cem_quickjs_dir ${CMAKE_CURRENT_SOURCE_DIR}/vendor/quickjs)

find_package(Threads REQUIRED)

# Vendored QuickJS-NG amalgamation. The file is compiled without
# QJS_BUILD_LIBC: no quickjs-libc, std, os, CLI or module loader is built.
add_library(cem_quickjs STATIC ${_cem_quickjs_dir}/quickjs-amalgam.c)
target_include_directories(cem_quickjs PUBLIC ${_cem_quickjs_dir})
target_compile_definitions(cem_quickjs PRIVATE QUICKJS_NG_BUILD=1)
target_link_libraries(cem_quickjs PUBLIC Threads::Threads)
set_target_properties(cem_quickjs PROPERTIES
  C_STANDARD 11
  C_STANDARD_REQUIRED ON
  C_EXTENSIONS ON
  POSITION_INDEPENDENT_CODE ON
  C_VISIBILITY_PRESET hidden
)
if(MSVC)
  target_compile_definitions(cem_quickjs PRIVATE _CRT_SECURE_NO_WARNINGS)
  target_compile_options(cem_quickjs PRIVATE /experimental:c11atomics /w)
else()
  target_compile_options(cem_quickjs PRIVATE -funsigned-char -w)
endif()

add_library(cem_worker_core STATIC src/worker_engine.cc)
target_compile_features(cem_worker_core PUBLIC cxx_std_17)
target_include_directories(cem_worker_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_link_libraries(cem_worker_core PUBLIC cem_quickjs)
set_target_properties(cem_worker_core PROPERTIES
  POSITION_INDEPENDENT_CODE ON
  CXX_VISIBILITY_PRESET hidden
  VISIBILITY_INLINES_HIDDEN ON
)
if(MSVC)
  target_compile_options(cem_worker_core PRIVATE /W3 /utf-8)
else()
  target_compile_options(cem_worker_core PRIVATE -Wall -Wextra)
endif()

if(CEM_WORKER_BUILD_JNI)
  if(NOT ANDROID)
    message(FATAL_ERROR "CEM_WORKER_BUILD_JNI requires the Android NDK toolchain")
  endif()
  add_library(cem_worker_jni SHARED src/worker_jni.cc)
  target_link_libraries(cem_worker_jni PRIVATE cem_worker_core)
  # Export only the JNI adapter methods; hide QuickJS, libc++ and internals.
  target_link_options(cem_worker_jni PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/cem_worker.map"
  )
  set_target_properties(cem_worker_jni PROPERTIES
    OUTPUT_NAME cem_worker
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
  )
endif()

if(CEM_WORKER_BUILD_HOST_TEST)
  if(ANDROID)
    message(FATAL_ERROR "CEM_WORKER_BUILD_HOST_TEST cannot target Android")
  endif()
  add_executable(cem_worker_host_test test/worker_engine_host_test.cc)
  target_link_libraries(cem_worker_host_test PRIVATE cem_worker_core)
  if(MSVC)
    target_compile_options(cem_worker_host_test PRIVATE /W3 /utf-8)
  else()
    target_compile_options(cem_worker_host_test PRIVATE -Wall -Wextra)
  endif()
  enable_testing()
  add_test(NAME cem_worker_host_test COMMAND cem_worker_host_test)
  find_package(Python3 COMPONENTS Interpreter QUIET)
  if(Python3_Interpreter_FOUND)
    add_test(NAME cem_worker_source_pin
      COMMAND ${Python3_EXECUTABLE} -I
        ${CMAKE_CURRENT_SOURCE_DIR}/../../tools/verify_worker_sources.py --check
    )
  endif()
endif()
