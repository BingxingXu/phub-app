#pragma once
#include "../business/roles.h"
#include <algorithm>
#include <nlohmann/json.hpp>

namespace phub::lynx_host {
struct PilotDecision {
  std::string prompt;
  nlohmann::json actions = nlohmann::json::array();
  nlohmann::json context = nlohmann::json::object();
  std::string seatRole{}, seatVersion{};
  static bool Text(const std::string& value, size_t limit) {
    return value.find_first_not_of(" \t\r\n") != std::string::npos && value.find('\0') == std::string::npos &&
      static_cast<size_t>(std::count_if(value.begin(), value.end(),
        [](unsigned char c) { return (c & 0xc0) != 0x80; })) <= limit;
  }
  static std::string Headline(const std::string& prompt) {
    const auto last = prompt.find_last_not_of(" \t\r\n");
    if (last == std::string::npos) return {};
    const auto first = prompt.find_first_not_of(" \t\r\n");
    const auto line = prompt[first] == '{' ? std::string::npos : prompt.rfind('\n',last);
    const bool instructions = line != std::string::npos && line > first;
    const auto start = instructions ? prompt.find_first_not_of(" \t\r",line+1) : first;
    const auto raw = prompt.substr(start,last-start+1);
    std::string text;
    if (raw.front() == '{') {
      const auto packet = nlohmann::json::parse(raw,nullptr,false);
      if (!packet.is_object() || ((instructions || packet.contains("操作方")) &&
          (!packet.contains("操作方") || packet.at("操作方") != "玩家"))) return {};
      const char* key = packet.contains("headline") ? "headline" : "事件";
      if (packet.contains(key)) {
        if (!packet.at(key).is_string()) return {};
        text = packet.at(key).get<std::string>();
      }
      if (text.find_first_not_of(" \t\r\n") == std::string::npos && packet.contains("本次事件") &&
          packet.at("本次事件").is_string()) text = packet.at("本次事件").get<std::string>();
    } else {
      if (instructions) return {};
      text = raw.substr(0,raw.find("。"));
    }
    return Text(text,64) ? text : std::string{};
  }
  static PilotDecision Parse(const std::string& op, const std::string& raw, const std::string& handle) {
    if (op == "play") {
      if (!Text(raw, 2000)) throw local::Failure{"invalid_scenario"};
      return {raw};
    }
    const bool seat = op == "seatAction";
    if (raw.size() > (seat ? 17000u : 16384u)) throw local::Failure{"invalid_actions"};
    const auto packet = nlohmann::json::parse(raw, nullptr, false);
    if (seat && (handle.empty() || packet.size() != 2 || !packet.contains("decision") ||
                 !packet.contains("handle") || packet.at("handle") != handle)) throw local::Failure{"inactive"};
    const auto& data = seat ? packet.at("decision") : packet;
    if (!data.is_object() || data.size() != 2 || !data.contains("observation") || !data.contains("actions") ||
        !data.at("observation").is_string() || !Text(data.at("observation").get<std::string>(), 16384))
      throw local::Failure{"invalid_actions"};
    const auto& options = data.at("actions");
    if (!options.is_array() || options.empty() || options.size() > 12) throw local::Failure{"invalid_actions"};
    PilotDecision out{data.at("observation").get<std::string>()};
    std::set<std::string> ids;
    for (const auto& item : options) {
      if (!item.is_object() || item.size() != 2 || !item.contains("id") || !item.contains("label") ||
          !item.at("id").is_string() || !item.at("label").is_string()) throw local::Failure{"invalid_actions"};
      const auto id = item.at("id").get<std::string>();
      if (id.empty() || id.size() > 40 || !Text(item.at("label").get<std::string>(), 50) ||
          id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-") != std::string::npos ||
          !ids.insert(id).second) throw local::Failure{"invalid_actions"};
      out.actions.push_back(item);
    }
    return out;
  }
};
}  // namespace phub::lynx_host
