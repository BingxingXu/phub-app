#include <counter_config.h>
#include "turn.h"
#include "game_rig.h"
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
  using phub::local::GameRig;
  const GameRig::Json turn{{"op","turn"},{"task","decision"},{"event","选择 move"},
      {"engine","local"},{"path",argv[1]},{"profile","qwen"},
      {"actions",GameRig::Json::array({{{"id","move"},{"label","前进"}}})}};
  assert(GameRig{cancelled}.Run(turn) == "move");
  cancelled = true;
  try { GameRig{cancelled}.Run(turn); assert(false); }
  catch (phub::local::Failure failure) { assert(std::string(failure.code)=="cancelled"); }
  cancelled = false;
  int reads = 0;
  auto read = [&] { ++reads; return std::make_pair(27, 3); };
  assert(phub::local::ReadScore(argv[1], "hello", cancelled, read).empty() && reads == 0);
  if (!phCounters.empty()) {
    auto score = phub::local::ReadScore(argv[1], phCounters.front().command, cancelled, read);
    assert(score == "27" && reads == 1);
  }
  std::cout << "Game action selection, cancellation and private score routing passed\n";
}
