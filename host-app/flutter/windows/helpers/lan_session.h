#pragma once
#include <nlohmann/json.hpp>
#include <atomic>
#include <cstring>
#include <string>
#include <utility>

namespace phub {
// The VM/port thread owns Room. Only the native prompt's answer crosses threads.
template<class Room>
class LanSession {
 public:
  LanSession(Room& room, std::string game) : room_(room), game_(std::move(game)) {}

  bool FromGame(const char* raw) {
    if (!raw || std::strlen(raw) > 6144) return false;
    using Json = nlohmann::json;
    unsigned keys = 0;
    // Count keys before the DOM can collapse duplicates. No nested objects.
    auto check = [&](int depth, Json::parse_event_t kind, Json&) {
      if (kind == Json::parse_event_t::key) ++keys;
      return depth <= 1;
    };
    const Json frame = Json::parse(raw, check, false);
    return keys == 2 && frame.is_object() && frame.size() == 2 &&
           frame.contains("op") && frame["op"].is_string() &&
           frame.contains("value") && frame["value"].is_string() &&
           Receive(frame["op"].get_ref<const std::string&>(), frame["value"].get_ref<const std::string&>());
  }

  bool Receive(const std::string& op, const std::string& value) {
    if (value.size() > 960 || value.find('\0') != std::string::npos) return false;
    if (op == "data") {
      if (!opened_ || value.empty()) return false;
      room_.command(op,value);
      return true;
    }
    if (op == "close" && value.empty()) {
      pending_.clear();
      error_.clear();
      Suspend(false);
      return true;
    }
    if (op == "join" ? !Room::valid_address(value) :
        ((op != "host" && op != "scan") || !value.empty())) return false;
    if (!pending_.empty()) return false;
    pending_ = op;
    value_ = value;
    return true;
  }

  bool Asking() const { return consent_.load() == Consent::asking; }
  bool Busy() const { return opened_ || closed_ || !pending_.empty() || !error_.empty(); }
  void Answer(bool allow) {
    auto expected = Consent::asking;
    consent_.compare_exchange_strong(expected, allow ? Consent::allowed : Consent::denied);
  }

  // Called once per visible frame, never from a QuickJS emit or WebView callback.
  template<class Ask, class Send>
  void Tick(Ask ask, Send send) {
    if (!pending_.empty()) {
      if (consent_ == Consent::unknown) {
        consent_ = Consent::asking;
        if (!ask()) Answer(false);
      }
      if (Asking()) return;
      if (consent_ != Consent::allowed) error_ = "denied";
      else if (!opened_ && !room_.open(game_)) error_ = "unavailable";
      else {
        opened_ = true;
        room_.command(pending_,value_);
      }
      pending_.clear();
    }
    for (int i = 0; i < 16; ++i) {
      std::string event, value;
      if (closed_) {
        closed_ = false;
        event = "closed";
        value = hidden_ ? "hidden" : "self";
      } else if (!error_.empty()) {
        event = "error";
        value.swap(error_);
      } else if (!opened_ || !room_.poll(event,value)) break;
      if (!send(event,value)) break;
    }
  }

  void Suspend(bool hidden = true) {
    if (opened_) {
      room_.command("close","");
      room_.close();
      opened_ = false;
      hidden_ = hidden;
      closed_ = true;
    }
    if (!Asking()) pending_.clear();
  }

 private:
  enum class Consent { unknown, asking, allowed, denied };
  std::atomic<Consent> consent_{Consent::unknown};
  Room& room_;
  const std::string game_;
  std::string pending_, value_, error_;
  bool opened_ = false, closed_ = false, hidden_ = false;
};
}  // namespace phub
