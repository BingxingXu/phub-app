#!/bin/bash
# Build a signed test helper without replacing the checkout's generated catalog.
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
out=$(cd -P "$out" && pwd)
app="$out/repo/host-app/flutter"
mkdir -p "$app"/{macos/Runner,build,ios/Runner,ios/RunnerTests} "$out/tools/distribution" "$out/input/probe"
export PHUB_DISTRIBUTION_DIR="$out/tools/distribution"
cp -R native "$app/"
cp macos/Runner/{PublicMarket,RuntimeManager,MacMarket,MacAccount}.swift "$app/macos/Runner/"
cp ios/Runner/DeviceMarket.swift "$app/ios/Runner/"
cp ios/RunnerTests/DeviceUpdateSmoke.swift "$app/ios/RunnerTests/"
ln -s "$PWD/../../sdk" "$out/repo/sdk"
source native/tests/role-runtime.sh
bash "$role_runtime/agent-dylib.sh" "$role_archive" "$out/input/libPHubRig.dylib"
cd "$app"
d="$out/input"
export PHUB_WEB_PROJECTS="$d"
umask 077
openssl ecparam -name prime256v1 -genkey -noout -out "$d/test.key"
openssl pkey -in "$d/test.key" -pubout -outform DER -out "$d/key.der"
catalog="$out/tools/distribution/desktop.json"
python3 -B - "$d" "$catalog" <<'PY'
from pathlib import Path
import json,sys,time,hashlib
sys.path.insert(0,'native/distribution')
import review
d,path=map(Path,sys.argv[1:])
old=b'<!doctype html><main style="height:30vh;background:red">Original</main><script>if(tt.getStorageSync("release")==="updated")tt.setStorageSync("release","restored")</script>'
new=b'<!doctype html><main style="height:50vh;background:green">Update</main><script>phub.agent.setRecentProgress({current:2,total:7}).then(()=>tt.setStorageSync("release","updated"))</script>'
(d/'probe/index.html').write_bytes(old)
(d/'baseline').write_bytes(old)
(d/'index.html').write_bytes(new)
profile=dict(id='probe',title='Test Game',engine='Web',bridge='ready',
             marketId='aaaaaaaa-1111-2222-3333-444444444444',bundle=hashlib.sha256(old).hexdigest(),
             updateKey=(d/'key.der').read_bytes()[-65:].hex())
path.write_text(json.dumps([profile]))
now=int(time.time())
grant=dict(appId=profile['marketId'],releaseId='bbbbbbbb-1111-2222-3333-444444444444',
           buildId='cccccccc-1111-2222-3333-444444444444',validFrom=now-60,expires=now+600,
           bytes=len(new),sha256=hashlib.sha256(new).hexdigest(),policy=review.update_policy(profile))
(d/'decision.json').write_text(json.dumps(grant))
PY
args=(python3 -B native/distribution/approval.py "$catalog" "$d/decision.json" "$d")
"${args[@]}" >"$d/message"
openssl dgst -sha256 -sign "$d/test.key" -out "$d/signature" "$d/message"
"${args[@]}" "$d/signature" > "$d/receipt"
rm "$d/test.key"
umask 022
python3 -B native/distribution/review.py generate
xcrun swiftc -D PHUB_TASK_TEST macos/Runner/MacAccount.swift -parse-as-library native/distribution/{ReviewedApp,generated/Catalog}.swift \
 ios/Runner/DeviceMarket.swift ios/RunnerTests/DeviceUpdateSmoke.swift -o "$d/device"
"$d/device" "$d"
mkdir -p build/Host.app/Contents/MacOS
cp native/web/Info.plist build/Host.app/Contents/
cp /usr/bin/true build/Host.app/Contents/MacOS/PHubWeb
bash native/web/embed.sh build/Host.app
codesign --force --sign - build/Host.app
xcrun clang++ -std=c++17 -fobjc-arc -framework Cocoa -framework WebKit -framework Security \
  native/web/PolicyTests.mm -o "$d/policy"
"$d/policy" "$d/probe/index.html"
PHUB_TEST_PROGRESS=r2/7 bash native/tests/check-mac-update.sh "$d/receipt" "$d/index.html" build/Host.app
