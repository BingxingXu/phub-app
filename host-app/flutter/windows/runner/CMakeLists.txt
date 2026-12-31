cmake_minimum_required(VERSION 3.14)
project(runner LANGUAGES CXX)

# Define the application target. To change its name, change BINARY_NAME in the
# top-level CMakeLists.txt, not the value here, or `flutter run` will no longer
# work.
#
# Any new source files that you add to the application should be added here.
add_executable(${BINARY_NAME} WIN32
  "flutter_window.cpp"
  "main.cpp"
  "runtime_manager.cpp"
  "utils.cpp"
  "win32_window.cpp"
  "${FLUTTER_MANAGED_DIR}/generated_plugin_registrant.cc"
  "Runner.rc"
  "runner.exe.manifest"
)

# Apply the standard set of build settings. This can be removed for applications
# that need different build settings.
apply_standard_settings(${BINARY_NAME})

# Add preprocessor definitions for the build version.
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION=\"${FLUTTER_VERSION}\"")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_MAJOR=${FLUTTER_VERSION_MAJOR}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_MINOR=${FLUTTER_VERSION_MINOR}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_PATCH=${FLUTTER_VERSION_PATCH}")
target_compile_definitions(${BINARY_NAME} PRIVATE "FLUTTER_VERSION_BUILD=${FLUTTER_VERSION_BUILD}")

# Disable Windows macros that collide with C++ standard library functions.
target_compile_definitions(${BINARY_NAME} PRIVATE "NOMINMAX" "_WIN32_WINNT=0x0A00")

target_link_libraries(${BINARY_NAME} PRIVATE flutter flutter_wrapper_app phub_windows_business phub_llama_api dwmapi shcore bcrypt)
target_compile_options(${BINARY_NAME} PRIVATE /utf-8)
target_link_libraries(${BINARY_NAME} PRIVATE windowscodecs advapi32 ole32)
install(FILES "${CMAKE_CURRENT_SOURCE_DIR}/../../native/avatar/desktop-pet.png"
        DESTINATION "${INSTALL_BUNDLE_DATA_DIR}" COMPONENT Runtime)
set(PHUB_AYATSURI_ROOT "" CACHE PATH "Optional Ayatsuri2D 0.6.6 SDK")
if(PHUB_AYATSURI_ROOT)
  add_library(phub_avatar OBJECT "../../native/avatar/bridge.cpp")
  target_compile_features(phub_avatar PRIVATE cxx_std_17)
  target_compile_options(phub_avatar PRIVATE /EHsc)
  target_include_directories(phub_avatar SYSTEM PRIVATE "${PHUB_AYATSURI_ROOT}/include")
  target_compile_definitions(phub_avatar PRIVATE PHUB_AYATSURI=1 NOMINMAX)
  target_link_libraries(${BINARY_NAME} PRIVATE phub_avatar "${PHUB_AYATSURI_ROOT}/lib/ayatsuri_capi.lib")
  install(FILES "${PHUB_AYATSURI_ROOT}/bin/ayatsuri_capi.dll"
          DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
  install(FILES "${PHUB_AYATSURI_ROOT}/LICENSE" "${PHUB_AYATSURI_ROOT}/LICENSE-MIT"
          "${PHUB_AYATSURI_ROOT}/THIRD-PARTY.md"
          DESTINATION "${INSTALL_BUNDLE_DATA_DIR}/licenses/ayatsuri" COMPONENT Runtime)
  install(DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}/../../android/app/src/main/assets/companion"
          DESTINATION "${INSTALL_BUNDLE_DATA_DIR}" COMPONENT Runtime)
endif()
set(pin_dir "${CMAKE_CURRENT_BINARY_DIR}/pins/$<CONFIG>")
target_include_directories(${BINARY_NAME} PRIVATE "${CMAKE_SOURCE_DIR}" "${pin_dir}")

if(REVIEW_PHASER_ID)
add_executable(PHubPhaser WIN32 ../helpers/phaser_main.cpp phaser_window.cpp win32_window.cpp
               Runner.rc runner.exe.manifest)
apply_standard_settings(PHubPhaser)
target_compile_definitions(PHubPhaser PRIVATE NOMINMAX _WIN32_WINNT=0x0A00)
target_compile_options(PHubPhaser PRIVATE /utf-8 /bigobj)
target_include_directories(PHubPhaser PRIVATE "${CMAKE_SOURCE_DIR}/../native/shared" "${PHASER_ROOT}/include")
target_link_libraries(PHubPhaser PRIVATE dwmapi shcore winmm shell32 ole32 uuid vendor::nlohmann
                      ws2_32 iphlpapi "${PHASER_OUT}/phub_phaser.lib")
set(pins "-DPHASER=$<TARGET_FILE:PHubPhaser>" "-DPHASER_DLL=${PHASER_OUT}/phub_phaser.dll")
endif()
if(PHUB_WEBVIEW2_SDK)
  add_executable(PHubWeb WIN32 ../helpers/web_main.cpp ../helpers/web_session.cpp "${CMAKE_BINARY_DIR}/entry.rc" runner.exe.manifest)
  target_compile_features(PHubWeb PRIVATE cxx_std_17)
  target_compile_definitions(PHubWeb PRIVATE NOMINMAX _WIN32_WINNT=0x0A00)
  target_compile_options(PHubWeb PRIVATE "$<$<COMPILE_LANGUAGE:CXX>:/utf-8>")
  target_include_directories(PHubWeb SYSTEM PRIVATE "${PHUB_WEBVIEW2_SDK}/build/native/include")
  target_include_directories(PHubWeb PRIVATE "${CMAKE_SOURCE_DIR}/../native/shared")
  target_link_libraries(PHubWeb PRIVATE ole32 shlwapi shell32 uuid user32 bcrypt vendor::nlohmann ws2_32 iphlpapi)
  target_compile_options(PHubWeb PRIVATE "$<$<COMPILE_LANGUAGE:CXX>:/EHsc>" "$<$<COMPILE_LANGUAGE:CXX>:/bigobj>")
  list(APPEND pins "-DWEB=$<TARGET_FILE:PHubWeb>" "-DWEB_LOADER=${web_loader}")
