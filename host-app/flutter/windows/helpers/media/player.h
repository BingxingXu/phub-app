#pragma once
#include "bridge.h"
#include "danmaku.h"
#include <windows.h>

namespace phub::media {
struct QualityMenu;
// One native child window and player per video, created on the helper's
// COM-initialized UI thread after MFStartup. The parent owns the message loop.
class Player {
 public:
  using Event = std::function<void(const char*)>;
  Player(HWND parent, const RECT& bounds, Fetch fetch, Event event, Fetch audio = Fetch(),
         bool keepParent = false, std::function<bool()> prepared = {},
         std::function<PreparedTracks()> tracks = {});
  ~Player();
  Player(const Player&) = delete;
  Player& operator=(const Player&) = delete;
  void SetBounds(const RECT& bounds);
  void Play();
  void Pause();
  void Stop();
  void Speed(float rate);
  void Volume(float level);
  void Seek(int64_t milliseconds);
  void Fullscreen(bool enabled);
  void Mute(bool mute);
  bool Fullscreen() const;
  bool Muted() const;
  bool Playing() const;
  void SetQualityMenu(const QualityMenu& menu, std::function<void(std::string)> select);
  void QualityDeadline(bool enable);
  void SetDanmaku(const Danmaku::Batch& items);
  void DanmakuEvent(const char* event);
  void PostError();
  int64_t Position() const;
  int64_t Duration() const;
 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};
}  // namespace phub::media
