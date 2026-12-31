#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PHUB_DISTRIBUTION_DIR="${PHUB_DISTRIBUTION_DIR:-$PWD/../../../tools/distribution}"
python3 native/distribution/review.py generate
out=$(mktemp -d "${TMPDIR:-/tmp}/phub-game-session.XXXXXX")
trap 'rm -rf "$out"' EXIT
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -O2 -framework Foundation \
  native/lynx/PHGameSession.mm native/tests/GameSession.mm -o "$out/session"
"$out/session" "$out/unit" unit
cd ../../../miniapps/silent-seven
PH_SESSION_FIXTURE="$out" bun -e '
  import {createInterface} from "node:readline";
  import {spawn} from "node:child_process";
  import assert from "node:assert/strict";
  import {createAgentSDK} from "./src/host-agent";
  import {sessionSpec} from "./src/game/session";
  import {advance, recoverGame} from "./src/agent-game";
  import {radioRules as rules} from "./src/game/rules";
  const folder = process.env.PH_SESSION_FIXTURE;
  const host = spawn(folder + "/session", [folder + "/sdk", "bridge"], {stdio:["pipe","pipe","inherit"]});
  const exited = new Promise(resolve => host.once("close",resolve));
  const lines = createInterface({input:host.stdout})[Symbol.asyncIterator]();
  const sdk = createAgentSDK(async (op,raw) => {
    host.stdin.write(JSON.stringify([op, raw])+"\n");
    const response = JSON.parse((await lines.next()).value);
    assert.equal(response.ok,true,op+" "+response.error?.code);
    return response;
  });
  for (const mode of ["play","watch"]) {
    let session = await sdk.createSession(sessionSpec(mode));
    let state = rules.reset(session.spec.seed);
    while (!rules.status(state).finished) {
      assert.ok(session.revision < 16);
      const actors = rules.status(state).actors;
      let choice;
      if (mode === "play" && actors.length === 1 && actors[0] === "D") {
        const first = rules.legalActions(state,"D")[0];
        choice = {actionId:first.id, ...(first.lineIds ? {lineId:first.lineIds[0]} : {})};
      }
      state = await advance(rules,state,session,choice);
      if (session.revision === 4) {
        await session.pause();
        session = await sdk.resumeSession();
        assert.deepEqual(recoverGame(rules,session),state);
      }
    }
    const receipt = await session.finish(state.result);
    assert.equal(receipt.revision,session.revision);
    console.log("PASS silent-seven "+mode+" ("+receipt.revision+" committed turns)");
  }
  host.stdin.end();
  assert.equal(await exited,0);
'
cd - >/dev/null
# Derive pre-summary fixtures only from public, sealed test archives.
python3 -B - "$out" <<'PY'
import json,sys,uuid
from pathlib import Path
out=Path(sys.argv[1])
cases=[]
for file in (out/'sdk').rglob('*.replay'):
    row=json.loads(file.read_bytes())
    app=file.parent.name
    assert (Path('../../../miniapps')/app/'replay-format.json').read_bytes()==(
        Path('../../../tools/distribution/replays')/(app+'.json')).read_bytes()
    events=[entry for entry, in row['steps']]
    marks=[i for i,e in enumerate(events) if e.pop('highlight',False)]
    expected=[e.pop('summary') for e in events[:-1]]
    result=row['result']
    result.pop('summary')
    events[-1]['result']=result
    expected.append('\n\n'.join(result[key] for key in ['label','reveal','recap'] if result.get(key)))
    owner=uuid.uuid4().hex*2
    dest=out/'PHub-Game-v1'/owner/app/file.name
    dest.parent.mkdir(parents=True)
    dest.write_text(json.dumps(row))
    cases.append(dict(owner=owner,id=app,expected=expected,marks=marks,archive=dict(row,steps=events)))
assert len(cases)==2 and all(len(case['expected'])==9 for case in cases)
(out/'cases.json').write_text(json.dumps(cases))
PY
bash ../native/rig-runtime/agent-dylib.sh "${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}" "$out/libPHubRig.dylib"
swiftc -D PHUB_TASK_TEST -parse-as-library -warnings-as-errors -module-cache-path ios/.generated/roles/cache \
  native/distribution/{ReviewedApp,generated/Catalog}.swift macos/Runner/{MacAccount,MacReplays}.swift \
  native/tests/ReplayFormat.swift -o "$out/replay"
"$out/replay" "$out"
python3 -B windows/helpers/review.py "$out"
"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$out" -isystem "${JSON_INCLUDE:-windows/.cache/include}" \
  windows/tests/replay_format.cpp -o "$out/windows"
"$out/windows" "$out/cases.json"
