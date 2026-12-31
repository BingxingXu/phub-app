#!/usr/bin/env bash
# Compare an actual signed helper with three independent host catalogs.
set -euo pipefail
cd "$(dirname "$0")/../.."
helpers="${1:-build/PHub Desktop.app/Contents/Helpers}"
name="${2:-ice-x}"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
source native/tests/role-runtime.sh
bash "$role_runtime/agent-dylib.sh" "$role_archive" "$out/libPHubRig.dylib"
cat > "$out/Test.swift" <<'SWIFT'
import Foundation
@main
struct PinCheck {
  @MainActor static func main() async throws {
    let args = CommandLine.arguments
    let market = MacMarket(helpers: URL(fileURLWithPath: args[1]), base: URL(fileURLWithPath: args[2]))
    let result: Result<Any,BusinessError> = await withCheckedContinuation { done in
      market.handle("verifyLaunch", args:["scope":"fixture", "id":args[3]], account:"fixture",
                    origin:nil, token:nil, isCurrent:{ true }) { done.resume(returning:$0) }
    }
    switch result {
    case .success(let value): guard args[4] == "valid", value as? Bool == true else { exit(1) }
    case .failure(let error): guard args[4] != "valid", error.code == "invalid" else { throw error }
    }
  }
}
SWIFT
for key in valid manifest bundle; do
  python3 -B - "$helpers" "$name" "$key" "$out" <<'PY'
import hashlib,sys
from pathlib import Path
sys.path.insert(0,'native/distribution')
from review import generated,GENERATED
root,name,key,out=sys.argv[1:]
folder=Path(root)/'PHub Lynx.app/Contents/Resources'/name
item=dict(id=name,engine='Lynx',title=name,role='standard',bridge='ready')
for field,file in [('manifest','app.json'),('bundle','main.lynx.bundle')]:
    data=(folder/file).read_bytes()
    item[field]=hashlib.sha256(data+(b'!' if field==key else b'')).hexdigest()
(Path(out)/'Catalog.swift').write_text(dict(generated([item]))[GENERATED/'Catalog.swift'])
PY
  swiftc -D PHUB_TASK_TEST -module-cache-path ios/.generated/roles/cache native/distribution/ReviewedApp.swift "$out/Catalog.swift" \
    macos/Runner/{MacAccount,MacMarket,PublicMarket}.swift "$out/Test.swift" -o "$out/test"
  "$out/test" "$helpers" "$out" "$name" "$key"
  echo "PASS signed helper against $key catalog"
done
