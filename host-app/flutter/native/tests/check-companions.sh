#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
import json, runpy, sys
from pathlib import Path
review = runpy.run_path('native/distribution/review.py')
out = Path(sys.argv[1])
rows = [dict(id=name,title=name,engine='Lynx',role='companion',bridge='gameIntro',
             source='archive',delegateSeat=name,manifest='a'*64,bundle='b'*64) for name in ('left','right')]
rows += [dict(id=name,title=name,engine='Lynx',role='table',bridge='ready',seats=['A','B'],
              source='table',manifest='a'*64,bundle='b'*64) for name in ('alpha','beta')]
layout=dict(id='alpha',bundle='b'*64,highlight='flag.id',
            lines=[['Turn ',{'field':'revision'},' ',{'field':'line'}],
                   ['Seen ',{'field':'flag.id','history':True,'join':','}]],
            result=['label','recap'])
(out/'alpha.json').write_text(json.dumps(layout))
path = out/'review.json'
path.write_text(json.dumps(rows))
for target, data in review['generated'](review['load'](path),out):
    if target.name == 'Catalog.swift':
        (out/target.name).write_text(data)
    if target.name == 'profiles.inc':
        (out/target.name).write_text(data)
PY
rig=${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}
if [[ -z ${PHUB_RIG_LIB:-} ]]; then
  cargo build --locked --manifest-path ../native/rig-runtime/Cargo.toml --target-dir ../native/rig-runtime/target
fi
mkdir -p "$out/Frameworks"
bash ../native/rig-runtime/agent-dylib.sh "$rig" "$out/Frameworks/libPHubRig.dylib"
ln -s Frameworks/libPHubRig.dylib "$out/libPHubRig.dylib"
xcrun --sdk macosx swiftc -D PHUB_TASK_TEST -parse-as-library -warnings-as-errors -module-cache-path ios/.generated/roles/cache \
  native/distribution/ReviewedApp.swift "$out/Catalog.swift" macos/Runner/{MacAccount,MacConversations,MacReplays}.swift \
  ios/Runner/DeviceBusiness.swift native/tests/CompanionTests.swift -o "$out/check"
"$out/check"

# Test the actual game agent with an offline provider callback, no GGUF.
# Use the fixture review without replacing the developer's distribution.
mkdir -p "$out"/native/{lynx,apple,distribution/generated}
cp native/lynx/PHGameAgent.{mm,h} "$out/native/lynx/"
cp native/apple/PHReviewedApps.h "$out/native/apple/"
cp "$out/profiles.inc" "$out/native/distribution/generated/"
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -Inative/lynx -framework Foundation \
  -framework AVFoundation "$out/native/lynx/PHGameAgent.mm" native/tests/CompanionModel.mm -o "$out/companion"
CFFIXED_USER_HOME="$out" HOME="$out" "$out/companion"
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -Inative/lynx -framework Foundation \
  -framework AVFoundation "$out/native/lynx/PHGameAgent.mm" native/godot/ControlTests.mm \
  -L"$out/Frameworks" -lPHubRig -Wl,-rpath,@executable_path/Frameworks -o "$out/controls"
"$out/controls"
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -framework Foundation \
  native/godot/PublicationTests.mm -L"$out/Frameworks" -lPHubRig -Wl,-rpath,@executable_path/Frameworks -o "$out/publications"
"$out/publications"
