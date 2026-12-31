#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ $# == 0 ]]; then
  for role in standard companion table media; do bash native/tests/check-lynx-approval.sh "$role"; done
  exit 0
fi
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
umask 077
openssl ecparam -name prime256v1 -genkey -noout -out "$out/test.key"
openssl pkey -in "$out/test.key" -pubout -outform DER -out "$out/pub.der"
python3 -B - "$out" "$1" <<'PY'
from pathlib import Path
import hashlib,json,sys,time
sys.path.insert(0,'native/distribution')
import review
d=Path(sys.argv[1])
row=dict(id='sample',title='Sample',marketId='aaaaaaaa-1111-2222-3333-444444444444',
         engine='Lynx',role='standard',bridge='ready',source='archive',storage=True,onlyKey='draft',
         bundle=hashlib.sha256(b'old').hexdigest(),manifest=hashlib.sha256(b'{}').hexdigest(),
         updateKey=(d/'pub.der').read_bytes()[-65:].hex())
if sys.argv[2]=='companion':
    row.update(role='companion',bridge='gameIntro',delegateSeat='test')
    del row['onlyKey'],row['storage']
if sys.argv[2]=='media':
    row.update(role='media',source='preview',windowsPolicy='9'*64)
if sys.argv[2]=='table':
    row.update(role='table',source='table',seats=['A','B','C'])
    del row['onlyKey'],row['storage']
(d/'desktop.json').write_text(json.dumps([row]))
(d/'profiles.inc').write_text(dict(review.generated(review.load(d/'desktop.json')))[review.GENERATED/'profiles.inc'])
(d/'Catalog.swift').write_text(dict(review.generated(review.load(d/'desktop.json')))[review.GENERATED/'Catalog.swift'])
(d/'baseline').write_bytes(b'old')
(d/'app.json').write_bytes(b'{}')
(d/'main.lynx.bundle').write_bytes(b'updated')
now=int(time.time())
approval=dict(appId=row['marketId'],releaseId='bbbbbbbb-1111-2222-3333-444444444444',
              buildId='cccccccc-1111-2222-3333-444444444444',bytes=7,sha256=hashlib.sha256(b'updated').hexdigest(),
              validFrom=now-60,expires=now+86400,policy=review.update_policy(row))
(d/'approval.json').write_text(json.dumps(approval))
PY
cat > "$out/main.swift" <<'SWIFT'
import Foundation
let profile = ReviewedApp.all[0]
let text = try String(contentsOfFile: CommandLine.arguments[1], encoding:.utf8)
let release = "bbbbbbbb-1111-2222-3333-444444444444"
let build = "cccccccc-1111-2222-3333-444444444444"
func check(_ proof: String, _ now: Int64 = Int64(Date().timeIntervalSince1970)) -> LynxApproval? {
  LynxApproval(proof, profile: profile, release: release, build: build, now: now)
}
let valid = check(text)!
precondition(valid.matches(Data("updated".utf8)))
precondition(!valid.matches(Data("changed".utf8)))
precondition(check(text,0) == nil && check(text,valid.expires) == nil)
precondition(check(text+"|") == nil)
precondition(LynxApproval(text, profile:profile, release:build, build:release, now:Int64(Date().timeIntervalSince1970)) == nil)
for i in 0..<10 {
  var parts = text.components(separatedBy:"|")
  parts[i] = (parts[i].first == "1" ? "2" : "1") + String(parts[i].dropFirst())
  precondition(check(parts.joined(separator:"|")) == nil)
}
print("PASS detached approval, policy binding, time, release and payload verification")
let queue = DispatchQueue(label:"test.market")
let site = URL(string:"https://fixture.invalid")!
let root = site.absoluteString + "/distribution/v1/apps/" + profile.marketId
let path = root + "/assets/" + release + "/main.lynx.bundle"
let releaseInfo = ["id": profile.marketId, "releaseId":release, "buildId":build,
                   "manifestUrl":root+"/manifest", "name":"Changed"]
let asset: [String:Any] = ["path":"main.lynx.bundle", "url":path,"bytes":7,"sha256":valid.digest]
let manifest: [String:Any] = ["schemaVersion":1,"public":true,"appId":profile.marketId,"releaseId":release,
                            "buildId":build,"entrypoint":"main.lynx.bundle","files":[asset],"lynxApproval":text]
