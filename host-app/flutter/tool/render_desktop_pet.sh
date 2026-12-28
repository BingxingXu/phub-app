#!/bin/bash
# Render the shipped character with the same mesh painter used by the chat UI.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${PHUB_AYATSURI_ROOT:-.sdk/ayatsuri2d-sdk-0.6.6-macos-universal}
mkdir -p build/pet
xcrun clang++ -std=c++17 -arch arm64 -dynamiclib -DPHUB_AYATSURI -I"$sdk/include" \
  native/avatar/bridge.cpp "$sdk/lib/libayatsuri_capi.a" -framework Security -framework SystemConfiguration \
  -o build/pet/libpet.dylib
# Keep the private painter private. Only the build tool loads the local SDK.
sed -e "s|import '../|import '../../lib/host/|g" -e "s|export '../|export '../../lib/host/|g" \
    -e "s|ffi.DynamicLibrary.process()|ffi.DynamicLibrary.open('build/pet/libpet.dylib')|" \
    lib/host/widgets/avatar_view.dart > build/pet/render_test.dart
cat >> build/pet/render_test.dart <<'DART'

void main() {
  test('desktop character idle cycle', () async {
    TestWidgetsFlutterBinding.ensureInitialized();
    final model = await _Model.load(File('android/app/src/main/assets/companion/avatar.zip').readAsBytesSync(), companionDigest);
    const width = 224, height = 448;
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder);
    for (int frame=0; frame<32; frame++) {
      final pose = model.render(.1,.7,0,0,-1,-2);
      canvas.save();
      canvas.translate((frame%8)*width.toDouble(),(frame~/8)*height.toDouble());
      canvas.clipRect(const Rect.fromLTWH(0,0,224,448));
      canvas.translate(-48, -16);
      _AvatarPainter(model.pages,pose).paint(canvas,const Size(320,480));
      canvas.restore();
    }
    final picture = recorder.endRecording();
    final image = await picture.toImage(width*8,height*4);
    final data = await image.toByteData(format:ui.ImageByteFormat.png);
    File('native/avatar/desktop-pet.png').writeAsBytesSync(data!.buffer.asUint8List());
    image.dispose();
    picture.dispose();
    model.dispose();
  });
}
DART
sed -i '' '1i\
import "dart:io" show File; import "package:flutter_test/flutter_test.dart";
' build/pet/render_test.dart
flutter test --no-pub --reporter expanded build/pet/render_test.dart
