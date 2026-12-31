#!/bin/bash
# Validate the device executable without an installed run destination, signing,
# starting a simulator or packaging an app. Run flutter pub get and prepare
# build/native/stars_resources.inc and the iOS runtime archive first.
set -euo pipefail
# Keep Clang module identity stable through /tmp and workspace symlinks.
cd -P "$(dirname "$0")"
python3 ../native/distribution/review.py generate
out=.generated/check
phaser=${PHUB_PHASER_IOS_DIR:-../../native/phaser-runtime/out/ios-arm64}
rig=${PHUB_RIG_IOS_DIR:-../../native/rig-runtime/out/ios}
mkdir -p "$out"
for input in Flutter/Generated.xcconfig Runner/GeneratedPluginRegistrant.m \
             ../build/native/stars_resources.inc "$phaser/libphub_phaser.a" "$rig/libphub_rig_runtime.a"; do
  if [[ ! -s "$input" ]]; then
    echo "Missing $input. Prepare the Flutter project, embedded game and iOS archive first." >&2
    exit 1
  fi
done
flutter_root=$(sed -n 's/^FLUTTER_ROOT=//p' Flutter/Generated.xcconfig)
engine="$flutter_root/bin/cache/artifacts/engine/ios-release/Flutter.xcframework/ios-arm64"
if [[ ! -f "$engine/Flutter.framework/Flutter" ]]; then
  echo 'Missing iOS release engine. Run flutter precache --ios.' >&2
  exit 1
fi
sdk=$(xcrun --sdk iphoneos --show-sdk-path)
dev=$(xcode-select -p)/Platforms/iPhoneOS.platform/Developer
target=arm64-apple-ios15.0
clang_flags=(-target "$target" -isysroot "$sdk" -Wall -Wextra -Werror -O2)
includes=(-I../native/shared -I../native/phaser -I../../native/phaser-runtime/include -I../build/native)
xcrun --sdk iphoneos clang++ "${clang_flags[@]}" "${includes[@]}" -std=c++17 -fobjc-arc -fblocks \
  -c Runner/PHGameViewController.mm -o "$out/game.o"
xcrun --sdk iphoneos clang++ "${clang_flags[@]}" "${includes[@]}" -std=c++17 \
  -c ../native/shared/phub_stars.cpp -o "$out/stars.o"
# GeneratedPluginRegistrant imports Swift Pods as Clang modules.
glass="${PHUB_GLASS_IOS_DIR:-../build/ios/Release-iphoneos/liquid_glass_widgets}"
if [[ ! -s "$glass/liquid_glass_widgets.framework/liquid_glass_widgets" ]]; then
  echo "Missing iPhoneOS plugin. Run flutter build ios --release --no-codesign first." >&2
  exit 1
fi
xcrun --sdk iphoneos clang "${clang_flags[@]}" -F "$engine" -F "$glass" -fmodules -fmodules-cache-path="$PWD/$out/clang-cache" -fobjc-arc -fblocks \
  -c Runner/GeneratedPluginRegistrant.m -o "$out/registrant.o"

bash build-rig.sh "$out"
direct_objects=()
lynx_flags=()
lynx_libs=()
if [[ -f .generated/Lynx.xcconfig ]]; then
  lynx_flags=(-DPHUB_APPLE_DIRECT_PREVIEW=1 -F"$PWD/.generated/Frameworks")
  read -r -a frameworks <<< "$(sed -n 's/^PHUB_LYNX_LDFLAGS = -ObjC //p' .generated/Lynx.xcconfig)"
  lynx_libs=(-F"$PWD/.generated/Frameworks" "${frameworks[@]}" -Xlinker -ObjC)
