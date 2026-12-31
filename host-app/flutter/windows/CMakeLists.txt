# Project-level configuration.
cmake_minimum_required(VERSION 3.14)
project(phub_desktop LANGUAGES CXX)

# The name of the executable created for the application. Change this to change
# the on-disk name of your application.
set(BINARY_NAME "phub_desktop")

# Explicitly opt in to modern CMake behaviors to avoid warnings with recent
# versions of CMake.
cmake_policy(VERSION 3.14...3.25)

# Define build configuration option.
get_property(IS_MULTICONFIG GLOBAL PROPERTY GENERATOR_IS_MULTI_CONFIG)
if(IS_MULTICONFIG)
  set(CMAKE_CONFIGURATION_TYPES "Debug;Profile;Release"
    CACHE STRING "" FORCE)
else()
  if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE "Debug" CACHE
      STRING "Flutter build mode" FORCE)
    set_property(CACHE CMAKE_BUILD_TYPE PROPERTY STRINGS
      "Debug" "Profile" "Release")
  endif()
endif()
# Define settings for the Profile build mode.
set(CMAKE_EXE_LINKER_FLAGS_PROFILE "${CMAKE_EXE_LINKER_FLAGS_RELEASE}")
set(CMAKE_SHARED_LINKER_FLAGS_PROFILE "${CMAKE_SHARED_LINKER_FLAGS_RELEASE}")
set(CMAKE_C_FLAGS_PROFILE "${CMAKE_C_FLAGS_RELEASE}")
set(CMAKE_CXX_FLAGS_PROFILE "${CMAKE_CXX_FLAGS_RELEASE}")

# Use Unicode for all projects.
add_definitions(-DUNICODE -D_UNICODE)

# Compilation settings that should be applied to most targets.
#
# Be cautious about adding new options here, as plugins use this function by
# default. In most cases, you should add new options to specific targets instead
# of modifying this function.
function(APPLY_STANDARD_SETTINGS TARGET)
  target_compile_features(${TARGET} PUBLIC cxx_std_17)
  target_compile_options(${TARGET} PRIVATE /W4 /WX /wd"4100")
  target_compile_options(${TARGET} PRIVATE /EHsc)
  target_compile_definitions(${TARGET} PRIVATE "_HAS_EXCEPTIONS=0")
  target_compile_definitions(${TARGET} PRIVATE "$<$<CONFIG:Debug>:_DEBUG>")
endfunction()

# Flutter library and tool build rules.
set(FLUTTER_MANAGED_DIR "${CMAKE_CURRENT_SOURCE_DIR}/flutter")
add_subdirectory(${FLUTTER_MANAGED_DIR})

include(helpers/review.cmake)

