#!/usr/bin/env bash
# Compile the Windows runner on a non-Windows development machine. Does not
# link Flutter or the runtime DLL, or substitute for a Windows device test.
set -euo pipefail
cd "$(dirname "$0")"
sdk=${FLUTTER_ROOT:-$(cd "$(dirname "$(command -v flutter)")/.." && pwd -P)}
platform="$sdk/engine/src/flutter/shell/platform"
[[ -f "$platform/windows/public/flutter_windows.h" ]] || {
  echo "Set FLUTTER_ROOT to the Flutter SDK checkout with engine sources." >&2
  exit 1
}
out="$PWD/../build/windows-check"
mkdir -p "$out"
root="$PWD"
tool="${CMAKE:-cmake}"
(cd "$out"; "$tool" "-DPHUB_WEBVIEW2_SDK=${PHUB_WEBVIEW2_SDK:-}" \
  "-DPHUB_GODOT_TEMPLATE=${PHUB_GODOT_TEMPLATE:-}" \
  "-DPHUB_GODOT_PCK=${PHUB_GODOT_PCK:-}" \
  -P "$root/helpers/assets.cmake")
"$tool" "-DOUT=$out/runtime_pins.h" -P runner/pins.cmake
sources=(runner/*.cpp helpers/phaser_main.cpp tests/runtime_smoke.cpp flutter/generated_plugin_registrant.cc)
extra=()
for plugin in flutter/ephemeral/.plugin_symlinks/*/windows/include; do
  if [[ -d "$plugin" ]]; then extra+=(-isystem "$plugin"); fi
done
if [[ -n "${PHUB_WEBVIEW2_SDK:-}" ]]; then
  extra+=(-isystem "$PHUB_WEBVIEW2_SDK/build/native/include")
  sources+=(helpers/web_main.cpp helpers/web_session.cpp tests/web_store_smoke.cpp)
fi
json_include="${JSON_INCLUDE:-${LLAMA_SRC:-$PWD/.cache}/vendor}"
if [[ ! -f "$json_include/nlohmann/json.hpp" ]]; then json_include="$PWD/.cache/deps"; fi
[[ -f "$json_include/nlohmann/json.hpp" ]] || { echo "Set JSON_INCLUDE to nlohmann's parent" >&2; exit 1; }
extra+=(-isystem "$json_include")
for source in "${sources[@]}"; do
  echo "Compiling $source"
  if [[ "$source" == runner/runtime_manager.cpp ]]; then
    # Always compile the integrated adapter. Only native MSVC builds link
    # the actual Rust transport into the Godot-enabled smoke executable.
    "${ZIG:-zig}" c++ -target x86_64-windows-gnu -std=c++17 -Wall -Wextra -Werror \
      -Wno-unused-parameter -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE \
      -I. -I"$out" -I"$out/reviewed" "${extra[@]}" -I../native/shared -DPHUB_GODOT_BRIDGE=1 -DPHUB_GODOT_PILOT=1 \
      -c "$source" -o "$out/godot_pilot.obj"
  fi
  "${ZIG:-zig}" c++ -target x86_64-windows-gnu -std=c++17 \
    -Wall -Wextra -Werror -Wno-unused-parameter \
    -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE \
    -I. -I"$out" -I"$out/reviewed" ${extra[@]+"${extra[@]}"} -I../native/shared -I../../native/phaser-runtime/include \
    -isystem "$platform/windows/client_wrapper/include" \
    -isystem "$platform/common/client_wrapper/include" \
    -isystem "$platform/common/client_wrapper/include/flutter" \
    -isystem "$platform/windows/public" -isystem "$platform/common/public" \
    -c "$source" -o "$out/${source##*/}.obj"
done

# Generate only an import library from the Windows build's real exports. This
# validates the PE imports, not the MSVC runtime DLL nor any frame output.
python3 - "$out/phaser.def" <<'PY'
import ast, pathlib, sys
source = pathlib.Path("../../native/phaser-runtime/tools/windows.py").read_text()
exports = next(ast.literal_eval(node.value) for node in ast.walk(ast.parse(source))
               if isinstance(node, ast.Assign) and getattr(node.targets[0], 'id', '') == 'exports')
pathlib.Path(sys.argv[1]).write_text('LIBRARY phub_phaser.dll\nEXPORTS\n' + '\n'.join(exports) + '\n')
PY
zig=${ZIG:-zig}
"$zig" dlltool -m i386:x86-64 -d "$out/phaser.def" -l "$out/phaser.lib"
"$zig" c++ -target x86_64-windows-gnu -municode -Wl,--subsystem,windows "$out"/{phaser_main,phaser_window,win32_window}.cpp.obj \
  "$out/phaser.lib" -ldwmapi -lshcore -lwinmm -lshell32 -lole32 -luuid -luser32 -lgdi32 -ladvapi32 -lws2_32 -liphlpapi -o "$out/PHubPhaser.exe"
"$zig" c++ -target x86_64-windows-gnu "$out"/{runtime_smoke,runtime_manager}.cpp.obj \
  -lbcrypt -luser32 -o "$out/PHubSmoke.exe"
python3 tests/check_pe.py "$out"/{PHubPhaser,PHubSmoke}.exe
if [[ -n "${PHUB_WEBVIEW2_SDK:-}" ]]; then
  # Resource compilers may interpret an absolute Unix input as an option.
  rc=("$zig" rc)
  if [[ -n "${PHUB_TEST_RESINATOR:-}" ]]; then rc=("$PHUB_TEST_RESINATOR"); fi
  (cd "$out"; "${rc[@]}" -- entry.rc entry.res)
  "$zig" c++ -target x86_64-windows-gnu -municode -Wl,--subsystem,windows "$out/web_main.cpp.obj" "$out/web_session.cpp.obj" "$out/entry.res" \
    -lole32 -lshlwapi -lshell32 -luuid -luser32 -lbcrypt -lws2_32 -liphlpapi -o "$out/PHubWeb.exe"
  "$zig" c++ -target x86_64-windows-gnu "$out/web_store_smoke.cpp.obj" -o "$out/PHubWebStoreTest.exe"
  python3 tests/check_pe.py "$out/PHubWeb.exe" "$out/PHubWebStoreTest.exe"
fi
