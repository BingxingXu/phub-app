#pragma once
#include <cstdint>

namespace phub::video {
// Exchanged only over the existing one-window, inherited mapping. No variable
// payload from the caller, addresses, networking fields or per-frame data.
enum class PlaybackOp : uint32_t { inspect, attach, events, play, pause, seek, speed, volume, detach };
struct PlaybackRequest {
  PlaybackOp op;
  uint64_t epoch;
  char source[48];  // Random 128-bit handle + current window epoch (hex).
  char session[32];
  int64_t generation,after;
  double value;
};
enum class PlaybackStatus : uint32_t { stale, success, invalid, failed };
struct PlaybackReply {
  PlaybackStatus status;
  uint32_t size;
  char data[8192]; // Session::Read only, with at most 32 compact events.
};
}  // namespace phub::video
