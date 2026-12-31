#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
from pathlib import Path
import sys,json,hashlib
sys.path.insert(0,'native/distribution')
from review import load,generated,GENERATED
folder=Path(sys.argv[1])
row=dict(id='approved',title='Approved',marketId='aaaaaaaa-1111-2222-3333-444444444444',
         engine='Lynx',role='companion',bridge='gameIntro',source='archive',
         bundle=hashlib.sha256(b'demo').hexdigest(),manifest='a'*64)
path=folder/'review.json'
path.write_text(json.dumps([row]))
(folder/'Catalog.swift').write_text(dict(generated(load(path)))[GENERATED/'Catalog.swift'])
PY
bash ../native/rig-runtime/agent-dylib.sh "${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}" "$out/libPHubRig.dylib"
swiftc -D PHUB_TASK_TEST -module-cache-path ios/.generated/roles/cache native/distribution/ReviewedApp.swift "$out/Catalog.swift" \
  macos/Runner/{MacAccount,HostScanner}.swift native/tests/OwnerMarketTests.swift -o "$out/test"
"$out/test"
