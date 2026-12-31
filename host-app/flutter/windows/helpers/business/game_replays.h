#pragma once
#include "../packages.h"
#include "public_replay.h"
#include "game_archive.h"
#include "roles.h"
#include "host_core.h"
#include <algorithm>
#include <set>
#include <nlohmann/json.hpp>
#include <flutter/encodable_value.h>

namespace phub::local {
class GameReplays {
  using J = nlohmann::json;
  using Value = flutter::EncodableValue;
  using Map = flutter::EncodableMap;
  using List = flutter::EncodableList;
 public:
  static Value Page(const std::string& owner, bool visits, const std::string& action,
                    const std::string& handle, int index, List* recent = nullptr, std::set<std::string>* played = nullptr, J* snapshot = nullptr, const Guest* guest = nullptr) {
    Value response(Map{});
    const auto* selected = action=="list" ? nullptr : packages::TableForHandle(handle);
    if (action!="list" && !selected) throw Failure{"stale_entry"};
    List games;
    for (const auto& profile : packages::tableProfiles) {
      if (selected && &profile!=selected) continue;
      const auto& app = profile.app;
      GameArchive(owner,app.id,[&](std::string& raw) {
        auto rows = raw.empty() ? J::array() : J::parse(raw);
        if (!rows.is_array()) throw Failure{"storage_error"};
        const bool write = action == "delete" || action == "hide" || action == "restore";
        if (action != "list") {
          const auto it = std::find_if(rows.begin(),rows.end(),[&](const J& row) {
            return packages::GameHandle(app.id,row.at("version").get<std::string>()) == handle;
          });
          if (it == rows.end()) throw Failure{"stale_entry"};
          if (visits ? (action!="hide" && action!="restore" && action!="resume" && action!="replay") :
                       (action!="read" && action!="delete")) throw Failure{"invalid"};
          const auto plan = HostCore("replayAction", {{"action",action},{"finished",it->contains("steps")},
              {"hidden",it->value("hidden",false)}});
          const auto next = plan.at("next").get<std::string>();
          if (next=="hide" || next=="restore") (*it)["hidden"] = next=="hide";
          else if (next=="resume" && it->contains("records")) return false;
          else if (!it->contains("steps") || !it->at("steps").is_array() || it->at("steps").empty()) throw Failure{"invalid"};
          else if (next=="full" || next=="page") {
            const int count = static_cast<int>(it->at("steps").size());
            J turns = J::array(), highlights = J::array();
            for (int i=0; i<count; ++i) {
              turns.push_back(PublicReplay::Describe(app.id,*it,i));
              if (PublicReplay::Highlight(app.id,it->at("steps").at(i))) highlights.push_back(i);
            }
            const auto page = HostCore("replay", {{"turns",turns},{"evidence",highlights},{"full",visits},
                {"result",PublicReplay::Describe(app.id,*it,count)},{"step",index}});
            Map fields{{Value("text"),Value(page.at("text").get<std::string>())}};
            if (!visits) {
              if (snapshot) *snapshot = *it;
              List cards;
              for (const auto& n : page.at("evidence")) cards.emplace_back(n.get<int>());
              fields[Value("step")] = Value(page.at("step").get<int>());
              fields[Value("count")] = Value(page.at("count").get<int>());
              fields[Value("evidence")] = Value(std::move(cards));
            }
            response = Value(std::move(fields));
            return false;
          } else if (next=="delete") rows.erase(it);
          else throw Failure{"invalid"};
        }
        if (played && !rows.empty()) played->insert(app.id);
        for (const auto& row : rows) {
          const auto id = packages::GameHandle(app.id,row.at("version").get<std::string>());
          const auto time = row.at("time").get<int64_t>();
          const bool done = row.contains("steps");
          if (visits) {
            if (!recent || row.value("hidden",false)) continue;
            recent->emplace_back(Map{{Value("entryId"),Value(app.id)},{Value("handle"),Value(id)},
              {Value("label"),Value(done ? PublicReplay::Field(row.at("result"),"label","已完成") : "继续对局")},{Value("time"),Value(time)},
              {Value("steps"),Value(static_cast<int>(row.at(done ? "steps" : "records").size()))},
              {Value("finished"),Value(done)}});
          } else if (done) {
            bool memories = guest && std::any_of(guest->experiences.begin(),guest->experiences.end(),
                [&](const auto& item){ return item.game == id; });
            games.emplace_back(Map{{Value("id"),Value(id)},{Value("title"),Value(app.title)},
              {Value("label"),Value(PublicReplay::Field(row.at("result"),"label","已完成"))},{Value("watch"),Value(row.at("watch").get<bool>())},{Value("created"),Value(time)},{Value("hasMemories"),Value(memories)}});
          }
        }
        if (write) raw = rows.dump();
        return write;
      });
    }
    if (!visits && action=="delete") return Page(owner,false,"list","",0,nullptr,nullptr,nullptr,guest);
    if (!visits && action=="list") {
      response = Value(Map{{Value("items"),Value(std::move(games))}});
    }
    return response;
  }
};
}  // namespace phub::local
