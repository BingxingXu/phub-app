#pragma once
#include <windows.h>
#include <cstring>
#include <string>
#include <cwchar>

namespace phub {
// Bounded UTF-8 request and reply per child. Credentials never enter this mapping.
class StudioSlot {
  struct Frame { LONG size; char data[98304]; LONG replySize; char reply[98304]; };
  Frame* frame_ = nullptr;
 public:
  StudioSlot() = default;
  StudioSlot(const StudioSlot&) = delete;
  StudioSlot& operator=(const StudioSlot&) = delete;
  ~StudioSlot() { if (frame_) UnmapViewOfFile(frame_); }
  static constexpr DWORD capacity = sizeof(Frame);
  bool Attach(HANDLE h) {
    frame_ = static_cast<Frame*>(MapViewOfFile(h, FILE_MAP_WRITE, 0, 0, capacity));
    return frame_ != nullptr;
  }
  void AttachInherited() {
    wchar_t token[32]{};
    DWORD n = GetEnvironmentVariableW(L"PHUB_STUDIO",token,32);
    SetEnvironmentVariableW(L"PHUB_STUDIO",nullptr);
    if (!n || n >= 32) return;
    wchar_t* end = nullptr;
    HANDLE h = reinterpret_cast<HANDLE>(_wcstoui64(token,&end,10));
    if (h && end && !*end) { Attach(h); CloseHandle(h); }
  }
  bool Respond(const std::string& value) {
    if (!frame_ || value.empty() || value.size() > sizeof(frame_->reply) ||
        InterlockedCompareExchange(&frame_->replySize,-1,0) != 0) return false;
    std::memcpy(frame_->reply,value.data(),value.size());
    InterlockedExchange(&frame_->replySize,static_cast<LONG>(value.size()));
    return true;
  }
  std::string ReadReply() {
    if (!frame_) return {};
    LONG n = InterlockedCompareExchange(&frame_->replySize,0,0);
    if (n<=0 || n>static_cast<LONG>(sizeof(frame_->reply))) return {};
    std::string data(frame_->reply,static_cast<size_t>(n));
    InterlockedExchange(&frame_->replySize,0);
    return data;
  }
  bool Send(const char* bytes, size_t n) {
    if (!frame_ || !n || n > sizeof(frame_->data) ||
        InterlockedCompareExchange(&frame_->size,-1,0) != 0) return false;
    std::memcpy(frame_->data,bytes,n);
    InterlockedExchange(&frame_->size,static_cast<LONG>(n));
    return true;
  }
  std::string Take() {
    if (!frame_) return {};
    LONG n = InterlockedCompareExchange(&frame_->size,0,0);
    if (n <= 0 || n > static_cast<LONG>(sizeof(frame_->data))) return {};
    std::string data(frame_->data,static_cast<size_t>(n));
    InterlockedExchange(&frame_->size,0);
    if (!MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,data.data(),n,nullptr,0)) return {};
    return data;
  }
};
} // namespace phub
