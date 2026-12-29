#include "phaser_window.h"
#include "../helpers/pet_menu.h"

#include <mmsystem.h>
#include <process.h>
#include <windowsx.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>

namespace {
constexpr UINT kFailed = WM_APP + 20;
}  // namespace

RECT PhaserWindow::Fit(const RECT& area) const {
  const int width = area.right - area.left, height = area.bottom - area.top;
  const auto fit = phub::packages::Fit(width,height,width_,height_);
  const int x = area.left + (width - fit.first) / 2;
  const int y = area.top + (height - fit.second) / 2;
  return {x,y,x+fit.first,y+fit.second};
}

PhaserWindow::~PhaserWindow() { Destroy(); }

bool PhaserWindow::Open() {
  if (worker_ || !Create(title_, {60, 60}, {1100, 600})) return false;
  target_ = GetHandle();
  phub::pet::Install(target_);
  progressSlot_.AttachInherited();
  active_ = paused_ = resizing_ = dragging_ = false;
  stopping_ = visible_ = hide_pending_ = false;
  error_.clear();
  // QuickJS and Skia should not compete for the default 1 MiB thread stack.
  worker_ = reinterpret_cast<HANDLE>(
      _beginthreadex(nullptr, 8 * 1024 * 1024, Worker, this, 0, nullptr));
  if (!worker_) {
    error_ = "Unable to create Phaser thread.";
    Destroy();
    return false;
  }
  Show();
  return true;
}

void PhaserWindow::OnDestroy() {
  progress_focus_.Set(false);
  if (worker_) {
    {
      std::lock_guard lock(mutex_);
      stopping_ = true;
      if (game_) ph_interrupt(game_);
    }
    wake_.notify_one();
    WaitForSingleObject(worker_, INFINITE);
    CloseHandle(worker_);
    worker_ = nullptr;
  }
  front_.clear();
  inputs_.clear();
  target_ = nullptr;
}

unsigned __stdcall PhaserWindow::Worker(void* context) {
  auto self = static_cast<PhaserWindow*>(context);
  self->Render();
  if (!self->error_.empty()) PostMessage(self->target_, kFailed, 0, 0);
  return 0;
}

void PhaserWindow::Play(void* context, const uint8_t* wav, size_t size,
                        double rate) {
  // Only reviewed PCM resources reach this callback. Adjust pitch in a private copy.
  if (size < 44 || memcmp(wav, "RIFF", 4) || memcmp(wav + 8, "WAVEfmt ", 8) ||
      wav[20] != 1 || wav[21] != 0 || !std::isfinite(rate)) return;
  PlaySoundA(nullptr, nullptr, 0);
  auto& clip = static_cast<PhaserWindow*>(context)->sound_;
  clip.assign(wav, wav + size);
  uint32_t samples;
  uint16_t block;
  memcpy(&samples, wav + 24, sizeof(samples));
  memcpy(&block, wav + 32, sizeof(block));
  if (!samples || samples > 192000 || !block || block > 64) return;
  samples = static_cast<uint32_t>(samples * std::clamp(rate, 0.5, 2.0));
  uint32_t bytes = samples * block;
  memcpy(clip.data() + 24, &samples, sizeof(samples));
  memcpy(clip.data() + 28, &bytes, sizeof(bytes));
  PlaySoundA(reinterpret_cast<LPCSTR>(clip.data()), nullptr,
             SND_MEMORY | SND_ASYNC | SND_NODEFAULT);
}

