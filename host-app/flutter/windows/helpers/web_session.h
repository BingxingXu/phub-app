#pragma once
#include "../../native/shared/recent_progress.h"
#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace phub::web {

constexpr size_t kMaxSave = 64 * 1024;
constexpr size_t kMaxPacket = 132000;
enum class Result { Rejected, Accepted, Ready, Closed, Error };

// UI-thread state shared by the WebView2 adapter and portable protocol tests.
// Only a native save callback can choose a path. Messages never contain one.
class Session {
 public:
  using Save = std::function<bool(const std::string&)>;
  using Progress = std::function<bool(const RecentProgress&)>;
  using Lan = std::function<bool(const std::string&, const std::string&)>;
  Session(std::string nonce, std::string token, Save save, Progress progress = {}, Lan lan = {});
  const std::string& Entry() const { return entry_; }
  bool Navigate(const std::string& url, bool main_frame);
  bool Serve(const std::string& url, const std::string& method, bool document);
  std::string Bootstrap(const std::string& sdk, const std::string& saved) const;
  Result Receive(const std::string& source, bool top, const std::string& body);
  bool LanEvent(const std::string& event, const std::string& value);
  void Visibility(bool visible);
  bool Close();  // true while waiting for a flush acknowledgement
  void Finish();
  std::vector<std::string> Drain();

 private:
  void Send(const char* type, uint64_t revision = 0);
  const std::string entry_, token_;
  Save save_;
  Progress progress_;
  Lan lan_;
  bool navigated_ = false, served_ = false, attached_ = false, ready_ = false;
  bool visible_ = false, closing_ = false, closed_ = false, write_failed_ = false;
  uint64_t sent_ = 0, received_ = 0, revision_ = 0;
  std::vector<std::string> outgoing_;
};
}  // namespace phub::web
