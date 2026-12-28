#pragma once

#include <windows.h>
#include <flutter/binary_messenger.h>
#include <memory>
#include <string>

namespace phub {
class RuntimeManager;
// Must be created and destroyed on the Flutter platform thread. Release before
// disposing the Flutter controller so an outstanding reply can be cancelled.
class WindowsBusiness {
 public:
  WindowsBusiness(flutter::BinaryMessenger* messenger, HWND window, RuntimeManager& runtimes);
  ~WindowsBusiness();
  bool CheckAccount() noexcept;
  bool MediaScope(const std::string& scope) const;
  WindowsBusiness(const WindowsBusiness&) = delete;
  WindowsBusiness& operator=(const WindowsBusiness&) = delete;

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};
}  // namespace phub
