import Foundation

private func run() -> Int32 {
  guard CommandLine.arguments.count == 1 else { return 64 }
  let service = Scoreboard()
  var input = Data()
  while true {
    let chunk = FileHandle.standardInput.readData(ofLength: 1)
    if chunk.isEmpty { return 0 }
    if chunk[0] != 10 {
      guard input.count < 4096 else { return 65 }
      input.append(chunk)
      continue
    }
    guard let request = try? JSONSerialization.jsonObject(with: input) as? [String: Any],
          let state = service.perform(request),
          var output = try? JSONSerialization.data(withJSONObject: state) else { return 65 }
    output.append(10)
    FileHandle.standardOutput.write(output)
    if request["op"] as? String == "stop" { return 0 }
    input.removeAll(keepingCapacity: true)
  }
}

exit(run())
