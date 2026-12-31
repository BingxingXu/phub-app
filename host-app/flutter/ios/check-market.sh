#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
python3 ../native/distribution/review.py generate
out=.generated/market
mkdir -p "$out/package"
bash packages.sh "$out/package"
# Exercise scan matching against tiny fixtures without accepting their digests in the host.
python3 -B - "$out/FixtureCatalog.swift" <<'PYTHON'
import hashlib, sys, tempfile
from pathlib import Path
sys.path.insert(0, '../native/distribution')
from review import load, default_review, GENERATED, generated
rows = load(default_review())
for row in rows:
    if row['engine']=='Lynx' and row['role']!='media':
        row['marketId'] = f'aaaaaaaa-1111-2222-3333-{rows.index(row)+1:012x}'
        row['manifest'] = hashlib.sha256(b'{}').hexdigest()
        row['bundle'] = hashlib.sha256(row['id'].encode()).hexdigest()
# Synthetic scripts have no access to real save migrations or replays.
with tempfile.TemporaryDirectory() as tmp, open(sys.argv[1], 'w') as out:
    fixtures = Path(tmp)
    out.write(dict(generated(rows, fixtures, fixtures/'game-migrations.json'))[GENERATED/'Catalog.swift'])
PYTHON
source ../native/tests/role-runtime.sh
bash "$role_runtime/agent-dylib.sh" "$role_archive" "$out/libPHubRig.dylib"
xcrun --sdk macosx swiftc -D PHUB_TASK_TEST ../macos/Runner/MacAccount.swift -parse-as-library -warnings-as-errors -module-cache-path "$out/cache" \
  ../native/distribution/ReviewedApp.swift "$out/FixtureCatalog.swift" Runner/DeviceMarket.swift RunnerTests/DeviceMarketSmoke.swift -o "$out/DeviceMarketSmoke"
"$out/DeviceMarketSmoke" "$out/package"
