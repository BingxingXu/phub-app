#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B ../native/tests/counter_fixture.py "$out"
python3 -B - "$out" <<'PY'
from pathlib import Path
import json,runpy,sys
root=Path(sys.argv[1])
rows=json.loads((root/'services.json').read_bytes())
runpy.run_path('helpers/services.py')['generate'](rows,root,root)
PY
cat > "$out/windows.h" <<'HEADER'
using HWND = void*;
using ULONGLONG = unsigned long long;
inline ULONGLONG GetTickCount64() { return 1; }
HEADER
sdk=${FLUTTER_ROOT:-$(cd "$(dirname "$(command -v flutter)")/.." && pwd -P)}
include="$sdk/engine/src/flutter/shell/platform/common/client_wrapper/include"
"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$out" -isystem "$include" \
  -isystem "${JSON_INCLUDE:-$PWD/.cache/include}" tests/counters.cpp -o "$out/test"
"$out/test"
echo 'PASS counter routing, state, authorization and private command isolation'

if [[ -n ${QUICKJS_SRC:-} ]]; then
  q=$QUICKJS_SRC
  "${CC:-cc}" -std=gnu11 -D_GNU_SOURCE "-DCONFIG_VERSION=\"$(cat "$q/VERSION")\"" \
    -I"$out" -I"$q" tests/counter_worker.c helpers/business/score_js.c \
    "$q"/{quickjs,dtoa,libregexp,libunicode,cutils}.c -lm -lpthread -ldl -o "$out/worker"
  (cd "$out" && ./worker)
  echo 'PASS QuickJS read, write and stale revision refusal across two services'
fi
