#pragma once
#include <nlohmann/json.hpp>
#include <deque>
#include <string>

namespace phub {
// Owned by one game process. PHUB_RIG input contains no trusted scope
// fields, and only the host can set the consent state.
struct GodotTasks {
  using Json=nlohmann::json;
  struct Request { std::string id,raw; };
  enum class Consent { none, asking, granted, denied };
  Consent consent=Consent::none;
  std::deque<Request> incoming;
  std::deque<std::string> outgoing;
  bool Receive(const std::string& line) {
    auto packet=Json::parse(line.substr(9),nullptr,false);
    if (!packet.is_object() || packet.size()!=2 || !packet.contains("id") || !packet.at("id").is_string() ||
        !packet.contains("raw") || !packet.at("raw").is_string()) return false;
    auto id=packet.at("id").get<std::string>();
    auto raw=packet.at("raw").get<std::string>();
    if (id.empty() || id.size()>16 || id.find_first_not_of("0123456789")!=id.npos ||
        raw.size()>65539 || incoming.size()+outgoing.size()>=32) return false;
    incoming.push_back({std::move(id),std::move(raw)});
    return true;
  }
  void Respond(const std::string& id,Json result) {
    if (!result.is_object() || !result.contains("ok") || !result.at("ok").is_boolean())
      result={{"ok",false},{"error","runtime"}};
    auto frame=Json{{"type","rig_v3"},{"id",id},{"result",std::move(result)}}.dump()+"\n";
    if (frame.size()>65536) frame=Json{{"type","rig_v3"},{"id",id},
        {"result",{{"ok",false},{"error","too_large"}}}}.dump()+"\n";
    outgoing.emplace_back(std::move(frame));
  }
};
}  // namespace phub
