#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>
#include <utility>

namespace phub::local {
using ScoreRead = std::function<std::pair<int, int>()>;

struct Photo {
  bool forScan = false;
  std::vector<uint8_t> jpeg, rgb;
  int width = 0, height = 0;
};

// The one-use score grant is independent from ordinary role chat.
std::string ReadScore(const std::string& path, const std::string& prompt,
                      const std::atomic<bool>& cancelled, const ScoreRead& read);
}  // namespace phub::local
