#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
from pathlib import Path
import json,runpy,sys
out=Path(sys.argv[1])
apple=runpy.run_path('native/distribution/review.py')
windows=runpy.run_path('windows/helpers/review.py')
def profile(name,digest,**options):
    return dict(id=name,title=options.pop('title',name),engine='Lynx',role='companion',bridge='gameIntro',
                source='archive',manifest='a'*64,bundle=digest*64,**options)
rows=[profile('one','1',marketId='aaaaaaaa-1111-2222-3333-444444444444'),
      profile('two','1',marketId='bbbbbbbb-1111-2222-3333-444444444444'),
      profile('legacy','2'),profile('twin','3',title='Shared'),profile('copy','3',title='Shared')]
path=out/'review.json'
for value in ['invalid',rows[0]['marketId'],rows[0]['marketId'].upper()]:
    path.write_text(json.dumps([rows[0],dict(rows[1],marketId=value)]))
    try: apple['load'](path)
    except ValueError: pass
    else: raise AssertionError('unexpected market identity accepted')
path.write_text(json.dumps(rows))
(out/'Catalog.swift').write_text(dict(apple['generated'](apple['load'](path)))[apple['GENERATED']/'Catalog.swift'])
windows['generate'](windows['load'](path),out)
PY
cat > "$out/main.swift" <<'SWIFT'
import Foundation
let a = "aaaaaaaa-1111-2222-3333-444444444444"
let b = "bbbbbbbb-1111-2222-3333-444444444444"
let unknown = "cccccccc-1111-2222-3333-444444444444"
func route(_ app: String, _ name: String? = nil, _ digest: String? = nil) -> String? {
  ReviewedApp.marketTarget(project: app, title: name, digest: digest.map { String(repeating:$0,count:64) })
}
precondition(route(a.uppercased(), "renamed") == "one")
precondition(route(b, "one") == "two")
precondition(route(a, nil, "1") == "one")
precondition(route(b, nil, "1") == "two")
precondition(route(unknown, "one") == nil && route(unknown,nil,"1") == nil)
precondition(route(a,nil,"2") == nil)
precondition(route(unknown,"legacy") == "legacy" && route(unknown,nil,"2") == "legacy")
precondition(route(unknown,"Shared") == nil && route(unknown,nil,"3") == nil)
SWIFT
cat > "$out/test.cpp" <<'CPP'
#include "packages.h"
#include <cassert>
int main() {
  using phub::packages::MarketTarget;
  std::string a="aaaaaaaa-1111-2222-3333-444444444444", b="bbbbbbbb-1111-2222-3333-444444444444";
  std::string unknown="cccccccc-1111-2222-3333-444444444444";
  std::string shared(64,'1'),legacy(64,'2'),dup(64,'3');
  assert(MarketTarget("AAAAAAAA-1111-2222-3333-444444444444","renamed")=="one");
  assert(MarketTarget(b,"one")=="two");
  assert(MarketTarget(a,"",shared)=="one" && MarketTarget(b,"",shared)=="two");
  assert(MarketTarget(unknown,"one").empty() && MarketTarget(unknown,"",shared).empty());
  assert(MarketTarget(a,"",legacy).empty());
  assert(MarketTarget(unknown,"legacy")=="legacy" && MarketTarget(unknown,"",legacy)=="legacy");
  assert(MarketTarget(unknown,"Shared").empty() && MarketTarget(unknown,"",dup).empty());
}
CPP
if [[ $(uname -s) == Darwin ]]; then
  xcrun swiftc -module-cache-path "$out/cache" native/distribution/ReviewedApp.swift "$out/"{Catalog,main}.swift -o "$out/apple"
  "$out/apple"
fi
c++ -std=c++17 -Wall -Wextra -Werror -I"$out" -Iwindows/helpers "$out/test.cpp" -o "$out/windows"
"$out/windows"
echo 'PASS market identity, rename, scan digest and ambiguous legacy template refusal'
