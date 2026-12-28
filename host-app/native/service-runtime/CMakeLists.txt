cmake_minimum_required(VERSION 3.22)

# Native QuickJS runtime for phub MiniService isolated workers.
#
# The engine source is fetched (never vendored) by fetch-quickjs.sh:
#   ./fetch-quickjs.sh
#   cmake -S host-app/native/service-runtime -B /tmp/qjs-build \
#     -DCMAKE_TOOLCHAIN_FILE=$HOME/Library/Android/sdk/ndk/27.0.12077973/build/cmake/android.toolchain.cmake \
#     -DANDROID_PLATFORM=android-29 -DANDROID_ABI=arm64-v8a \
#     -DQUICKJS_SRC=$HOME/.../host-app/native/service-runtime/.quickjs/quickjs-2026-06-04
#
# Only the QuickJS engine core is compiled. quickjs-libc.c (which provides the
# `os` and `std` modules) is deliberately excluded, and no such module is
# registered in quickjs-jni.c.

project(phub_service_runtime C)

set(PHUB_QUICKJS_VERSION "2026-06-04" CACHE STRING "Pinned QuickJS version")

set(QUICKJS_SRC "" CACHE PATH "Extracted QuickJS source directory (contains quickjs.c)")
if(NOT QUICKJS_SRC)
  set(QUICKJS_SRC "${CMAKE_CURRENT_SOURCE_DIR}/.quickjs/quickjs-${PHUB_QUICKJS_VERSION}")
endif()

set(_phub_quickjs_core_sources
  quickjs.c
  libregexp.c
  libunicode.c
  dtoa.c
  cutils.c
)

foreach(_source IN LISTS _phub_quickjs_core_sources)
  if(NOT EXISTS "${QUICKJS_SRC}/${_source}")
    message(FATAL_ERROR
      "QuickJS source not found: ${QUICKJS_SRC}/${_source}\n"
      "Run host-app/native/service-runtime/fetch-quickjs.sh and pass "
      "-DQUICKJS_SRC=<extracted dir>, or leave QUICKJS_SRC unset to use the "
      "default .quickjs/quickjs-${PHUB_QUICKJS_VERSION} directory.")
  endif()
endforeach()

add_library(quickjs_core STATIC
  "${QUICKJS_SRC}/quickjs.c"
  "${QUICKJS_SRC}/libregexp.c"
  "${QUICKJS_SRC}/libunicode.c"
  "${QUICKJS_SRC}/dtoa.c"
  "${QUICKJS_SRC}/cutils.c"
)

target_include_directories(quickjs_core PUBLIC "${QUICKJS_SRC}")

target_compile_definitions(quickjs_core PRIVATE
  _GNU_SOURCE
  CONFIG_VERSION="${PHUB_QUICKJS_VERSION}"
)

target_compile_options(quickjs_core PRIVATE
  -O2
  -fPIC
  -fno-strict-aliasing
  -fwrapv
  -Wall
  -Wno-unused-parameter
  -Wno-sign-compare
  -Wno-missing-field-initializers
)

find_library(phub_log_lib log)
find_library(phub_m_lib m)
find_library(phub_android_lib android)

add_library(phub_service_runtime SHARED quickjs-jni.c)

target_include_directories(phub_service_runtime PRIVATE "${QUICKJS_SRC}")

target_compile_definitions(phub_service_runtime PRIVATE
  _GNU_SOURCE
  CONFIG_VERSION="${PHUB_QUICKJS_VERSION}"
)

target_compile_options(phub_service_runtime PRIVATE
  -O2
  -fPIC
  -fno-strict-aliasing
  -fwrapv
  -Wall
  -Wextra
  -Wno-unused-parameter
)

target_link_libraries(phub_service_runtime PRIVATE
  quickjs_core
  ${phub_log_lib}
  ${phub_m_lib}
  ${phub_android_lib}
)

# Refuse to link an incomplete engine (for example a missing core translation
# unit) instead of failing at dlopen() time on the device.
target_link_options(phub_service_runtime PRIVATE -Wl,--no-undefined)

set_target_properties(phub_service_runtime PROPERTIES
  OUTPUT_NAME "phub_service_runtime"
  POSITION_INDEPENDENT_CODE ON
  C_VISIBILITY_PRESET default
  ANDROID_ARM_MODE arm
)

if(ANDROID)
  target_link_options(phub_service_runtime PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
  message(STATUS "phub_service_runtime: QuickJS ${PHUB_QUICKJS_VERSION}, "
                 "ABI=${ANDROID_ABI}, platform=${ANDROID_PLATFORM}, "
                 "source=${QUICKJS_SRC}")
else()
  message(STATUS "phub_service_runtime: QuickJS ${PHUB_QUICKJS_VERSION}, host build, "
                 "source=${QUICKJS_SRC}")
endif()
