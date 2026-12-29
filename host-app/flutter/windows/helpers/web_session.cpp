#include "web_session.h"

#include <nlohmann/json.hpp>

#include <set>
#include <stdexcept>
#include <utility>

namespace phub::web {
namespace {
using Json = nlohmann::json;

// Apply this limit before constructing a potentially deeply nested DOM. Stop
// ambiguous packets (including escaped duplicate keys) before dispatch.
Json Object(const std::string& input, size_t limit) {
  if (input.empty() || input.size() > limit || input.find('\0') != std::string::npos) return nullptr;
  std::vector<std::set<std::string>> keys;
  auto check = [&](int depth, Json::parse_event_t event, Json& field) {
    if (depth > 64) throw std::invalid_argument("nesting");
    if (event == Json::parse_event_t::object_start) keys.emplace_back();
    if (event == Json::parse_event_t::object_end) keys.pop_back();
    if (event == Json::parse_event_t::key && !keys.back().insert(field.get<std::string>()).second)
      throw std::invalid_argument("duplicate");
    return true;
  };
  try {
    auto result = Json::parse(input, check, false);
    if (result.is_object()) return result;
  } catch (const std::invalid_argument&) {
  }
  return nullptr;
}
bool Positive(const Json& number) {
  return number.is_number_unsigned() && number > 0 && number <= 9007199254740991ULL;
}
}  // namespace

Session::Session(std::string nonce, std::string token, Save save, Progress progress, Lan lan)
    : entry_("https://" + nonce + ".game.phub.invalid/"), token_(std::move(token)), save_(std::move(save)),
      progress_(std::move(progress)), lan_(std::move(lan)) {}

bool Session::Navigate(const std::string& url, bool main_frame) {
  if (closed_ || closing_ || navigated_ || !main_frame || url != entry_) return false;
  navigated_ = true;
  return true;
}

bool Session::Serve(const std::string& url, const std::string& method, bool document) {
  if (!navigated_ || served_ || closing_ || closed_ || !document || url != entry_ || method != "GET") return false;
  served_ = true;
  return true;
}

std::string Session::Bootstrap(const std::string& sdk, const std::string& saved) const {
  auto storage = Object(saved, kMaxSave);
  if (!storage.is_object() || sdk.empty() || sdk.size() > 512 * 1024 || closed_ || navigated_) return {};
  Json boot = {{"lanV1", static_cast<bool>(lan_)}, {"recentProgressV1", static_cast<bool>(progress_)},
      {"sessionId", token_}, {"safeTop", 0}, {"storage", storage},
      {"spec", {{"entrypoint", "index.html"}, {"miniGame", {
          {"protocol", 1}, {"mode", "html"}, {"engine", "none"}, {"renderer", "web"},
          {"deviceOrientation", "portrait"}, {"requires", Json::array()}, {"webOnly", true}}}}}};
  // Always parse saved keys as data. In particular, an object literal would
  // treat "__proto__" differently from JSON.parse.
  return "(()=>{if(window!==top||location.href!==" + Json(entry_).dump() + ")return;"
         "const boot=JSON.parse(" + Json(boot.dump()).dump(-1, ' ', true) + ");"
         "const bridge=window.chrome.webview;"
         "const phubGamePort={postMessage:v=>bridge.postMessage(v)};"
         "bridge.addEventListener('message',e=>phubGamePort.onmessage?.({data:e.data}));"
         + sdk + "\n})();";
}

void Session::Send(const char* type, uint64_t revision) {
  Json payload{{"type", type}};
  if (revision) payload["revision"] = revision;
  if (payload["type"] == "storageError") payload["text"] = "存档写入失败";
  outgoing_.push_back(Json{{"v", 1}, {"seq", ++sent_}, {"type", "lifecycle"},
                           {"sessionId", token_}, {"payload", payload}}.dump());
}

Result Session::Receive(const std::string& source, bool top, const std::string& body) {
  if (closed_ || !served_ || !top || source != entry_) return Result::Rejected;
  auto msg = Object(body, kMaxPacket);
  if (!msg.is_object() || msg.size() != 5 || !Positive(msg["v"]) || msg["v"] != 1 ||
      msg["sessionId"] != token_ || !Positive(msg["seq"]) || msg["seq"] <= received_ ||
      !msg["type"].is_string() || !msg["payload"].is_object()) return Result::Rejected;
  const auto kind = msg["type"].get<std::string>();
  auto& p = msg["payload"];
  Result result = Result::Accepted;
  if (!attached_) {
    if (kind != "lifecycle" || p != Json{{"type", "attached"}}) return Result::Rejected;
    attached_ = true;
    Send(visible_ ? "show" : "hide");
  } else if (kind == "lan") {
    if (!lan_ || !visible_ || closing_ || !ready_ || body.size() > 6400 || p.size() != 2 ||
        !p["op"].is_string() || !p["value"].is_string() ||
        !lan_(p["op"].get_ref<const std::string&>(),p["value"].get_ref<const std::string&>()))
      return Result::Rejected;
  } else if (kind == "recentProgress") {
    RecentProgress value;
    if (p.size() != 2 || !Positive(p["id"]) || !p["frame"].is_string() ||
        !RecentProgress::Read(p["frame"].get_ref<const std::string&>(), value)) return Result::Rejected;
    const bool ok = visible_ && !closing_ && progress_ && progress_(value);
    Json reply{{"type", "agentResult"}, {"id", p["id"]}, {"ok", ok}};
    if (!ok) reply["error"] = {{"code", "closed"}, {"message", "Page unavailable"}};
    outgoing_.push_back(Json{{"v", 1}, {"seq", ++sent_}, {"type", "lifecycle"},
                             {"sessionId", token_}, {"payload", reply}}.dump());
  } else if (kind == "storage") {
    if (p.size() != 2 || !Positive(p["revision"]) || p["revision"] != revision_ + 1 ||
        !p["json"].is_string()) return Result::Rejected;
    const auto& data = p["json"].get_ref<const std::string&>();
    if (!Object(data, kMaxSave).is_object()) return Result::Rejected;
    ++revision_;
    write_failed_ = !save_(data);
    if (!write_failed_) Send("storageSaved", revision_);
    else Send("storageError");
  } else if (kind == "flushed" && closing_ && p.empty()) {
    Finish();
    result = write_failed_ ? Result::Error : Result::Closed;
  } else if (kind == "ready" && !closing_ && !ready_ && p == Json{{"orientation", "portrait"}}) {
    ready_ = true;
    result = Result::Ready;
  } else if (kind == "error" && p.size() == 1 && p["text"].is_string() && body.size() <= 16384) {
    result = Result::Error;
  } else if (!closing_ && body.size() <= 8192 &&
             ((kind == "snapshot" && p.size() == 1) ||
              (kind == "event" && p.size() == 2 && p["name"].is_string())) && p["state"].is_object()) {
    // Observations are never passed on to a model or stored.
  } else {
    return Result::Rejected;
  }
  received_ = msg["seq"].get<uint64_t>();
  return result;
}

bool Session::LanEvent(const std::string& event, const std::string& value) {
  if (!lan_ || !visible_ || !attached_ || !ready_ || closing_ || closed_) return false;
  const Json payload{{"type","lan"},{"event",event},{"value",value}};
  outgoing_.push_back(Json{{"v",1},{"seq",++sent_},{"type","lifecycle"},
                           {"sessionId",token_},{"payload",payload}}.dump());
  return true;
}

void Session::Visibility(bool visible) {
  if (closed_ || closing_ || visible_ == visible) return;
  visible_ = visible;
  if (attached_) Send(visible ? "show" : "hide");
}

bool Session::Close() {
  if (closed_) return false;
  if (!attached_) {
    Finish();
    return false;
  }
  if (!closing_) {
    Visibility(false);
    closing_ = true;
    Send("flush");
  }
  return true;
}

void Session::Finish() {
  closed_ = true;
  outgoing_.clear();
}

std::vector<std::string> Session::Drain() {
  return std::exchange(outgoing_, {});
}
}  // namespace phub::web
