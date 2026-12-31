#pragma once
#include "roles.h"
#include "../../../../native/rig-runtime/rig.h"
#include <memory>
#include <nlohmann/json.hpp>
#include <set>

namespace phub::local {
inline nlohmann::json HostCore(const char* operation, nlohmann::json input) {
  input["cmd"] = "hostCore";
  input["op"] = operation;
  const auto bytes = input.dump();
  std::unique_ptr<char, decltype(&phub_task_free)> reply(
      phub_task_call(reinterpret_cast<const uint8_t*>(bytes.data()), bytes.size()), phub_task_free);
  if (!reply) throw Failure{"unavailable"};
  auto result = nlohmann::json::parse(reply.get());
  if (!result.value("ok", false)) throw Failure{"invalid"};
  return result;
}

inline std::string MarketPath(bool owner, const std::string& cursor) {
  nlohmann::json request{{"private",owner}};
  if (!cursor.empty()) request["cursor"] = cursor;
  return HostCore("marketRequest",std::move(request)).at("path").get<std::string>();
}

inline std::string CatalogCursor(const nlohmann::json& page, std::set<std::string>& seen, bool owner) {
  const auto reply = HostCore("catalog", {{"visited", seen}, {"count", page.at("apps").size()},
      {"next", page.contains("nextCursor") ? page.at("nextCursor") : nlohmann::json(nullptr)}, {"private", owner}});
  if (reply.at("cursor").is_null()) return {};
  auto cursor = reply.at("cursor").get<std::string>();
  seen.insert(cursor);
  return cursor;
}
}  // namespace phub::local
