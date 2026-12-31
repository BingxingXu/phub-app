#!/bin/bash
# No simulator or installed app required. Optional flags exercise the real Rust libraries.
set -euo pipefail
cd "$(dirname "$0")/../../../../flutter"
temp=$(mktemp -d "/private/tmp/phub-apple-test.XXXXXXXX")
trap 'rm -rf "$temp"' EXIT
src=../plugins/phub_media/apple
# Generate the empty test catalog without mutating the host's generated files or reading account grants.
env -u PHUB_DISTRIBUTION_DIR python3 -IB - > "$temp/Catalog.swift" <<'PY'
import runpy
generate = runpy.run_path("native/distribution/review.py")["generated"]
print(next(source for path, source in generate([]) if path.name == "Catalog.swift"))
PY
ffmpeg -v error -f lavfi -i color=black:s=160x90:r=8:d=12 -c:v libx264 -an "$temp/fixture.mp4"
ffmpeg -v error -itsoffset 0.023 -i "$temp/fixture.mp4" -c copy "$temp/delayed.mp4"
target=arm64-apple-macos12
flags=()
source native/tests/role-runtime.sh
bash "$role_runtime/agent-dylib.sh" "$role_archive" "$temp/libPHubRig.dylib"
swift=(-D PHUB_TASK_TEST)
if [[ -n ${PHUB_VIDEO_RIG_LIB:-} ]]; then
  flags+=(-DPHUB_VIDEO_PREP=1)
  swift+=("$PHUB_VIDEO_RIG_LIB")
fi
if [[ -n ${PHUB_VIDEO_HOOKS_LIB:-} ]]; then
  swift+=(-D PHUB_VIDEO_HOOKS -I ../native/service-runtime/video "$PHUB_VIDEO_HOOKS_LIB")
fi
if [[ -n ${PHUB_SHERPA_ROOT:-} ]]; then
  flags+=(-DPHUB_SHERPA=1 -I "$PHUB_SHERPA_ROOT/include")
  swift+=(-D TEST_VIDEO_AUDIO "$PHUB_SHERPA_ROOT"/lib/*.a -framework CoreML -framework Accelerate)
  model="$temp/Library/Application Support/PHub/Voices-v1/video-zipformer-20240415"
  mkdir -p "$model"
  cp "${PHUB_AUDIO_FIXTURE:?set the model directory}"/{model.int8.onnx,class_labels_indices.csv} "$model/"
  ffmpeg -v error -stream_loop -1 -i "${PHUB_WAV_FIXTURE:?set the test WAV path}" -t 12 -c:a aac -ar 16000 -ac 1 "$temp/audio.m4a"
fi
for file in android/app/src/main/cpp/ltvox/engine/{live8,stream8,text8}.cpp native/voice/speech.cpp; do
  xcrun clang++ -std=c++17 -target "$target" -fwrapv -fno-strict-aliasing -fno-delete-null-pointer-checks \
    -DCH8_C3_TILES -DCH8_RING -DCH8_MAX_PHONES=256 -DCH8_DMA_FRAMES=1 -DCH16_MORE \
    ${flags[@]+"${flags[@]}"} -c "$file" -o "$temp/$(basename "$file" .cpp).o"
done
xcrun swiftc -target "$target" -whole-module-optimization -parse-as-library -swift-version 5 \
  -module-cache-path "$temp/cache" -module-name MediaTests -I native/voice native/voice/VoiceModels.swift \
  native/distribution/ReviewedApp.swift "$temp/Catalog.swift" \
  macos/Runner/{MacAccount,MacDevices,MacCoachChannel,MacLiveCoach,MacRig,MacReplays,MacConversations,AppleVideos,VideoPreparation,PublicMarket,HostScanner,MacMarket}.swift \
  "$src/"*.swift "$src/tests/MediaTests.swift" "$temp/"*.o ${swift[@]+"${swift[@]}"} \
  -Xlinker -dead_strip -lc++ -o "$temp/tests"
CFFIXED_USER_HOME="$temp" "$temp/tests" "$temp"
