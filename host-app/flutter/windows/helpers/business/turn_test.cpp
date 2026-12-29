#include "turn.h"
#include "benchmark.h"
#include <cassert>
#include <iostream>

int main(int argc, char** argv) {
  if (argc != 2) return 2;
  std::atomic<bool> cancelled{false};
  const auto sample = phub::ModelSpeed::measure(21, 125999999, 2000000000);
  assert(sample.count == 21 && sample.firstMs == 125 && sample.rate == 10.0);
  assert(!phub::ModelSpeed::measure(1, 1, 1).count);
  assert(!phub::ModelSpeed::measure(64, 1, 0).count);
  assert(!phub::benchmark(argv[1], [] { return true; }).count);
  const auto speed = phub::benchmark(argv[1], [] { return false; });
  assert(speed.count > 1 && speed.count <= 64 && speed.firstMs >= 0 && speed.rate > 0);
  int requests = 0;
  auto model = [&] { ++requests; return std::string("answer"); };
  assert(phub::local::RunHosted("/score", cancelled, model).empty() && requests == 0);
  assert(phub::local::RunHosted("question", cancelled, model) == "answer" && requests == 1);
  assert(phub::local::RunHosted("photo", cancelled, model, "data:image/jpeg;base64,/9j/2Q==") == "answer" && requests == 2);
  assert(phub::local::RunHosted("photo", cancelled, model, "https://invalid").empty() && requests == 2);
  std::string streamed;
  auto first = phub::local::Generate(argv[1], {}, "从一数到二十", cancelled, [&](auto chunk) {
    streamed += chunk;
    cancelled = true;
  });
  assert(first.empty() && cancelled && !streamed.empty());
  streamed.clear();
  cancelled = false;
  auto answer = phub::local::Generate(argv[1], {}, "只回答数字，七加五等于几？", cancelled,
                                      [&](auto chunk) { streamed += chunk; });
  assert(answer == streamed && (answer.find("12") != std::string::npos || answer.find("十二") != std::string::npos));
  streamed.clear();
  auto custom = phub::local::Generate(argv[1], {}, "你叫什么名字？", cancelled,
                                      [&](auto chunk) { streamed += chunk; },
                                      "你叫月亮。别人问你的名字时，只回答月亮两个字。");
  assert(custom == streamed && custom.find("月亮") != std::string::npos);
  int reads = 0;
  auto read = [&] { ++reads; return std::make_pair(27, 3); };
  auto noDelta = [](const std::string&) { assert(false); };
  auto rejected = phub::local::Generate(argv[1], {}, "/score", cancelled, noDelta, "", "scene", nullptr, "", read);
  assert(rejected.empty() && reads == 0);
  auto score = phub::local::Generate(argv[1], {}, "/score", cancelled, noDelta, "", "", nullptr, "", read);
  assert(score == "27" && reads == 1);
  std::cout << "Rig local cancellation, retry, streaming, arithmetic and custom persona passed\n";
}