endif()
if(PHUB_GODOT_TEMPLATE)
  target_compile_definitions(${BINARY_NAME} PRIVATE PHUB_GODOT_BRIDGE=1 PHUB_GODOT_PILOT=1)
  target_link_libraries(${BINARY_NAME} PRIVATE vendor::nlohmann)
  list(APPEND pins "-DGODOT_BRIDGE=${godot_bridge}" "-DGODOT=${PHUB_GODOT_TEMPLATE}"
       "-DGODOT_EXTENSION=${godot_extension}" "-DGODOT_DLL=${PHUB_GODOT_DLL}")
endif()
if(TARGET PHubLocal)
  list(APPEND pins "-DLOCAL_LYNX=$<TARGET_FILE:PHubLocal>")
endif()
if(TARGET PHubLocal OR TARGET PHubLynx OR TARGET PHubSession OR TARGET PHubStorage OR TARGET PHubMedia OR TARGET PHubServiceDemo)
  set(lynx_dir "${CMAKE_BINARY_DIR}/helpers/lynx")
  set(sdk "${lynx_dir}/lynx-4.3.0")
  if(TARGET PHubLynx)
    list(APPEND pins "-DLYNX=$<TARGET_FILE:PHubLynx>")
  endif()
  list(APPEND pins "-DLYNX_DLL=${sdk}/lib/lynx.dll"
         "-DLYNX_JS=${sdk}/lynx_core.js" "-DLYNX_ICU=${sdk}/data/icudtl.dat")
  if(TARGET PHubServiceDemo)
    target_compile_definitions(${BINARY_NAME} PRIVATE "$<$<CONFIG:Debug>:PHUB_SERVICE_DEMO=1>")
    list(APPEND pins "-DSERVICE_DEMO=$<$<CONFIG:Debug>:$<TARGET_FILE:PHubServiceDemo>>")
  endif()
  if(TARGET PHubSession)
    list(APPEND pins "-DSESSION=$<TARGET_FILE:PHubSession>")
  endif()
  if(TARGET PHubMedia)
    target_include_directories(${BINARY_NAME} PRIVATE "${lynx_dir}")
    target_compile_definitions(${BINARY_NAME} PRIVATE PHUB_MEDIA_PREVIEW=1)
    target_link_libraries(${BINARY_NAME} PRIVATE vendor::nlohmann)
    list(APPEND pins "-DMEDIA=$<TARGET_FILE:PHubMedia>")
  endif()
  if(TARGET PHubStorage)
    list(APPEND pins "-DSTORAGE=$<TARGET_FILE:PHubStorage>")
  endif()
endif()
add_custom_target(phub_runtime_pins
  COMMAND "${CMAKE_COMMAND}" "-DOUT=${pin_dir}/runtime_pins.h" ${pins} -P "${CMAKE_CURRENT_SOURCE_DIR}/pins.cmake"
  VERBATIM)
add_dependencies(${BINARY_NAME} flutter_assemble phub_runtime_pins)

option(PHUB_WINDOWS_SMOKE "Build and install native runtime process tests" OFF)
if(PHUB_WINDOWS_SMOKE)
  if(PHUB_WEBVIEW2_SDK)
    add_executable(PHubWebStoreTest ../tests/web_store_smoke.cpp)
    target_compile_features(PHubWebStoreTest PRIVATE cxx_std_17)
    target_compile_definitions(PHubWebStoreTest PRIVATE NOMINMAX _WIN32_WINNT=0x0A00)
    install(TARGETS PHubWebStoreTest RUNTIME DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
  endif()
  add_executable(PHubSmoke ../tests/runtime_smoke.cpp runtime_manager.cpp)
  target_compile_features(PHubSmoke PRIVATE cxx_std_17)
  target_compile_options(PHubSmoke PRIVATE /utf-8)
  target_include_directories(PHubSmoke PRIVATE "${pin_dir}")
  target_compile_definitions(PHubSmoke PRIVATE NOMINMAX _WIN32_WINNT=0x0A00)
  target_link_libraries(PHubSmoke PRIVATE bcrypt user32)
  if(PHUB_GODOT_TEMPLATE)
    target_compile_definitions(PHubSmoke PRIVATE PHUB_GODOT_BRIDGE=1)
    target_link_libraries(PHubSmoke PRIVATE vendor::nlohmann "${PHUB_RIG_LIB}" advapi32 userenv ws2_32 ntdll dbghelp synchronization)
  endif()
  add_dependencies(PHubSmoke phub_runtime_pins)
  install(TARGETS PHubSmoke RUNTIME DESTINATION "${INSTALL_BUNDLE_LIB_DIR}" COMPONENT Runtime)
endif()

if(PHUB_VIDEO_HOOKS_LIB)
  target_link_libraries(${BINARY_NAME} PRIVATE "${PHUB_VIDEO_HOOKS_LIB}")
  target_link_options(${BINARY_NAME} PRIVATE
    "/EXPORT:phub_service_open" "/EXPORT:phub_service_step" "/EXPORT:phub_service_close")
endif()