# The DLL owns the VM, its embedded resources and their allocator.
set(PHASER_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../native/phaser-runtime")
set(PHASER_OUT "${PHASER_ROOT}/out/windows-x64")
if(REVIEW_PHASER_ID AND (NOT EXISTS "${PHASER_OUT}/phub_phaser.lib" OR NOT EXISTS "${PHASER_OUT}/phub_phaser.dll"))
  message(FATAL_ERROR "Build the PHub Windows x64 Phaser runtime first. See host-app/flutter/README.md")
elseif(REVIEW_PHASER_ID)
  file(READ "${PHASER_OUT}/phaser.dll.review" built_phaser)
  file(SHA256 "${PHASER_OUT}/phub_phaser.dll" actual_phaser)
  if(NOT built_phaser STREQUAL "${REVIEW_PHASER_CONFIG}:${actual_phaser}")
    message(FATAL_ERROR "Rebuild the reviewed Phaser packages with tools/windows.py")
  endif()
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${PHASER_OUT}/phaser.dll.review" "${PHASER_OUT}/phub_phaser.dll")
endif()

# === Installation ===
# Support files are copied into place next to the executable, so that it can
# run in place. This is done instead of making a separate bundle (as on Linux)
# so that building and running from within Visual Studio will work.
set(BUILD_BUNDLE_DIR "$<TARGET_FILE_DIR:${BINARY_NAME}>")
# Make the "install" step default, as it's required to run.
set(CMAKE_VS_INCLUDE_INSTALL_TO_DEFAULT_BUILD 1)
if(CMAKE_INSTALL_PREFIX_INITIALIZED_TO_DEFAULT)
  set(CMAKE_INSTALL_PREFIX "${BUILD_BUNDLE_DIR}" CACHE PATH "..." FORCE)
endif()

set(INSTALL_BUNDLE_DATA_DIR "${CMAKE_INSTALL_PREFIX}/data")
set(INSTALL_BUNDLE_LIB_DIR "${CMAKE_INSTALL_PREFIX}")

# Online media runs inside Lynx. Only finalized local files and numeric
# transfer status are available to the runner's native offline player.
option(PHUB_BUILD_WINDOWS_MEDIA "Build the common Lynx media library" ON)
if(PHUB_BUILD_WINDOWS_MEDIA)
  add_subdirectory(helpers/media)
endif()

option(PHUB_WINDOWS_LYNX "Build independent Lynx helper(s)" ON)
if("$ENV{PHUB_LOCAL_LYNX}" STREQUAL "1")
  set(PHUB_WINDOWS_LYNX ON)
endif()
if(PHUB_WINDOWS_LYNX)
  add_subdirectory(helpers/lynx)
endif()
set(PHUB_WEBVIEW2_SDK "" CACHE PATH "Unpacked Microsoft.Web.WebView2 1.0.2903.40 NuGet package")
set(PHUB_GODOT_TEMPLATE "" CACHE FILEPATH "Official 4.4.1 windows_release_x86_64.exe")
set(PHUB_GODOT_PCK ""
    CACHE FILEPATH "Reviewed 4.4.1 game")
include(helpers/assets.cmake)
add_subdirectory(helpers/business)
if(TARGET PHubLynx OR PHUB_GODOT_TEMPLATE)
  target_compile_definitions(phub_windows_business PRIVATE PHUB_GAME_COMPANION=1)
endif()
if(TARGET PHubLynx)
  target_compile_definitions(PHubLynx PRIVATE PHUB_LYNX_PILOT=1)
  target_link_libraries(PHubLynx PRIVATE phub_windows_business phub_llama_api vendor::nlohmann)
endif()
if(TARGET PHubSession)
  target_link_libraries(PHubSession PRIVATE phub_windows_business phub_llama_api vendor::nlohmann)
  target_compile_definitions(phub_windows_business PRIVATE PHUB_GAME_SESSION=1)
endif()
if(TARGET PHubStorage)
  target_compile_definitions(PHubStorage PRIVATE PHUB_LYNX_STORAGE=1)
  target_link_libraries(PHubStorage PRIVATE vendor::nlohmann winhttp uuid)
endif()

# Application build; see runner/CMakeLists.txt.
add_subdirectory("runner")


# Generated plugin build rules, which manage building the plugins and adding
# them to the application.
include(flutter/generated_plugins.cmake)


install(TARGETS ${BINARY_NAME} RUNTIME DESTINATION "${CMAKE_INSTALL_PREFIX}"
  COMPONENT Runtime)

install(FILES "${FLUTTER_ICU_DATA_FILE}" DESTINATION "${INSTALL_BUNDLE_DATA_DIR}"
  COMPONENT Runtime)

install(FILES "${FLUTTER_LIBRARY}" DESTINATION "${INSTALL_BUNDLE_LIB_DIR}"
  COMPONENT Runtime)

if(PLUGIN_BUNDLED_LIBRARIES)
  install(FILES "${PLUGIN_BUNDLED_LIBRARIES}"
    DESTINATION "${INSTALL_BUNDLE_LIB_DIR}"
    COMPONENT Runtime)
endif()

# Copy the native assets provided by the build.dart from all packages.
set(NATIVE_ASSETS_DIR "${PROJECT_BUILD_DIR}native_assets/windows/")
install(DIRECTORY "${NATIVE_ASSETS_DIR}"
   DESTINATION "${INSTALL_BUNDLE_LIB_DIR}"
   COMPONENT Runtime)

# Fully re-copy the assets directory on each build to avoid having stale files
# from a previous install.
set(FLUTTER_ASSET_DIR_NAME "flutter_assets")
install(CODE "
  file(REMOVE_RECURSE \"${INSTALL_BUNDLE_DATA_DIR}/${FLUTTER_ASSET_DIR_NAME}\")
  " COMPONENT Runtime)
install(DIRECTORY "${PROJECT_BUILD_DIR}/${FLUTTER_ASSET_DIR_NAME}"
  DESTINATION "${INSTALL_BUNDLE_DATA_DIR}" COMPONENT Runtime)

# Install the AOT library on non-Debug builds only.
install(FILES "${AOT_LIBRARY}" DESTINATION "${INSTALL_BUNDLE_DATA_DIR}"
  CONFIGURATIONS Profile;Release
  COMPONENT Runtime)

if(TARGET PHubPhaser)
  install(TARGETS PHubPhaser RUNTIME DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
  install(FILES "${PHASER_OUT}/phub_phaser.dll" DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
endif()
if(TARGET PHubLynx)
  install(TARGETS PHubLynx RUNTIME DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
endif()
if(TARGET PHubWeb)
  install(TARGETS PHubWeb RUNTIME DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
  install(FILES "${PHUB_WEBVIEW2_SDK}/LICENSE.txt" DESTINATION "${INSTALL_BUNDLE_DATA_DIR}/licenses" RENAME WebView2.txt COMPONENT Runtime)
  install(FILES "${web_loader}" DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
endif()
if(PHUB_GODOT_TEMPLATE)
  install(FILES "${PHUB_GODOT_TEMPLATE}" DESTINATION "${INSTALL_BUNDLE_LIB_DIR}/godot" RENAME PHubGodot.exe COMPONENT Runtime)
  install(FILES "${PHUB_GODOT_DLL}" DESTINATION "${INSTALL_BUNDLE_LIB_DIR}/godot" RENAME phub_rig_runtime.dll COMPONENT Runtime)
  install(FILES "${godot_bridge}" "${godot_extension}" "${CMAKE_CURRENT_SOURCE_DIR}/../android/app/src/main/assets/licenses/godot-4.4.1.txt"
          DESTINATION "${INSTALL_BUNDLE_LIB_DIR}/godot" COMPONENT Runtime)
endif()

# A reused installation must not expose a previous Debug demo.
install(CODE "
  if(NOT $<AND:$<CONFIG:Debug>,$<TARGET_EXISTS:PHubServiceDemo>>)
    file(REMOVE \"${INSTALL_BUNDLE_DATA_DIR}/service-dependencies.json\" \"${INSTALL_BUNDLE_LIB_DIR}/PHubServiceDemo.exe\")
  endif()" COMPONENT Runtime)

# Remove legacy device files from reused installations.
install(CODE "file(REMOVE \"${INSTALL_BUNDLE_DATA_DIR}/device-service.json\")" COMPONENT Runtime)
install(CODE "file(REMOVE \"${INSTALL_BUNDLE_DATA_DIR}/device-defines.json\")" COMPONENT Runtime)

include(helpers/install_review.cmake)
