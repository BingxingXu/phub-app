#pragma once

namespace phub::lynx_host {
enum Signal : unsigned {
  loaded = 1, painted = 2, intro = 4, navigation = 8, storage = 16, failed = 32,
};

// A newly created process or HWND alone is not a running miniapp.
class Lifecycle {
 public:
  explicit Lifecycle(bool game, bool frameOnly = false) : required_(loaded | painted | (frameOnly ? 0u : game ? intro : navigation | storage)) {}
  bool Receive(unsigned signal) {
    if (closed_) return false;
    if (signal & failed) { closed_ = true; return false; }
    seen_ |= signal;
    if (presented_ || (seen_ & required_) != required_) return false;
    presented_ = true;
    return true;
  }
  void Close() { closed_ = true; }
  bool Running() const { return presented_ && !closed_; }
 private:
  const unsigned required_;
  unsigned seen_ = 0;
  bool presented_ = false;
  bool closed_ = false;
};
}  // namespace phub::lynx_host
