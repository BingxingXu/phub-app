#pragma once
#include "pilot_decision.h"
#include "../../../../native/rig-runtime/rig.h"

namespace phub::lynx_host {
// Host-only protocol. The server can produce audio and captions, never
// game actions. Millisecond times are monotonic and supplied by the caller.
class CoachProtocol {
  using J = nlohmann::json;
  enum class Phase { connecting, configuring, listening };
  Phase phase_ = Phase::connecting;
  int64_t start_;
  size_t sent_ = 0;
  std::string transcript_, latest_;
  J pending_, policy_;
  J Decide(int64_t now, const char* op, J request) {
    request["op"] = op;
    request["now"] = now;
    request["state"] = policy_;
    const auto bytes = request.dump();
    std::vector<uint8_t> buffer(128 * 1024);
    auto n = phub_rig_coach(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size(),
                            buffer.data(), buffer.size());
    Check(n > 0 && static_cast<size_t>(n) <= buffer.size());
    auto result = J::parse(buffer.begin(), buffer.begin()+n);
    if (result.contains("error")) throw local::Failure{result.at("error")=="limit" ? "limit" : "invalid_event"};
    Check(result.at("state").is_object());
    policy_ = std::move(result.at("state"));
    return result;
  }

  static void Check(bool ok, const char* code = "invalid_event") {
    if (!ok) throw local::Failure{code};
  }
 public:
  struct Output {
    std::vector<J> packets;
    std::string audio, caption;
    bool listen = false, interrupt = false;
  };
  static std::string Snapshot(const J& data) {
    Check(data.is_object() && data.at("state").is_object() &&
      data.size() == 1u + data.count("event") + data.count("announce") &&
      (!data.contains("announce") || (data.at("announce").is_boolean() &&
        (!data.at("announce").get<bool>() || data.contains("event")))), "invalid_value");
    if (data.contains("event")) {
      const auto text = data.at("event").get<std::string>();
      size_t units = 0;
      for (unsigned char c : text) if ((c & 0xc0) != 0x80) units += c >= 0xf0 ? 2 : 1;
      Check(units <= 80 && PilotDecision::Text(text,80),"invalid_value");
    }
    auto raw = data.dump();
    Check(raw.size() <= 1024,"invalid_value");
    return raw;
  }
  CoachProtocol(int64_t now, const J& snapshot) : start_(now), latest_(Snapshot(snapshot)) {}
  void CheckTime(int64_t now) const {
    Check(now >= start_ && now - start_ < 120000,"expired");
    Check(phase_ == Phase::listening || now - start_ < 15000,"timeout");
  }
  void Update(const J& snapshot) {
    pending_ = Snapshot(snapshot) == latest_ ? J(nullptr) : snapshot;
  }
  J Capture(const std::string& base64) {
    Check(phase_ == Phase::listening && base64.size() == 4268,"invalid_audio");
    sent_ += base64.size();
    Check(sent_ <= 5200000,"limit");
    return {{"type","input_audio_buffer.append"},{"audio",base64}};
  }
  Output Flush(int64_t now, bool playing) {
    CheckTime(now);
    Output output;
    if (phase_ != Phase::listening || pending_.is_null()) return output;
    auto action = Decide(now,"poll",{{"snapshot",pending_.dump()},{"playing",playing}});
    if (!action.contains("text")) return output;
    latest_ = pending_.dump();
    pending_ = nullptr;
    const J content{{"type","input_text"},{"text",action.at("text")}};
    const J item{{"type","message"},{"role","user"},{"content",J::array({content})}};
    output.packets.push_back({{"type","conversation.item.create"},{"item",item}});
    if (action.value("speak",false)) {
      output.packets.push_back({{"type","response.create"}});
    }
    return output;
  }
  Output Receive(int64_t now, const std::string& frame, const std::string& background = std::string()) {
    CheckTime(now);
    Check(frame.size() <= 65536);
    const auto event = J::parse(frame);
    const auto type = event.at("type").get<std::string>();
    Check(type != "error", "failed");
    Output output;
    if (phase_ == Phase::connecting) {
      Check(type == "session.created");
      phase_ = Phase::configuring;
      const auto config = Decide(now,"config",{{"snapshot",latest_},{"webContext",background}}).at("config");
      output.packets.push_back({{"type","session.update"},{"session",config}});
    } else if (phase_ == Phase::configuring) {
      Check(type == "session.updated");
      phase_ = Phase::listening;
      output.listen = true;
      output.caption = "正在听 · 说话即可打断";
    } else {
      auto action = Decide(now,"event",{{"event",event}});
      if (action.value("interrupt",false)) {
        transcript_.clear();
        output.interrupt = true;
        output.caption = "正在听…";
      }
      if (action.value("reset",false)) transcript_.clear();
      if (action.value("play",false)) output.audio = event.at("delta").get<std::string>();
      if (action.contains("caption")) {
        transcript_ += action.at("caption").get<std::string>();
        size_t count = 0;
        for (size_t i = transcript_.size(); i > 0; --i) {
          if ((static_cast<unsigned char>(transcript_[i-1]) & 0xc0) != 0x80 && ++count > 180) {
            transcript_.erase(0,i);
            break;
          }
        }
        output.caption = transcript_;
      }
    }
    return output;
  }
};
}  // namespace phub::lynx_host
