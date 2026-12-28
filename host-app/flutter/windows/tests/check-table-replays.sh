#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
from pathlib import Path
import json,runpy,sys
review=runpy.run_path('helpers/review.py')
root=Path(sys.argv[1])
rows=[dict(id=name, title=name, engine="Lynx",role="table",bridge="ready",source="table",
           seats=["A"],manifest="a"*64,bundle="b"*64) for name in ("red","blue")]
layout=dict(id='red',bundle='b'*64,highlight='flag.id',
            lines=[['Turn ',{'field':'revision'},' ',{'field':'line'}],
                   ['Seen ',{'field':'flag.id','history':True,'join':','}]],
            result=['label','recap'])
(root/'red.json').write_text(json.dumps(layout))
path=root/'review.json'
path.write_text(json.dumps(rows))
review['generate'](review['load'](path),root,root)
PY
sdk=${FLUTTER_ROOT:-$(cd "$(dirname "$(command -v flutter)")/.." && pwd -P)}
include="$sdk/engine/src/flutter/shell/platform/common/client_wrapper/include"
"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$out" -isystem "$include" \
  -isystem "${JSON_INCLUDE:-$PWD/.cache/include}" tests/table_replays.cpp -o "$out/test"
"$out/test"
echo 'PASS table replay archive isolation'
