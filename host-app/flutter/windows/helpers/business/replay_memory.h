#pragma once
#include "host_core.h"

namespace phub::local {
inline nlohmann::json ReplayMemory(const Guest& guest, const std::string& app, const std::string& title,
                                  const nlohmann::json& archive, bool save,
                                  const std::string& seat, const std::string& text) {
  using J = nlohmann::json;
  J roles = J::array();
  for (const auto& [id,binding] : guest.RolesFor(app).seats)
    roles.push_back({{"id",id},{"name",guest.Get(id).name},{"seat",binding.first},{"version",binding.second}});
  return HostCore("replayMemory", {{"roles",std::move(roles)},{"title",title},{"events",archive.at("steps")},
      {"bindings",archive.value("bindings",J::object())},{"save",save},{"seat",seat},{"text",text}});
}
}  // namespace phub::local
