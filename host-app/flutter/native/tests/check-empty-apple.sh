#!/bin/bash
# Fresh host checkout without distribution inputs or compiled sample resources.
set -euo pipefail
cd "$(dirname "$0")/../.."
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
host="$stage/checkout/phub-app/host-app/flutter"
mkdir -p "$host/native/distribution" "$host/ios"
unset PHUB_DISTRIBUTION_DIR
cp native/distribution/{review.py,ReviewedApp.swift} "$host/native/distribution/"
cp -R native/shared "$host/native/"
cp ios/packages.sh "$host/ios"
python3 "$host/native/distribution/review.py" generate
bash "$host/ios/packages.sh" "$stage/Guest.app"
python3 - "$stage/Guest.app/PHubApps" <<'PY'
import json,sys
from pathlib import Path
folder=Path(sys.argv[1])
assert sorted(p.name for p in folder.iterdir()) == ['services.json']
assert all(json.loads(p.read_bytes()) == [] for p in folder.iterdir())
PY
xcrun clang++ -std=c++17 -Wall -Werror -fsyntax-only -I../native/phaser-runtime/include "$host/native/shared/phub_stars.cpp"
xcrun swiftc -module-cache-path "$stage/cache" -typecheck "$host/native/distribution/"{ReviewedApp,generated/Catalog}.swift \
  ios/Runner/DeviceMarket.swift macos/Runner/{RuntimeManager,MacMarket,MacAccount,PublicMarket}.swift
echo 'PASS empty Apple distribution, no fixture assets or grants'