fi
for source in Runner/PHOrbitController.mm ../native/apple/*.mm ../native/lynx/PHGameAgent.mm ../native/lynx/PHGameSession.mm ../native/lynx/PHCoachPipe.mm LynxHost/PHLynxController.mm ../native/web/PHWebSession.mm; do
  object="$out/$(basename "$source" .mm).o"
  xcrun --sdk iphoneos clang++ "${clang_flags[@]}" -std=c++17 -fobjc-arc -fblocks ${lynx_flags[@]+"${lynx_flags[@]}"} -c "$source" -o "$object"
  direct_objects+=("$object")
done

# Keep the standalone link probe on the same libraries as the Xcode target.
read -r -a libs <<< "$(sed -n 's/^PHUB_BASE_LDFLAGS = //p' Flutter/Phaser.xcconfig)"
swift_flags=(-sdk "$sdk" -target "$target" -swift-version 5 -F "$engine" \
             -module-cache-path "$PWD/$out/swift-cache" -parse-as-library)
xcrun --sdk iphoneos swiftc "${swift_flags[@]}" -module-name Runner -enable-testing \
  -emit-module -emit-module-path "$out/Runner.swiftmodule" -emit-executable \
  -import-objc-header Runner/Runner-Bridging-Header.h Runner/AppDelegate.swift Runner/RuntimeHost.swift Runner/DeviceMarket.swift ../native/distribution/{ReviewedApp,generated/Catalog}.swift Runner/DeviceBusiness.swift ../macos/Runner/MacConversations.swift ../macos/Runner/MacReplays.swift ../macos/Runner/AppleVideos.swift ../../plugins/phub_media/apple/*.swift ../macos/Runner/VideoPreparation.swift ../macos/Runner/MacRig.swift ../macos/Runner/MacLiveCoach.swift ../macos/Runner/MacCoachChannel.swift ../macos/Runner/MacDevices.swift ../macos/Runner/HostScanner.swift ../native/services/Scoreboard.swift ../macos/Runner/PublicMarket.swift ../macos/Runner/MacAccount.swift \
  "$out/game.o" "${direct_objects[@]}" "$out/stars.o" "$out/registrant.o" \
  -L"$phaser" -F"$out" ${lynx_libs[@]+"${lynx_libs[@]}"} "${libs[@]}" -framework Flutter -F "$glass" -framework liquid_glass_widgets \
  -Xlinker -rpath -Xlinker @executable_path/Frameworks -o "$out/Runner"
xcrun --sdk iphoneos swiftc "${swift_flags[@]}" -typecheck -I "$out" -F "$dev/Library/Frameworks" \
  -I "$dev/usr/lib" -module-name RunnerTests RunnerTests/RunnerTests.swift

# The native task host also has to link without Flutter or the business stack.
native_libs=()
for ((i=0; i<${#libs[@]}; ++i)); do
  if [[ "${libs[i]}" == -framework && "${libs[i+1]}" == PHubRig ]]; then
    i=$((i+1))
  else
    native_libs+=("${libs[i]}")
  fi
done
# The standalone game probe uses the no-model branch, without linking Rig.
xcrun --sdk iphoneos clang++ "${clang_flags[@]}" -std=c++17 -fobjc-arc -fblocks -c Runner/PHRig.mm -o "$out/no-model.o"
xcrun --sdk iphoneos swiftc -sdk "$sdk" -target "$target" -swift-version 5 -parse-as-library \
  -module-cache-path "$PWD/$out/swift-cache" -import-objc-header Runner/Runtime-Bridging-Header.h \
  Runner/RuntimeHost.swift Runner/DeviceMarket.swift ../macos/Runner/MacAccount.swift ../native/distribution/{ReviewedApp,generated/Catalog}.swift RunnerTests/NativeSmoke.swift "$out/no-model.o" "$out/game.o" "${direct_objects[@]}" "$out/stars.o" \
  -L"$phaser" ${lynx_libs[@]+"${lynx_libs[@]}"} "${native_libs[@]}" -o "$out/NativeSmoke"
if xcrun otool -L "$out/NativeSmoke" | grep -E '(Flutter|PHubRig)\.framework'; then exit 1; fi
file "$out/NativeSmoke"
xcrun lipo "$out/Runner" -verify_arch arm64
xcrun vtool -show-build "$out/Runner" | grep -E 'platform IOS$'
xcrun otool -L "$out/Runner" | grep -F '@rpath/Flutter.framework/Flutter'
xcrun otool -L "$out/Runner" | grep -F '@rpath/PHubRig.framework/PHubRig'
symbols=$(xcrun nm -gU "$out/PHubRig.framework/PHubRig")
for symbol in PHHasRig PHRunLocal PHBenchmark PHRunScore phub_game_run PHHasVision phub_godot_init phub_godot_command phub_godot_poll phub_godot_reset phub_task_call phub_task_free phub_model_verify phub_video_output phub_provider phub_rig_run phub_rig_coach; do
  grep -E " _$symbol$" <<< "$symbols"
done
if [[ -n ${PHUB_IOS_LLAMA_LIB:-} ]]; then
  grep -E ' _phub_llama_v2$' <<< "$symbols"
fi
file "$out/Runner"
