#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out="$PWD/.cache/lynx"
mkdir -p "$out"
python3 -B helpers/review.py "$out"
"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror helpers/lynx/lifecycle_test.cpp -o "$out/lifecycle"
"$out/lifecycle"
echo "Lynx startup lifecycle checks passed"
[[ -n "${ZIG:-}" ]] || exit 0

archive="${PHUB_LYNX_SDK:-$out/lynx_sdk_windows_x64.zip}"
(cd "$out"; "${CMAKE:-cmake}" -DPHUB_LYNX_SDK="$archive" -P ../../helpers/lynx/sdk.cmake)
sdk="$out/lynx-4.3.0"
export ZIG_LOCAL_CACHE_DIR="$out/local" ZIG_GLOBAL_CACHE_DIR="$out/global"
flags=(-I"$out" -target x86_64-windows-gnu -std=c++17 -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00
       -DPHUB_LYNX_UPDATES=1 -DNOMINMAX -DUNICODE -D_UNICODE -DBUILDING_NODE_EXTENSION -DUSE_WEAK_SUFFIX_NAPI
       -Wall -Wextra -Werror -Wno-unused-parameter -isystem "$sdk/include")
libs=("$sdk/lib/lynx.dll.lib" -luser32 -lshell32 -lole32 -ldwmapi -lbcrypt)
if [[ "${PHUB_WINDOWS_MEDIA:-0}" == 1 ]]; then
  flags+=(-DPHUB_WINDOWS_MEDIA -isystem "${JSON_INCLUDE:?Set JSON_INCLUDE as in helpers/media/check.sh}")
  libs+=(.cache/media/{registration,player,bridge,http,policy}.obj
    -lwinhttp -lcrypt32 -lbcrypt -lws2_32 -ladvapi32 -luuid -lgdi32 -lmf -levr -lcomctl32 -lmfplat -lmfplay -lmfuuid)
fi
if [[ "${PHUB_WINDOWS_SESSION:-0}" == 1 || -n "${JSON_INCLUDE:-}" ]]; then
  "$ZIG" c++ "${flags[@]}" -isystem "${JSON_INCLUDE:?Set JSON_INCLUDE as in helpers/media/check.sh}" \
    -DPHUB_LYNX_GAME=1 -DPHUB_LYNX_PILOT=1 -c helpers/lynx/main.cpp -o "$out/PHubPilot.obj"
fi
if [[ "${PHUB_WINDOWS_SESSION:-0}" == 1 ]]; then
  # The standalone probe has no game/session bridge. Compile the integrated
  # window as well so callbacks and the verified script handoff are checked.
  "$ZIG" c++ "${flags[@]}" -isystem "${JSON_INCLUDE:?Set JSON_INCLUDE as in helpers/media/check.sh}" \
    -I../../native/rig-runtime -DPHUB_LYNX_GAME=1 -DPHUB_LYNX_PILOT=1 -DPHUB_SESSION_RELEASE=1 \
    -c helpers/lynx/main.cpp -o "$out/PHubSession.obj"
fi
build() {
  local target=$1 app=$2 mode=$3 expected=$4
  local bundle="$PWD/../build/miniapps/$app/dist/main.lynx.bundle"
  test "$(shasum -a 256 "$bundle" | cut -d' ' -f1)" = "$expected"
  printf '101 RCDATA "%s"\n' "$bundle" > "$out/$target.rc"
  "$ZIG" rc -- "$out/$target.rc" "$out/$target.res"
  "$ZIG" c++ "${flags[@]}" -DPHUB_LYNX_GAME="$mode" -c helpers/lynx/main.cpp -o "$out/$target.obj"
  "$ZIG" c++ -target x86_64-windows-gnu -municode -Wl,--subsystem,windows "$out/$target.obj" "$out/$target.res" \
    "${libs[@]}" -o "$out/$target.exe"
  file "$out/$target.exe" | grep -F 'PE32+ executable (GUI) x86-64'
  python3 - "$out/$target.exe" "$bundle" <<'PYTHON'
import pathlib, sys
exe, bundle = (pathlib.Path(p).read_bytes() for p in sys.argv[1:])
if bundle not in exe or b'flutter_windows.dll' in exe.lower():
    sys.exit("Missing embedded template or unexpected Flutter dependency")
for name in (b'BCryptVerifySignature', b'lynx.dll', b'lynx_view_load_template', b'napi_call_function_weak'):
    if name + b'\x00' not in exe:
        sys.exit("Missing Lynx symbol " + name.decode())
PYTHON
}
while read -r target id mode digest; do
  build "$target" "$id" "$mode" "$digest"
done < <(python3 -B - <<'PYTHON'
import runpy
review = runpy.run_path('helpers/review.py')
for row in review['load']():
    if row.get('role') in ('companion', 'standard'):
        companion = row['role'] == 'companion'
        print('PHubLynx' if companion else 'PHubStorage', row['id'], int(companion), row['bundle'])
PYTHON
)
