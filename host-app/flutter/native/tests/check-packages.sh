#!/bin/bash
# Two independent synthetic packages per engine. No game code is executed.
set -euo pipefail
cd "$(dirname "$0")/../.."
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
root="$temp/phub-app/host-app/flutter/native"
mkdir -p "$root"/{web,godot,distribution,shared,phaser} "$temp/tools/distribution"
cp native/phaser/AppleLan.h "$root/phaser/"
cp native/shared/lan_room.h "$root/shared/"
cp native/shared/recent_progress.h native/shared/phub_stars.{cpp,h} "$root/shared/"
export PHUB_DISTRIBUTION_DIR="$temp/tools/distribution"
cp native/distribution/review.py "$root/distribution/"
mkdir -p "$root/apple"
cp native/apple/{PHLynxApproval,PHReviewedApps,PHRecentProgress}.h "$root/apple/"
cp native/web/PHWebSession.{h,mm} "$root/web/"
cp native/godot/{build.py,PhubGame.gd} "$root/godot/"
python3 - "$temp" <<'PY'
import hashlib, json, struct, sys
from pathlib import Path
root = Path(sys.argv[1])
rows = []
resources = []
for app in ('one','two'):
    digest = hashlib.sha256(('stage-'+app).encode()).hexdigest()
    rows.append(dict(id='stage-'+app, title=app, engine='Phaser', bridge='snapshot', bundle=digest,
                     viewport=dict(width=320 if app=='one' else 640,height=180), audio=[app+'.wav']))
    for name in ['game.js','one.wav','two.wav']:
        resources.append('{"'+digest+'","'+name+'",(const uint8_t *)"'+app+'",3}')

    html = app.encode()
    pack = struct.pack('<4s5I', b'GDPC',2,4,4,1,0) + html
    (root/(app+'.pck')).write_bytes(pack)
    for engine, bridge, data, name in [('Web','ready',html,'web-'+app), ('Godot','published' if app=='two' else 'orbitStatus',pack,app)]:
        rows.append(dict(id=name,title=name,engine=engine,bridge=bridge,bundle=hashlib.sha256(data).hexdigest()))
(root/'stars_resources.inc').write_text('static const Resource resources[] = {' + ','.join(resources) + '};')
(root/'tools/distribution/desktop.json').write_text(json.dumps(rows))
PY
python3 "$root/distribution/review.py" generate
cat > "$root/verify.mm" <<'OBJC'
#import "web/PHWebSession.mm"
#include <cassert>
int main() {
  @autoreleasepool {
    for (NSString *key in @[@"one",@"two"]) {
      NSData *data = [key dataUsingEncoding:NSUTF8StringEncoding];
      assert(trustedHTML(data, [@"web-" stringByAppendingString:key]));
      assert(!trustedHTML(data, key));
      assert(PHGodotDigest(key).length == 64);
    }
    assert(!trustedHTML([@"one" dataUsingEncoding:NSUTF8StringEncoding], @"web-two"));
    assert([PHGodotBridge(@"one") isEqual:@"orbitStatus"]);
    assert([PHGodotBridge(@"two") isEqual:@"published"]);
    assert(!PHGodotDigest(@"web-one"));
    assert(![PHGodotDigest(@"one") isEqual:PHGodotDigest(@"two")]);
  }
}
OBJC
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Werror -framework Cocoa -framework WebKit -framework Security "$root/verify.mm" -o "$temp/test"
"$temp/test"
cat > "$temp/stage.cpp" <<'CPP'
#include "phub_stars.h"
#include <cassert>
#include <cstdlib>
#include <cstring>
struct PhGame {};
static PhGame game;
static int sounds;
static const char *expected;
static void play(void *, const uint8_t *bytes, size_t n, double) {
  assert(n == 3 && !memcmp(bytes, expected, n));
  ++sounds;
}
PhGame *ph_open(const PhConfig *config, PhHost host, PhError *) {
  if (host.emit) {
    assert(config->host_json && !strcmp(config->host_json,R"({"recentProgressV1":true})"));
    host.emit(host.user,"recentProgress",R"({"frame":"c","id":1})");
  } else assert(!config->host_json);
  assert(config->height == 180 && config->width == (!strcmp(expected,"one") ? 320u : 640u));
  size_t n = 0;
  auto data = host.read(host.user, false, "game.js", &n);
  assert(data && n == 3 && !memcmp(data, expected, n));
  free(data);
  assert(!host.read(host.user, true, "game.js", &n));
  host.audio(host.user, "one.wav", 1);
  assert(sounds == (!strcmp(expected,"one") ? 1 : 0));
  host.audio(host.user, "two.wav", 1);
  assert(sounds == 1);
  return &game;
}
int main() {
  PhStarsHost host{"unknown", nullptr, play};
  PhError error{};
  assert(!ph_stars_open(&host, &error) && error.code == PH_DENIED);
  host.appID = "stage-one";
  expected = "one";
  assert(ph_stars_open(&host, &error));
  host.appID = "stage-two";
  sounds = 0;
  expected = "two";
  assert(ph_stage_open(&host, &error, [](void *ptr, const char *type, const char *payload) {
    assert(ptr && !strcmp(type,"recentProgress") && !strcmp(payload,R"({"frame":"c","id":1})"));
  }));
}
CPP
xcrun clang++ -std=c++17 -Wall -Werror -I"$root/shared" -I"$temp" -I../native/phaser-runtime/include \
  "$root/shared/phub_stars.cpp" "$temp/stage.cpp" -o "$temp/stage"
"$temp/stage"
if [[ -n ${PHUB_GODOT_MAC_ZIP:-} ]]; then
  mkdir -p "$root/../android/app/src/main/assets/licenses"
  cp android/app/src/main/assets/licenses/godot-4.4.1.txt "$root/../android/app/src/main/assets/licenses/"
  unset PHUB_GODOT_PACK
  PHUB_GODOT_PACKS="$temp" python3 -B "$root/godot/build.py" "$temp/Test.app" "$PHUB_GODOT_MAC_ZIP"
  for app in one two; do
    contents="$temp/Test.app/Contents/Helpers/$app.app/Contents"
    test -x "$contents/MacOS/PHubEngine"
    cmp "$temp/$app.pck" "$contents/Resources/game.pck"
    grep -q "PHub/Godot/$app\"" "$contents/MacOS/override.cfg"
  done
fi
echo 'PASS per-app Web, Phaser and Godot package selection'
