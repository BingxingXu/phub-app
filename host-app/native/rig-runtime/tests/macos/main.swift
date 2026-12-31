import Cocoa

// Dismissing a rejected HTTP response must preserve its original status.
for status in [401, 413, 429, 504] {
    precondition(BusinessError.rigFailure(status: status, network: .cancelled, exceeded: false) == "http_\(status)")
}
precondition(BusinessError.rigFailure(status: nil, network: .timedOut, exceeded: false) == "timeout")
precondition(BusinessError.rigFailure(status: 200, network: .cancelled, exceeded: true) == "too_large")
precondition(BusinessError.rigFailure(status: 200, network: .cancelled, exceeded: false) == "cancelled")
precondition(BusinessError.rigFailure(status: nil, network: .notConnectedToInternet, exceeded: false) == "network_error")
print("PASS Rig transport status and network failure classification")

// The fixture links the same Swift transport as Runner, without Flutter or
// account storage. It requires an embedded, hash-verified local model.
if CommandLine.arguments.contains("--cloud-only") {
    let rig = MacRig()
    precondition(rig.remoteAvailable && !rig.available && !rig.localReady)
    try testRemoteFrames(cloudOnly: true)
    print("PASS cloud-only Rig text, image and local request rejection")
    exit(0)
}
try testFrames()
let rig = MacRig()
guard rig.available && rig.localReady else { exit(1) }
guard rig.chatAvailable,
      let url = Bundle.main.privateFrameworksURL?.appendingPathComponent("libPHubLlama.dylib"),
      let library = dlopen(url.path, RTLD_NOW | RTLD_LOCAL),
      let symbol = dlsym(library, "phub_llama_v2") else { exit(20) }
let api = unsafeBitCast(symbol, to: (@convention(c) () -> UnsafeRawPointer?).self)
guard api() != nil, let weight = rig.selectedWeight() else { exit(21) }
weight.modelAccess(image: false) { result in
    guard let access = try? result.get(), access == ["path":weight.file!.path, "profile":weight.profile] else { exit(22) }
    print("PASS bundled llama.cpp ABI and verified GGUF path")
    testScore()
}

func testScore() {
    var denied = 0
    func guardCase(prompt: String = "/score", context: [[String:String]] = [],
                   token: String? = nil, origin: URL? = nil, grant: Bool = true) {
        let read: (@escaping ([String:Int]?) -> Void) -> Void = { _ in exit(6) }
        rig.send(prompt:prompt, context:context, role:"local", persona:"", token:token, origin:origin,
                 scoreRead: grant ? read : nil, delta:{ _ in exit(7) }) { result in
            guard case .failure(let failure) = result, failure.code == "unauthorized" else { exit(8) }
            denied += 1
        }
    }
    guardCase(prompt:"ordinary")
    guardCase(context:[["role":"user", "text":"ignored"]])
    guardCase(grant:false)
    guardCase(token:"test")
    guardCase(origin:URL(string:"https://example.invalid"))
    guard denied == 5 else { exit(9) }
    var reads = 0
    rig.send(prompt:"/score", context:[], role:"local", persona:"", token:nil, origin:nil, scoreRead: { reply in
        guard Thread.isMainThread else { exit(10) }
        reads += 1
        reply(["score":736, "revision":2])
        reply(["score":1, "revision":3]) // Duplicate/late completion must be ignored.
    }, delta:{ _ in exit(11) }) { result in
        guard case .success("736") = result, reads == 1 else { exit(12) }
        testRevocation()
    }
}

func testRevocation() {
    rig.send(prompt:"/score", context:[], role:"local", persona:"", token:nil, origin:nil,
             scoreRead:{ $0(nil) }, delta:{ _ in exit(13) }) { result in
        guard case .failure(let failure) = result, failure.code == "unauthorized" else { exit(14) }
        rig.send(prompt:"/score", context:[], role:"local", persona:"", token:nil, origin:nil, scoreRead: { reply in
            rig.cancel()
            reply(["score":13,"revision":0])
        }, delta:{ _ in exit(15) }) { result in
            guard case .failure(let failure) = result, failure.code == "cancelled" else { exit(16) }
            DispatchQueue.main.asyncAfter(deadline:.now()+0.2) {
                print("MacRig local-only score, one-shot authorization, revocation and cancellation passed")
                exit(0)
            }
        }
    }
}
DispatchQueue.main.asyncAfter(deadline: .now()+90) { exit(5) }
RunLoop.main.run()
