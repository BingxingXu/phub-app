#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
python3 native/distribution/review.py generate
direct=0
rig=()
output=build/PHubLynx
if [[ ${PHUB_SERVICE_DEMO:-0} == 1 ]]; then
  output=build/PHubLynxDemo
  rig+=(-DPHUB_SERVICE_DEMO=1 "${PHUB_DEMO_LIB:?Provide a service-demo static library}")
fi
lynx=()
for source in native/lynx/*.mm; do
  if [[ $source == native/lynx/PHGameSession.mm && ${PHUB_TABLES:-${PHUB_SEVEN:-0}} != 1 ]]; then continue; fi
  lynx+=("$source")
done
if [[ ${PHUB_TABLES:-${PHUB_SEVEN:-0}} == 1 ]]; then
  bash native/tables.sh verify >/dev/null
  lynx+=(-DPHUB_TABLES=1)
fi
if [[ ${PHUB_RIG_PROBE:-0} == 1 ]]; then
  [[ ${PHUB_SERVICE_DEMO:-0} != 1 ]] || exit 64
  output=build/PHubLynxRig
  rig=(-framework JavaScriptCore -DPHUB_RIG_PROBE ../native/rig-runtime/tests/probe/mac.mm "${PHUB_RIG_LIB:?}"
    -I"${LLAMA_SRC:?}/include" -I"$LLAMA_SRC/ggml/include"
    -L"${LLAMA_LIB:?}" -lllama -lggml -lggml-base "-Wl,-rpath,$LLAMA_LIB" -Wl,-dead_strip)
fi
if [[ ${PHUB_APPLE_DIRECT_PREVIEW:-0} == 1 ]]; then
  direct=1
  rig+=(-DPHUB_MAC_PINNED_HTTP=1 -lcurl)
  if [[ ${PHUB_MEDIA_CLEARKEY:-0} == 1 ]]; then
    media_root="${PHUB_MEDIA_FFMPEG_ROOT:-}"
    if [[ -n "$media_root" && -s "$media_root/include/libavformat/avformat.h" &&
          -s "$media_root/lib/libavformat.a" && -s "$media_root/lib/libavcodec.a" &&
          -s "$media_root/lib/libavutil.a" && -s ../plugins/phub_media/native/clear_key.hpp ]]; then
      rig+=(-DPHUB_MEDIA_CLEARKEY=1 -isystem "$media_root/include" "$media_root/lib/libavformat.a"
            "$media_root/lib/libavcodec.a" "$media_root/lib/libavutil.a")
    else
      echo 'ClearKey disabled. Supply the matching static FFmpeg 8 build in PHUB_MEDIA_FFMPEG_ROOT.' >&2
    fi
  fi
  python3 native/apple/suffixes.py "${JAVA_HOME:?Point JAVA_HOME at an OpenJDK distribution}/lib/security/public_suffix_list.dat" build/public_suffix.txt
fi
# clang runs outside Xcode and would otherwise require the build machine's macOS SDK.
MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-12.0} \
xcrun clang++ -std=c++17 -O2 -fobjc-arc -DPHUB_APPLE_DIRECT_PREVIEW="$direct" -DUSE_WEAK_SUFFIX_NAPI -isystem .sdk/include \
  -framework Cocoa -framework ImageIO -L.sdk/lib -lLynx -Wl,-rpath,@executable_path/../Frameworks \
  -framework Network -framework CFNetwork -framework Security -framework AVFoundation -framework QuartzCore -framework CoreGraphics -framework AVKit -framework CoreMedia \
  native/apple/*.mm "${lynx[@]}" native/Runner.mm ${rig[@]+"${rig[@]}"} -o "$output"
if [[ ${1:-false} == true ]]; then
  runtime=../native/phaser-runtime
  python3 native/phaser/fixture.py --engine
  xcrun clang++ -std=c++17 -O2 -fobjc-arc -framework Cocoa native/phaser/ViewportTests.mm -o build/ViewportTests
  build/ViewportTests "$runtime/tests/viewport.json"
  probe=()
  if [[ ${PHUB_ROUND_PROBE:-0} == 1 ]]; then probe=(-DPHUB_ROUND_PROBE); fi
  xcrun clang++ -std=c++17 -O2 -fobjc-arc ${probe[@]+"${probe[@]}"} -I"$runtime/include" -Ibuild \
    native/phaser/Runner.mm "$runtime/out/macos-arm64/libphub_phaser.a" \
    -framework Cocoa -framework AVFoundation -framework CoreGraphics -framework IOSurface -framework CoreText \
    -framework CoreGraphics -framework CoreFoundation -framework CoreServices \
    -framework Metal -framework QuartzCore -framework OpenGL -o build/PHubPhaser
  if otool -L build/PHubPhaser | grep -Ei 'Lynx|Flutter|WebKit'; then
    echo "Unexpected Phaser dependency" >&2
    exit 1
  fi
fi
