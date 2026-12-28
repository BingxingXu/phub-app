#pragma once
#include <cstdint>
#include <string>
#include <string_view>

namespace phub {
struct RecentProgress {
  // total == 0 for a percentage, current == -1 for clear.
  int current = -1, total = 0;
  // One atomic word per launch. Zero means no pending report, one means clear.
  uint64_t Pack() const {
    return current < 0 ? 1 : ((static_cast<uint64_t>(current) + 1) << 32) | static_cast<uint32_t>(total);
  }
  static bool Decode(uint64_t word, RecentProgress& out) {
    if (word == 1) { out = {}; return true; }
    const auto high = word >> 32;
    const auto low = static_cast<uint32_t>(word);
    if (!high || low > 2147483647 || high - 1 > (low ? low : 100)) return false;
    out = {static_cast<int>(high - 1), static_cast<int>(low)};
    return true;
  }
  std::string Text() const {
    if (current < 0) return "c";
    if (!total) return "p" + std::to_string(current);
    return "r" + std::to_string(current) + "/" + std::to_string(total);
  }
  static bool Read(std::string_view text, RecentProgress& out) {
    if (text.empty() || text.size() > 22) return false;
    if (text == "c") { out = {}; return true; }
    auto number = [](std::string_view part) -> int {
      if (part.empty() || part.size() > 10 || (part.size() > 1 && part.front() == '0')) return -1;
      int64_t value = 0;
      for (char c : part) {
        if (c < '0' || c > '9') return -1;
        value = 10 * value + (c - '0');
      }
      return value <= 2147483647 ? static_cast<int>(value) : -1;
    };
    const auto body = text.substr(1);
    if (text.front() == 'p') {
      const int n = number(body);
      if (n < 0 || n > 100) return false;
      out = {n,0};
      return true;
    }
    const auto split = body.find('/');
    if (text.front() != 'r' || split == body.npos) return false;
    const int n = number(body.substr(0,split)), total = number(body.substr(split+1));
    if (n < 0 || total < 1 || n > total) return false;
    out = {n,total};
    return true;
  }
};
}  // namespace phub
