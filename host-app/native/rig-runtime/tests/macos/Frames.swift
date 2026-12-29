import Foundation

// Launch the real signed helper from its sandbox parent. No network or Flutter.
private typealias Frame = [String:Any]
private func exchange(_ request: Frame, frames: [Frame] = [], success: Bool = true) throws -> [Frame] {
    let helper = Process(), input = Pipe(), output = Pipe()
    let helpers = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers")
    let full = helpers.appendingPathComponent("PHubRig")
    helper.executableURL = FileManager.default.isExecutableFile(atPath: full.path)
        ? full : helpers.appendingPathComponent("PHubRigCloud")
    helper.standardInput = input
    helper.standardOutput = output
    helper.standardError = FileHandle.nullDevice
    helper.environment = [:]
    try helper.run()
    for frame in [request] + frames {
        var line = try JSONSerialization.data(withJSONObject:frame)
        line.append(10)
        input.fileHandleForWriting.write(line)
    }
    input.fileHandleForWriting.closeFile()
    let data = output.fileHandleForReading.readDataToEndOfFile()
    helper.waitUntilExit()
    precondition(helper.terminationReason == .exit && (helper.terminationStatus == 0) == success)
    return try data.split(separator:10).map { try JSONSerialization.jsonObject(with:Data($0)) as! Frame }
}

private func stream(_ messages: [Frame], choices: [String]) {
    let deltas = messages.dropLast()
    precondition(deltas.allSatisfy { $0["op"] as? String == "delta" })
    let answer = deltas.compactMap { $0["text"] as? String }.joined()
    precondition(messages.last?["op"] as? String == "done")
    precondition(answer == messages.last?["text"] as? String && choices.contains(answer))
}

func testFrames() throws {
    let file = Bundle.main.url(forResource:"rig-qw08", withExtension:"gguf")!.path
    let speed = try exchange(["mode":"benchmark","file":file])
    precondition(speed.count == 1 && speed[0].count == 3)
    precondition((2...64).contains(speed[0]["count"] as? Int ?? 0))
    precondition((speed[0]["firstMs"] as? Int ?? -1) >= 0 && (speed[0]["rate"] as? Double ?? 0) > 0)
    _ = try exchange(["mode":"benchmark","file":file,"prompt":"not allowed"],success:false)
    try testRemoteFrames()

    var action: Frame = ["file":file, "persona":"只按要求输出动作。", "context":[], "prompt":"请选择 play4。"]
    for choices in [["pass","play4","_x-7"], ["a","ab"], [String(repeating:"A",count:40)],
                    (0..<12).map { "play" + String($0) }] {
        action["actions"] = choices
        stream(try exchange(action), choices:choices)
    }
    let invalid: [Any] = [NSNull(), [], ["a","a"], (0..<13).map(String.init), [String(repeating:"A",count:41)],
                          ["a\nb"], ["a.b"], [""], [1], "a"]
    for choices in invalid {
        action["actions"] = choices
        let events = try exchange(action, success:false)
        precondition(events.isEmpty)
    }
    let rejected = try exchange(["prompt":"hi","actions":["a"]], success:false)
    precondition(rejected.isEmpty)
    let score: Frame = ["mode":"score", "file":file, "prompt":"/score", "context":[]]
    let forbidden: [Frame] = [["context":[["role":"user","text":"no"]]], ["actions":["a"]],
                              ["prompt":"hi"], ["file":NSNull()]]
    for change in forbidden {
        let events = try exchange(score.merging(change) { _, v in v }, success:false)
        precondition(events.isEmpty)
    }
    let tool: NSDictionary = ["op":"tool", "name":"score_get", "args":[:]]
    for value in [0,999] {
        let events = try exchange(score, frames:[["score":value,"revision":Int32.max]])
        precondition(events.count == 2 && tool.isEqual(events[0]))
        precondition(events[1]["op"] as? String == "done" && events[1]["text"] as? String == String(value))
    }
    let bad: [Frame] = [["score":true,"revision":1], ["score":1000,"revision":1],
                        ["score":7,"revision":0,"extra":"bad"]]
    for receipt in bad {
        let events = try exchange(score, frames:[receipt], success:false)
        precondition(events.count == 1 && tool.isEqual(events[0]))
    }
    print("PASS PHubRig stream, action grammar, score tool and rejected replies")
}

func testRemoteFrames(cloudOnly: Bool = false) throws {
    let chat = try exchange(["prompt":"hi"], frames:[["text":"你"], ["text":"好"], ["end":true]])
    precondition(chat.first?["op"] as? String == "model" && chat.first?["prompt"] as? String == "hi")
    stream(Array(chat.dropFirst()), choices:["你好"])
    let photo = try exchange(["prompt":"看图", "imageBase64":"/9j/2Q=="], frames:[["text":"收到"], ["end":true]])
    precondition(photo.first?["prompt"] as? String == "看图")
    stream(Array(photo.dropFirst()), choices:["收到"])

    if cloudOnly {
        for request: Frame in [["prompt":"hi", "file":"/tmp/untrusted.gguf"],
                               ["prompt":"hi", "actions":["pass"]],
                               ["prompt":"hi", "mode":"score"],
                               ["prompt":"hi", "mode":"benchmark"],
                               ["prompt":"hi", "projector":"invalid"]] {
            let rejected = try exchange(request, success:false)
            precondition(rejected.isEmpty)
        }
    }
}
