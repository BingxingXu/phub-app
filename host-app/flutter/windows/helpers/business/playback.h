#pragma once

#include <cstdint>
#include <utility>

namespace phub::local {
// SAPI may deliver a purged stream's end event after its replacement starts.
// The Flutter reply belongs to the original stream, even for identical text.
template<class Reply>
class Playback {
 public:
  uint64_t Generation() const { return generation_; }

  void Begin(uint32_t stream, Reply reply) {
    stream_ = stream;
    reply_ = std::move(reply);
  }

  Reply End(uint32_t stream) {
    if (stream != stream_) return {};
    return std::exchange(reply_, Reply{});
  }

  Reply Stop() {
    ++generation_;  // Also suppress future auto-reading of an in-flight turn.
    return std::exchange(reply_, Reply{});
  }

 private:
  uint64_t generation_ = 0;
  uint32_t stream_ = 0;
  Reply reply_{};
};
}  // namespace phub::local
