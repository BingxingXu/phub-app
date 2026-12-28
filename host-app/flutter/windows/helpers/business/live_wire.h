#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <string>

namespace phub::local {
// The socket worker owns all WinHTTP handles. Closing on the UI thread
// invalidates both queues before the next send and stops capture separately.
class LiveWire {
  std::mutex lock_;
  std::condition_variable signal_;
  std::deque<std::string> outbound_, inbound_;
  std::string background_;
  size_t sending_ = 0, received_ = 0;
  bool Push(std::deque<std::string>& queue, size_t& bytes, std::string packet) {
    std::lock_guard<std::mutex> guard(lock_);
    if (closed || packet.empty() || queue.size() >= 256 || bytes + packet.size() > 256000) return false;
    bytes += packet.size();
    queue.push_back(std::move(packet));
    signal_.notify_one();
    return true;
  }
  static std::string Pop(std::deque<std::string>& queue, size_t& bytes) {
    if (queue.empty()) return {};
    auto text = std::move(queue.front());
    queue.pop_front();
    bytes -= text.size();
    return text;
  }
  void Run(const std::string& owner, const std::string& title);
 public:
  std::atomic<bool> closed{false};
  static std::shared_ptr<LiveWire> Start(const std::string& owner, const std::string& title);
  void Close() {
    closed = true;
    signal_.notify_all();
  }
  bool Send(std::string packet) { return Push(outbound_,sending_,std::move(packet)); }
  std::string Read(std::string& background) {
    std::lock_guard<std::mutex> guard(lock_);
    if (closed || inbound_.empty()) return {};
    background.swap(background_);
    return Pop(inbound_,received_);
  }
};
}  // namespace phub::local
