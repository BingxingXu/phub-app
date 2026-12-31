#!/usr/bin/env bash
# Run the same saved profile through different generated catalogs.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ $(uname -s) != Darwin && "${PHUB_SKIP_WINDOWS:-0}" == 1 ]]; then
  echo "No migration test platform selected" >&2
  exit 64
fi
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
python3 -B - "$out" <<'PY'
import json,runpy,sys
from pathlib import Path
out=Path(sys.argv[1])
apple=runpy.run_path('native/distribution/review.py')
windows=runpy.run_path('windows/helpers/review.py')
companion=dict(id='runner', title='Renamed', engine='Lynx',role='companion',source='archive',
               manifest='a'*64,bundle='b'*64,bridge='gameIntro')
table=dict(companion,id='puzzle',title='Puzzle',role='table',source='table',seats=['blue','red'],bridge='ready')
replays=out/'replays'
replays.mkdir()
(replays/'puzzle.json').write_text(json.dumps(dict(id=table['id'],bundle=table['bundle'],
    lines=[["Found ",{"field":"detail.name"}]],highlight="detail.name",result=["label"])))
mapping=out/'owners.json'
mapping.write_text(json.dumps({row['role']:{key:row[key] for key in ('id','bundle','manifest')}
                               for row in [companion,table]}))
others=[dict(companion,id='other'),dict(table,id='twin')]
full=others+[table,companion]
# Keep the same profile through removal and reinstallation. A different
# project with identical code and seats must never inherit its assignments.
for stage,rows in [('empty',[]),('other',others),('partial',others+[companion]),
                   ('both',full),('removed',others),('restored',list(reversed(full)))]:
    dest=out/stage
    dest.mkdir()
    file=dest/'apps.json'
    file.write_text(json.dumps(rows))
    catalog=apple['load'](file)
    for path,data in apple['generated'](catalog,replay_root=replays,migration_path=mapping):
        if path.name=='Catalog.swift': (dest/path.name).write_text(data)
    windows['generate'](windows['load'](file),dest,replay_root=replays,migration_path=mapping)
    if stage=='both':
        runpy.run_path('windows/helpers/services.py')['generate']([],out,dest)
PY
source native/tests/role-runtime.sh
if [[ $(uname -s) == Darwin ]]; then
  bash "$role_runtime/agent-dylib.sh" "$role_archive" "$out/libPHubRig.dylib"
fi
for stage in empty other partial both removed restored; do
  folder="$out/$stage"
  if [[ $(uname -s) == Darwin ]]; then
    ln -s ../libPHubRig.dylib "$folder/libPHubRig.dylib"
    swiftc -D PHUB_TASK_TEST -parse-as-library -warnings-as-errors -module-cache-path ios/.generated/roles/cache \
      native/distribution/ReviewedApp.swift "$folder/Catalog.swift" macos/Runner/{MacAccount,MacConversations}.swift \
      native/tests/GameMigrations.swift -o "$folder/apple"
    "$folder/apple" "$out" "$stage"
  fi
  if [[ "${PHUB_SKIP_WINDOWS:-0}" != 1 ]]; then
    "${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$folder" -isystem "${JSON_INCLUDE:-windows/.cache/include}" \
      windows/helpers/business/roles.cpp windows/tests/game_migrations.cpp "${role_libs[@]}" -o "$folder/windows"
    "$folder/windows" "$out/roles.json" "$stage"
    if [[ "$stage" == both ]]; then
      "${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$folder" -isystem "${JSON_INCLUDE:-windows/.cache/include}" \
        windows/helpers/business/{roles,roles_test}.cpp "${role_libs[@]}" -o "$folder/roles"
      "$folder/roles"
    fi
  fi
  echo "PASS migration $stage"
done