void PhaserWindow::Render() {
  using namespace std::chrono;
  PhPackageHost host{this, Play};
  PhError error{};
  PhGame* game = ph_package_open_events(entry_.id, entry_.digest, &host, &error,
      [](void* ptr, const char* type, const char* json) {
        auto* self = static_cast<PhaserWindow*>(static_cast<PhPackageHost*>(ptr)->user);
        if (!std::strcmp(type, "recentProgress")) {
          self->progress_.Receive(self->progress_focus_, json);
        } else if (!std::strcmp(type, "lan") && (self->progress_focus_.Epoch() & 1) &&
                   self->target_ == GetForegroundWindow() && !IsIconic(self->target_)) {
          self->lan_.channel.FromGame(json);
        }
      });
  if (!game) {
    error_ = error.message[0] ? error.message : "Unable to start Phaser.";
    return;
  }
  std::vector<uint8_t> back(bytes_);
  std::vector<PhInput> batch;
  auto next = steady_clock::now();
  bool showing = true;
  std::unique_lock lock(mutex_);
  game_ = game;
  while (!stopping_) {
    if (hide_pending_ || showing != visible_) {
      showing = !hide_pending_ && visible_;
      hide_pending_ = false;
      lock.unlock();
      if (!showing) {
        lan_.channel.Suspend();
        PlaySoundA(nullptr, nullptr, 0);
      }
      ph_visible(game, showing);
      next = steady_clock::now();
      lock.lock();
      continue;
    }
    if (!showing) {
      wake_.wait(lock);
      continue;
    }
    const auto now = steady_clock::now();
    if (now < next) {
      wake_.wait_until(lock, next);
      continue;
    }
    next = std::max(next + microseconds(16667), now);
    inputs_.swap(batch);
    lock.unlock();
    PhFrame frame{back.data(), width_, height_, width_ * 4, PH_BGRA, bytes_, 0};
    const auto us = duration_cast<microseconds>(now.time_since_epoch()).count();
    auto status = ph_step(game, us, batch.data(), batch.size(), &frame);
    if (status >= 0) progress_.Flush(game, progress_focus_, [this](const auto& value) {
      return target_ == GetForegroundWindow() && !IsIconic(target_) && progressSlot_.Send(value);
    });
    if (status >= 0 && lan_.channel.Busy() && (progress_focus_.Epoch() & 1) &&
        target_ == GetForegroundWindow() && !IsIconic(target_)) {
      lan_.Tick(target_, [&](const auto& event, const auto& value) {
        if (!(progress_focus_.Epoch() & 1)) return false;
        const auto json = nlohmann::json{{"event",event},{"value",value}}.dump();
        const PhMessage message{"lan",json.c_str()};
        const auto result = ph_post(game, &message);
        if (result < 0) status = result;
        return result >= 0;
      });
    }
    batch.clear();
    lock.lock();
    if (stopping_) break;
    if (status < 0) {
      const auto* message = ph_error(game)->message;
      error_ = *message ? message : "Phaser frame failed.";
      break;
    }
    if (status == PH_OK && visible_) {
      front_.swap(back);
      lock.unlock();
      InvalidateRect(target_, nullptr, FALSE);
      if (back.empty()) back.resize(bytes_);
      lock.lock();
    }
  }
  game_ = nullptr;
  lock.unlock();
  lan_.channel.Suspend();
  ph_close(game);
  PlaySoundA(nullptr, nullptr, 0);
}

void PhaserWindow::Paint(HWND hwnd) {
  PAINTSTRUCT paint{};
  HDC dc = BeginPaint(hwnd, &paint);
  const RECT area = GetClientArea();
  const RECT dst = Fit(area);
  {
    std::lock_guard lock(mutex_);
    if (!front_.empty() && !IsRectEmpty(&dst)) {
      BITMAPINFO info{};
      info.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
      info.bmiHeader.biWidth = width_;
      info.bmiHeader.biHeight = -static_cast<LONG>(height_);  // top-down BGRA
      info.bmiHeader.biPlanes = 1;
      info.bmiHeader.biBitCount = 32;
      info.bmiHeader.biCompression = BI_RGB;
      const int lines = StretchDIBits(dc, dst.left, dst.top, dst.right - dst.left,
                    dst.bottom - dst.top, 0, 0, width_, height_, front_.data(),
                    &info, DIB_RGB_COLORS, SRCCOPY);
      if (!presented_ && lines > 0) {
        presented_ = true;
        wchar_t value[32]{};
        DWORD size = GetEnvironmentVariableW(L"PHUB_READY", value, 32);
        if (size && size < 32) {
          HANDLE pipe = reinterpret_cast<HANDLE>(_wcstoui64(value, nullptr, 10));
          if (GetFileType(pipe) == FILE_TYPE_PIPE) {
            DWORD count = 0;
            WriteFile(pipe, "R", 1, &count, nullptr);
            CloseHandle(pipe);
          }
        }
      }
      ExcludeClipRect(dc, dst.left, dst.top, dst.right, dst.bottom);
    }
  }
  FillRect(dc, &area, static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH)));
  EndPaint(hwnd, &paint);
}

