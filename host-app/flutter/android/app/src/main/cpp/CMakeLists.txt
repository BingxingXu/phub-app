cmake_minimum_required(VERSION 3.22)
project(phub_ltvox LANGUAGES CXX ASM)
add_library(phub_lan SHARED lan-jni.cpp)
target_compile_features(phub_lan PRIVATE cxx_std_17)
target_include_directories(phub_lan PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../native/shared")
target_link_options(phub_lan PRIVATE -Wl,-z,max-page-size=16384)

add_library(phub_ltvox SHARED ltvox-jni.cpp ltvox/assets.S
    ltvox/engine/live8.cpp ltvox/engine/stream8.cpp ltvox/engine/text8.cpp)
target_compile_features(phub_ltvox PRIVATE cxx_std_17)
target_include_directories(phub_ltvox PRIVATE ltvox/engine ltvox/models)
target_compile_definitions(phub_ltvox PRIVATE CH8_C3_TILES CH8_RING CH8_MAX_PHONES=256 CH8_DMA_FRAMES=1 CH16_MORE)
target_compile_options(phub_ltvox PRIVATE -O3 -fwrapv -fno-strict-aliasing -fno-delete-null-pointer-checks)
target_link_options(phub_ltvox PRIVATE -Wl,-z,max-page-size=16384)
set(models "${CMAKE_CURRENT_SOURCE_DIR}/ltvox/models")
set_source_files_properties(ltvox/assets.S PROPERTIES OBJECT_DEPENDS
    "${models}/u16/acoustic16.bin;${models}/u16/vocoder16.bin;${models}/speech16.lex")

# The pinned Android SDK ships only arm64. Other splits retain ordinary chat and games.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(avatar "${CMAKE_CURRENT_SOURCE_DIR}/../../../../avatar")
    set(ayatsuri "${avatar}/build/ayatsuri2d-sdk-0.6.6-android-arm64")
    if(NOT EXISTS "${ayatsuri}/include/ayatsuri.h")
        message(FATAL_ERROR "Run bash avatar/prepare.sh from host-app/flutter/android before building")
    endif()
    add_library(phub_avatar SHARED "${avatar}/avatar.cpp")
    target_compile_features(phub_avatar PRIVATE cxx_std_17)
    target_include_directories(phub_avatar PRIVATE "${ayatsuri}/include")
    target_link_libraries(phub_avatar PRIVATE "-L${ayatsuri}/lib" -layatsuri_capi log EGL GLESv2 android jnigraphics)
    target_link_options(phub_avatar PRIVATE -Wl,-z,max-page-size=16384)
endif()

add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../../../../tinymix" tinymix)
