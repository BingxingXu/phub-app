#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
app="build/PHub Desktop.app"
case "${1:-run}" in
  run|build|build-games|build-host)
    [[ $(uname -sm) == "Darwin arm64" ]] || { echo "Requires Apple silicon macOS"; exit 1; }
    mkdir -p .sdk build
    review=native/distribution/review.py
    python3 "$review" generate
    engines=$(python3 "$review" engines)
    games=false
    media=false
    if [[ ${1:-run} == build-host ]]; then
      export PHUB_RIG=1
      if [[ $engines == *Web* ]]; then export PHUB_WEB=1; fi
      if [[ $engines == *Godot* ]]; then export PHUB_GODOT=1; fi
      : "${LLAMA_SRC:?Set LLAMA_SRC as documented in ../native/rig-runtime/README.md}"
      : "${LLAMA_LIB:?Set LLAMA_LIB as documented in ../native/rig-runtime/README.md}"
      [[ ${PHUB_GODOT:-0} != 1 ]] || test -s "${PHUB_GODOT_MAC_ZIP:-native/godot/out/macos.zip}" || {
        echo 'Prepare the pinned Godot engine with bash native/godot/prepare.sh first' >&2
        exit 1
      }
    fi
    if [[ ${PHUB_APPLE_DIRECT_PREVIEW:-0} == 1 ]]; then
      media=true
      ids=$(python3 "$review" media)
      [[ -n $ids ]] || { echo 'No reviewed media entries' >&2; exit 1; }
      for id in $ids; do
        [[ -s "${PHUB_MINIAPPS_DIR:-../../../miniapps}/$id/dist/main.lynx.bundle" ]] || {
          echo "Build reviewed media entry $id before enabling preview" >&2
          exit 1
        }
      done
    fi
    if [[ $engines == *Phaser* && ( ${1:-run} == build-games || ${1:-run} == build-host ) ]]; then
      games=true
      python3 native/phaser/fixture.py
      bash ../native/phaser-runtime/tools/build.sh macos-arm64
    fi
    zip=.sdk/lynx-4.3.0.zip
    if [[ ! -f $zip ]]; then
      curl -fL --retry 2 https://github.com/lynx-family/lynx/releases/download/4.3.0/lynx_sdk_macos_arm64.zip -o "$zip.part"
      mv "$zip.part" "$zip"
    fi
    echo "827dcf088f785ac987737ecbff35bce8c37315d4011c25073d01f04f37cfc79d  $zip" | shasum -a 256 -c -
    unzip -qo "$zip" -d .sdk
    export MINIAPP_OUTPUT="$PWD/build/miniapps"
    archives=$(python3 "$review" archives)
    for id in $archives; do
      (cd "${PHUB_MINIAPPS_DIR:-../../../miniapps}" && bun tools/check-miniapps.ts "$id")
    done
    if [[ ${PHUB_TABLES:-${PHUB_SEVEN:-0}} == 1 ]]; then
      bash native/tables.sh build
    fi
    if [[ -z ${XCODE_XCCONFIG_FILE:-} && $(xcodebuild -version) == "Xcode 27."* ]]; then
      export XCODE_XCCONFIG_FILE="$PWD/macos/Runner/Configs/Xcode27.xcconfig"
    fi
    flutter pub get --offline || flutter pub get
    mode=--release
    if [[ ${PHUB_SERVICE_DEMO:-0} == 1 ]]; then mode=--debug; fi
    device_flags=()
    if [[ -n ${PHUB_DEVICE_PACKAGE_DIR:-} ]]; then
      reviewed_flags=$(python3 -B native/services/device_package.py --flags "$PHUB_DEVICE_PACKAGE_DIR/device-defines.json")
      while IFS= read -r flag; do device_flags+=("$flag"); done <<< "$reviewed_flags"
    fi
    flutter build macos "$mode" ${device_flags[@]+"${device_flags[@]}"} --no-pub --dart-define=PHUB_GAMES="$games" --dart-define=PHUB_MEDIA="$media"
    bash native/compile.sh "$games"
    bash native/embed.sh "$games"
    if [[ ${1:-run} == run ]]; then open "$app"; fi
    ;;
  smoke) PHUB_SMOKE=1 "$app/Contents/MacOS/PHub Desktop" ;;
  smoke-games) PHUB_SMOKE=games "$app/Contents/MacOS/PHub Desktop" ;;
  *) echo "Usage: ./demo.sh [build|run|smoke|build-games|build-host|smoke-games]" >&2; exit 64 ;;
esac