void PhaserWindow::UpdateVisibility() {
  const bool show = active_ && !paused_ && !resizing_ && !IsIconic(GetHandle());
  if (!show) Cancel();
  {
    std::lock_guard lock(mutex_);
    if (show == visible_) return;
    visible_ = show;
    progress_focus_.Set(show);
    if (!show) {
      inputs_.clear();
      hide_pending_ = true;  // Preserve a quick hide/show between two frames.
    }
  }
  wake_.notify_one();
}

void PhaserWindow::Cancel() {
  if (!dragging_) return;
  dragging_ = false;
  {
    std::lock_guard lock(mutex_);
    inputs_.push_back({PH_CANCEL, 1, 0, 0});
  }
  if (GetCapture() == GetHandle()) ReleaseCapture();
}

void PhaserWindow::Input(int action, UINT id, int x, int y) {
  if (action == PH_DOWN ? dragging_ : (!dragging_ || id != contact_)) return;
  const RECT r = Fit(GetClientArea());
  std::unique_lock lock(mutex_);
  if (!visible_ || !PtInRect(&r, {x, y}) || inputs_.size() >= 255) {
    lock.unlock();
    Cancel();
    return;
  }
  if (action == PH_MOVE && !inputs_.empty() && inputs_.back().action == PH_MOVE)
    inputs_.pop_back();
  inputs_.push_back({action, 1, width_ * double(x - r.left) / (r.right - r.left),
                     height_ * double(y - r.top) / (r.bottom - r.top)});
  dragging_ = action != PH_UP;
  contact_ = id;
  lock.unlock();
  if (id == 0 && action == PH_DOWN) SetCapture(GetHandle());
  if (action == PH_UP && GetCapture() == GetHandle()) ReleaseCapture();
}

LRESULT PhaserWindow::MessageHandler(HWND hwnd, UINT message, WPARAM wparam,
                                     LPARAM lparam) noexcept {
  if (phub::pet::Forward(hwnd, message, wparam)) return 0;
  switch (message) {
    case phub::kLanPrompt:
      lan_.Prompt(hwnd,entry_.caption);
      return 0;
    case WM_PAINT:
      Paint(hwnd);
      return 0;
    case WM_ERASEBKGND:
      return 1;
    case WM_ACTIVATE:
      active_ = LOWORD(wparam) != WA_INACTIVE;
      UpdateVisibility();
      break;
    case WM_ENTERSIZEMOVE:
    case WM_EXITSIZEMOVE:
      resizing_ = message == WM_ENTERSIZEMOVE;
      UpdateVisibility();
      break;
    case WM_SIZE:
      Cancel();
      UpdateVisibility();
      InvalidateRect(hwnd, nullptr, FALSE);
      break;
    case WM_CANCELMODE:
    case WM_CAPTURECHANGED:
    case WM_POINTERCAPTURECHANGED:
      Cancel();
      break;
    case WM_LBUTTONDOWN:
    case WM_MOUSEMOVE:
    case WM_LBUTTONUP:
      Input(message == WM_LBUTTONDOWN ? PH_DOWN :
            message == WM_LBUTTONUP ? PH_UP : PH_MOVE, 0,
            GET_X_LPARAM(lparam), GET_Y_LPARAM(lparam));
      return 0;
    case WM_POINTERDOWN:
    case WM_POINTERUPDATE:
    case WM_POINTERUP: {
      const UINT id = GET_POINTERID_WPARAM(wparam);
      if (IS_POINTER_CANCELED_WPARAM(wparam)) {
        if (id == contact_) Cancel();
        return 0;
      }
      POINT pt{GET_X_LPARAM(lparam), GET_Y_LPARAM(lparam)};
      ScreenToClient(hwnd, &pt);
      Input(message == WM_POINTERDOWN ? PH_DOWN :
            message == WM_POINTERUP ? PH_UP : PH_MOVE, id, pt.x, pt.y);
      return 0;
    }
    case WM_KEYDOWN:
      if (wparam == VK_ESCAPE) {
        DestroyWindow(hwnd);
        return 0;
      }
      if (wparam == VK_SPACE && !(lparam & (1L << 30))) {
        paused_ = !paused_;
        SetWindowText(hwnd, paused_ ? pausedTitle_.c_str() : title_.c_str());
        UpdateVisibility();
        return 0;
      }
      break;
    case kFailed:
      DestroyWindow(hwnd);
      return 0;
  }
  return Win32Window::MessageHandler(hwnd, message, wparam, lparam);
}
