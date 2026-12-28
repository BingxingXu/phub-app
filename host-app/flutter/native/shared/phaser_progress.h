#pragma once
#include "phub_phaser.h"
#include "recent_progress.h"
#include <atomic>
#include <vector>

namespace phub {
// The UI thread alone changes focus. The VM can emit during startup before
// first activation. The UI still checks actual foreground state at commit.
class PhaserFocus {
  std::atomic<uint64_t> epoch_{1};
 public:
  void Set(bool active) {
    const auto old = epoch_.load();
    if (bool(old & 1) != active) epoch_.store(old + 1);
  }
  uint64_t Epoch() const { return epoch_.load(); }
};

// Only the trusted host.js serializer writes this exact two-field envelope.
// Never enter QuickJS from an emit callback. A frame flush acknowledges all
// accepted IDs together and stores only the most recent numeric value.
class PhaserProgress {
  struct Request { uint64_t id, epoch; };
  std::vector<Request> ids_;
  uint64_t last_ = 0;
  RecentProgress value_;
 public:
  bool Receive(const PhaserFocus& focus, std::string_view packet) {
    constexpr std::string_view prefix = R"({"frame":")";
    constexpr std::string_view separator = R"(","id":)";
    if (ids_.size() >= 32 || packet.size() > 64 || packet.substr(0,prefix.size()) != prefix ||
        packet.back() != '}') return false;
    packet.remove_prefix(prefix.size());
    packet.remove_suffix(1);
    const auto split = packet.find(separator);
    RecentProgress value;
    if (split == packet.npos || !RecentProgress::Read(packet.substr(0,split), value)) return false;
    const auto digits = packet.substr(split + separator.size());
    if (digits.empty() || digits.size() > 16 || digits.front() == '0') return false;
    uint64_t id = 0;
    for (char c : digits) {
      if (c < '0' || c > '9') return false;
      id = id * 10 + (c - '0');
    }
    if (id <= last_ || id > 9007199254740991ULL) return false;
    ids_.push_back({id, focus.Epoch()});
    last_ = id;
    value_ = value;
    return true;
  }
  bool Pending() const { return !ids_.empty(); }
  bool Current(const PhaserFocus& focus) const {
    const auto epoch = focus.Epoch();
    return (epoch & 1) && Pending() && ids_.back().epoch == epoch;
  }
  PhaserProgress Take() {
    PhaserProgress batch;
    batch.ids_.swap(ids_);
    batch.value_ = value_;
    return batch;
  }
  const RecentProgress& Value() const { return value_; }
  template<class Write>
  void Flush(PhGame* game, const PhaserFocus& focus, Write write) {
    if (!Pending()) return;
    const auto batch = Take();
    batch.Reply(game, batch.Current(focus) && write(batch.Value()));
  }
  void Reply(PhGame* game, bool ok) const {
    for (auto [id, epoch] : ids_) {
      const std::string json = "{\"id\":" + std::to_string(id) + (ok && epoch == ids_.back().epoch ? R"(,"ok":true})" :
          R"(,"ok":false,"error":{"code":"closed","message":"Page unavailable"}})");
      const PhMessage message{"agentResult",json.c_str()};
      if (ph_post(game, &message) < 0) break;
    }
  }
};
}  // namespace phub
