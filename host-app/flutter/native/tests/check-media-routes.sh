#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
import hashlib,json,sys
from pathlib import Path
sys.path.insert(0,'native/distribution')
from review import generated,load,GENERATED
root = Path(sys.argv[1])
rows = []
for name,feature in [('alpha','backupSources'),('beta','splitTracks')]:
    folder = root/'PHubApps'/name
    folder.mkdir(parents=True)
    manifest = json.dumps(dict(hostCapabilities=dict(required=[feature],optional=[]))).encode()
    (folder/'app.json').write_bytes(manifest)
    (folder/'main.lynx.bundle').write_bytes(name.encode())
    rows.append(dict(id=name,title=name,engine='Lynx',bridge='ready',source='preview',role='media',
                     storage=True,onlyKey='source',windowsPolicy='a'*64,
                     bundle=hashlib.sha256(name.encode()).hexdigest(),manifest=hashlib.sha256(manifest).hexdigest()))
path = root/'catalog.json'
path.write_text(json.dumps(rows))
(root/'Catalog.swift').write_text(dict(generated(load(path)))[GENERATED/'Catalog.swift'])
PY
flags=(-swift-version 5 -warnings-as-errors -module-cache-path "$out/cache" native/distribution/ReviewedApp.swift "$out/Catalog.swift")
xcrun swiftc "${flags[@]}" native/tests/MediaRouteTests.swift -o "$out/routes"
"$out/routes"
cat > "$out/main.swift" <<'SWIFT'
import Foundation
let root = URL(fileURLWithPath:CommandLine.arguments[1])
let market = DeviceMarket(bundle:root,support:root)
let versions = ["backupSources":1, "splitTracks":1]
for (id,key) in [("alpha","backupSources"),("beta","splitTracks")] {
  let row = market.mediaFeatures(id, versions:versions)
  precondition(row?["required"] as? [String] == [key])
  precondition(market.mediaFeatures(id, versions:[key:2]) == nil)
  precondition(market.mediaFeatures(id, versions:[:]) == nil)
}
try Data("{}".utf8).write(to:market.packages.appendingPathComponent("alpha/app.json"))
precondition(market.mediaFeatures("alpha", versions:versions) == nil)
precondition(market.mediaFeatures("beta", versions:versions) != nil)
print("PASS per-package media capabilities and modified manifest refusal")
SWIFT
xcrun swiftc "${flags[@]}" -D PHUB_TASK_TEST macos/Runner/MacAccount.swift ios/Runner/DeviceMarket.swift "$out/main.swift" -o "$out/catalog"
"$out/catalog" "$out"