let done = DispatchSemaphore(value:0)
var proof = text
var downloads = 0
let market = PublicMarket(io:queue, allowUpdates:true) { url, limit, finish in
  if url.absoluteString == path {
    downloads += 1
    precondition(limit == 7)
    return finish(Data("updated".utf8))
  }
  var response = manifest
  response["lynxApproval"] = proof
  if url.path == "/api/host/market" { response = ["apps":[releaseInfo]] }
  finish(try! JSONSerialization.data(withJSONObject:response))
}
let old = Data("old".utf8)
queue.async {
  market.browse(local:[["id":"sample","available":true,"installed":true]],query:"",origin:site,
                scope:"guest",source:{ _ in old },current:{true}) { result in
    let row = try! result.get().last!
    precondition(row["available"] as? Bool == true && row["installed"] as? Bool == false)
    let handle = row["id"] as! String
    market.obtain(handle,scope:"guest",pinned:old,current:{true}) { result in
      let data = try! result.get()
      precondition(LynxApproval.unpack(data, profile:profile)?.script == Data("updated".utf8))
      precondition(LynxApproval.unpack(data.dropLast(), profile:profile) == nil)
      proof = ""
      market.obtain(handle,scope:"guest",pinned:old,current:{true}) { result in
        guard case .failure = result, downloads == 1 else { fatalError("changed grant") }
        done.signal()
      }
    }
  }
}
precondition(done.wait(timeout:.now()+5) == .success)
print("PASS market approval preflight, bounded payload and withdrawn approval")
SWIFT
bash ../native/rig-runtime/agent-dylib.sh "${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}" "$out/libPHubRig.dylib"
swiftc -D PHUB_TASK_TEST macos/Runner/{MacAccount,PublicMarket}.swift -module-cache-path ios/.generated/roles/cache native/distribution/ReviewedApp.swift "$out/"{Catalog,main}.swift -o "$out/apple"
args=(python3 -B native/distribution/approval.py "$out/desktop.json" "$out/approval.json" "$out")
"${args[@]}" > "$out/input"
openssl dgst -sha256 -sign "$out/test.key" -out "$out/signature" "$out/input"
"${args[@]}" "$out/signature" > "$out/receipt"
"$out/apple" "$out/receipt"
swiftc -parse-as-library -warnings-as-errors -module-cache-path ios/.generated/roles/cache native/distribution/ReviewedApp.swift "$out/Catalog.swift" -D PHUB_TASK_TEST macos/Runner/MacAccount.swift ios/Runner/DeviceMarket.swift ios/RunnerTests/DeviceUpdateSmoke.swift -o "$out/device"
"$out/device" "$out"
cat > "$out/helper.mm" <<'OBJC'
#import "PHReviewedApps.h"
#import "PHLynxApproval.h"
#include <cassert>
int main(int argc, char **argv) {
  @autoreleasepool {
    NSDictionary *profiles =
#include "profiles.inc"
    ;
    NSDictionary *profile = profiles[@"sample"];
    NSMutableData *file = [NSMutableData dataWithContentsOfFile:@(argv[1])];
    [file appendData:[@"\nupdated" dataUsingEncoding:NSUTF8StringEncoding]];
    NSString *hash = PHApprovalHash(file);
    assert([PHApprovedScript(file,profile,hash) isEqual:[@"updated" dataUsingEncoding:NSUTF8StringEncoding]]);
    assert(!PHApprovedScript(file,profile,@"other"));
    assert(!PHApprovedScript(file,@{},hash));
    for (NSString *key in @[@"direct"]) {
      NSMutableDictionary *blocked = [profile mutableCopy];
      blocked[key] = @(![profile[key] boolValue]);
      assert(!PHApprovedScript(file,blocked,hash));
    }
    ((char *)file.mutableBytes)[file.length-1]='!';
    assert(!PHApprovedScript(file,profile,PHApprovalHash(file)));
    ((char *)file.mutableBytes)[file.length-1]='d';
    ((char *)file.mutableBytes)[file.length-10]='!';
    assert(!PHApprovedScript(file,profile,PHApprovalHash(file)));
    puts("PASS helper independent signature and script verification");
  }
}
OBJC
xcrun clang++ -std=c++17 -fobjc-arc -Inative/apple -framework Foundation -framework Security "$out/helper.mm" -o "$out/helper"
"$out/helper" "$out/receipt"
echo 'changed' > "$out/main.lynx.bundle"
if "${args[@]}" > /dev/null 2>&1; then echo 'accepted wrong payload'; exit 1; fi
