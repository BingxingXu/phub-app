#pragma once
#include <windows.h>
#include <cwchar>
#include "../../native/shared/recent_progress.h"

namespace phub {
class ProgressSlot {
  LONG64* view = nullptr;
 public:
  ProgressSlot() = default;
  ProgressSlot(const ProgressSlot&) = delete;
  ProgressSlot& operator=(const ProgressSlot&) = delete;
  ~ProgressSlot() { if (view) UnmapViewOfFile(view); }
  bool Attach(HANDLE handle) {
    view = static_cast<LONG64*>(MapViewOfFile(handle, FILE_MAP_WRITE, 0, 0, sizeof(LONG64)));
    return view != nullptr;
  }
  void AttachInherited() {
    wchar_t token[32]{};
    DWORD length = GetEnvironmentVariableW(L"PHUB_PROGRESS", token, 32);
    SetEnvironmentVariableW(L"PHUB_PROGRESS", nullptr);
    if (length && length < 32) {
      wchar_t* end = nullptr;
      auto handle = reinterpret_cast<HANDLE>(_wcstoui64(token, &end, 10));
      if (handle && end && !*end) {
        Attach(handle);
        CloseHandle(handle);
      }
    }
  }
  bool Send(const RecentProgress& value) {
    if (!view) return false;
    InterlockedExchange64(view, static_cast<LONG64>(value.Pack()));
    return true;
  }
  bool Take(RecentProgress& value) {
    return view && RecentProgress::Decode(static_cast<uint64_t>(InterlockedExchange64(view, 0)), value);
  }
};
}  // namespace phub
