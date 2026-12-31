#!/bin/bash
# Compile the local-only service under a different command and test that
# neither that command nor the legacy command can become a cloud request.
set -euo pipefail
cd "$(dirname "$0")/../.."
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
input="$temp/tools/distribution"
host="$temp/phub-app/host-app/flutter/native/distribution"
mkdir -p "$host" "$input"
export PHUB_DISTRIBUTION_DIR="$input"
cp native/distribution/{review.py,ReviewedApp.swift} "$host/"
python3 -B native/tests/counter_fixture.py "$input"
python3 - "$input" "$host/review.py" <<'PY'
import json, subprocess, sys
from pathlib import Path
folder, review = Path(sys.argv[1]),sys.argv[2]
manifest = folder/'services.json'
first, second = json.loads(manifest.read_bytes())
for change in [dict(valueKey='wrong'),dict(maximum=555),dict(step=0)]:
    manifest.write_text(json.dumps([dict(first,**change)]))
    assert subprocess.run([sys.executable,review,'generate'],capture_output=True).returncode != 0, change
for key in ['id','slug','command',None]:
    manifest.write_text(json.dumps([first,dict(second,**{key:first[key]}) if key else second]))
    result = subprocess.run([sys.executable,review,'generate'],capture_output=True)
    assert (result.returncode == 0) == (key is None), (key,result.stderr)
subprocess.run([sys.executable,review,'services',str(folder/'stage')],check=True)
for row in (first,second):
    assert (folder/'stage'/row['slug']/'service.js').read_bytes() == (folder/'services'/row['slug']/'service.js').read_bytes()
PY
xcrun clang++ -std=c++17 -Wall -Werror -fobjc-arc -framework Foundation -I"$host/generated" \
  ../native/rig-runtime/tests/counter-command.mm -o "$temp/command"
"$temp/command"
cat > "$temp/main.swift" <<'SWIFT'
import Foundation
func request(_ text: String) throws -> URLRequest {
  try RigCloud.request(origin: URL(string: "https://example.invalid"), token: "no-network", model: "test",
    role: "guest", persona: "", prompt: text)
}
let cloud = try request("hello")
let custom = try HostCustomModel(address:"https://example.invalid/v1",model:"test",secret:"no-network")
for req in [cloud, try custom.request(persona:"",prompt:"hello")] {
  let raw = req.httpBody!
  let body = try JSONSerialization.jsonObject(with: raw) as! [String:Any]
  precondition(body["model"] as? String == "test" && body["stream"] as? Bool == true)
  precondition((body["messages"] as? [[String:Any]])?.last?["content"] as? String == "hello")
  precondition(req.value(forHTTPHeaderField:"Authorization") == "Bearer no-network")
  precondition(!String(decoding:raw,as:UTF8.self).contains("no-network"))
}
let json = #"{"choices":[{"message":{"content":"你好"}}]}"#
let delta = #"data: {"choices":[{"delta":{"content":"你好"}}]}"# + "\r\n\r\n"
for raw in [json, delta + "data: [DONE]\r\n\r\n"] {
  let text = try BundledRig.gameReply(status:200, data:Data(raw.utf8))
  precondition(text == "你好")
}
for (status, raw) in [(200,delta), (401,json), (429,json), (200,"{}")] {
  let invalid = try? BundledRig.gameReply(status:status, data:Data(raw.utf8))
  precondition(invalid == nil)
}
precondition(ReviewedCounter.select(nil) == nil && ReviewedCounter.select("unknown") == nil)
for row in ReviewedCounter.all { precondition(ReviewedCounter.select(row.id)?.command == row.command) }
_ = try request("/unrelated")
precondition(!ReviewedCounter.all.contains { $0.command == "/lap-count_2" })
for command in ["/score", "/points", "/Lap-count_2", " /SCORE ", "/lap-count_2", "\t/points\n"] {
  do { _ = try request(command); fatalError("local command reached cloud adapter") }
  catch let error as BusinessError { precondition(error.code == "invalid") }
  do { _ = try custom.request(persona:"",prompt:command); fatalError("local command reached custom adapter") }
  catch let error as BusinessError { precondition(error.code == "invalid") }
}
SWIFT
rig=${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}
if [[ -z ${PHUB_RIG_LIB:-} ]]; then
  cargo build --locked --manifest-path ../native/rig-runtime/Cargo.toml --target-dir ../native/rig-runtime/target
fi
bash ../native/rig-runtime/agent-dylib.sh "$rig" "$temp/libPHubRig.dylib"
swiftc -D PHUB_PROVIDER_TEST -module-cache-path "$temp/cache" "$host/"{ReviewedApp,generated/Catalog}.swift \
  macos/Runner/{MacAccount,MacRig}.swift "$temp/main.swift" -o "$temp/check"
"$temp/check"
swiftc -module-cache-path "$temp/cache" "$host/"{ReviewedApp,generated/Catalog}.swift \
  native/services/{Scoreboard,main}.swift -o "$temp/worker"
python3 - "$temp/worker" "$input" <<'PY'
import base64, json, subprocess, sys
from pathlib import Path
worker, folder = sys.argv[1], Path(sys.argv[2])
entries = json.loads((folder/'services.json').read_bytes())
for index,entry in enumerate(entries):
    script = (folder/'services'/entry['slug']/'service.js').read_bytes()
    for source, service, expected in [(script,entry['id'],0),(script[:-1]+b'!',entry['id'],65),(script,entries[1-index]['id'],65),(script,None,65)]:
        rows = [dict(op='start',serviceId=service,package=base64.b64encode(source).decode()),dict(op='set',score=entry['minimum']+entry['step'],revision=0),
                dict(op='get'),dict(op='set',score=entry['minimum']+2*entry['step'],revision=1),
                dict(op='set',score=entry['minimum'],revision=2),dict(op='stop')]
        data = ''.join(json.dumps(row)+'\n' for row in rows)
        p = subprocess.run([worker],input=data,capture_output=True,text=True)
        assert p.returncode == expected, (p.returncode,p.stderr)
        if expected==0:
            assert json.loads(p.stdout.splitlines()[0]) == dict(score=entry['minimum'],revision=0,ready=True)
            assert json.loads(p.stdout.splitlines()[2]) == dict(score=entry['minimum']+entry['step'],revision=1,ready=True)
            assert json.loads(p.stdout.splitlines()[3]) == dict(score=entry['minimum']+2*entry['step'],revision=2,ready=True)
            assert json.loads(p.stdout.splitlines()[4]) == dict(score=entry['minimum'],revision=3,ready=True)
            assert not json.loads(p.stdout.splitlines()[5])['ready']
    if index == 1:
        for bad in (2,6,7,8):
            rows = [dict(op='start',serviceId=entry['id'],package=base64.b64encode(script).decode()),
                    dict(op='set',score=bad,revision=0)]
            p = subprocess.run([worker],input=''.join(json.dumps(row)+'\n' for row in rows),capture_output=True,text=True)
            assert p.returncode == 65, (bad,p.stdout)
print('PASS private command isolation, verified service, revision and modified source refusal')
PY
