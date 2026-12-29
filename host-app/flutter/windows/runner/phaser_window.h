#ifndef RUNNER_PHASER_WINDOW_H_
#define RUNNER_PHASER_WINDOW_H_

#include "../helpers/lan_win.h"
#include <condition_variable>
#include <mutex>
#include <vector>

#include "../helpers/phaser_package.h"
#include "../helpers/packages.h"
#include "win32_window.h"
#include "phaser_progress.h"
#include "../helpers/recent_progress_win.h"

// The HWND belongs to the platform thread. Only Worker
// touches QuickJS, except for the thread-safe interrupt during teardown.
class PhaserWindow final : public Win32Window {
 public:
  explicit PhaserWindow(const phub::packages::Game& game)
      : entry_(game), width_(game.width), height_(game.height), bytes_(size_t(width_) * height_ * 4),
        title_(std::wstring(L"PHub · ") + game.caption + L"    空格 暂停    Esc 退出"),
        pausedTitle_(std::wstring(L"PHub · ") + game.caption + L"    已暂停 · 空格继续") {}
  ~PhaserWindow() override;
  bool Open();
  bool Failed() const { return !error_.empty(); }

 protected:
  void OnDestroy() override;
  LRESULT MessageHandler(HWND hwnd, UINT message, WPARAM wparam,
                         LPARAM lparam) noexcept override;

 private:
  const phub::packages::Game& entry_;
  const uint32_t width_, height_;
  const size_t bytes_;
  const std::wstring title_, pausedTitle_;
  RECT Fit(const RECT& area) const;
  static unsigned __stdcall Worker(void* context);
  static void Play(void* context, const uint8_t* wav, size_t size, double rate);
  void Render();
  void Paint(HWND hwnd);
  void UpdateVisibility();
  void Input(int action, UINT id, int x, int y);
  void Cancel();

  HANDLE worker_ = nullptr;
  HWND target_ = nullptr;
  phub::PhaserProgress progress_;
  phub::PhaserFocus progress_focus_;
  phub::ProgressSlot progressSlot_;
  phub::WindowLan lan_{entry_};
  bool presented_ = false;
  bool active_ = false;
  bool paused_ = false;
  bool resizing_ = false;
  bool dragging_ = false;
  UINT contact_ = 0;

  // Worker-owned. The audio buffer stays alive until async playback stops.
  std::vector<uint8_t> sound_;
  std::string error_;

  std::mutex mutex_;
  std::condition_variable wake_;
  bool stopping_ = false;
  bool visible_ = false;
  bool hide_pending_ = false;
  PhGame* game_ = nullptr;
  std::vector<PhInput> inputs_;
  std::vector<uint8_t> front_;
};
#endif  // RUNNER_PHASER_WINDOW_H_
