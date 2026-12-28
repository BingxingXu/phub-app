#pragma once
#include "../packages.h"
#include "public_replay.h"
#include "game_archive.h"
#include "roles.h"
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
        const bool write = action == "delete" || action == "hide";
        if (action != "list") {
          const auto it = std::find_if(rows.begin(),rows.end(),[&](const J& row) {
            return packages::GameHandle(app.id,row.at("version").get<std::string>()) == handle;
          });
          if (it == rows.end()) throw Failure{"stale_entry"};
          if (visits && action == "hide") (*it)["hidden"] = true;
          else if (visits && action == "resume" && it->contains("records")) return false;
          else if (!it->contains("steps") || !it->at("steps").is_array() || it->at("steps").empty()) throw Failure{"invalid"};
          else if (visits && action == "replay") {
            std::string text;
            for (int i=0; i<static_cast<int>(it->at("steps").size()); ++i) text += PublicReplay::Describe(app.id,*it,i) + "\n\n";
            response = Value(Map{{Value("text"),Value(text)}});
            return false;
          } else if (!visits && action == "read" && index >= 0 && static_cast<size_t>(index) <= it->at("steps").size()) {
            if (snapshot) *snapshot = *it;
            List cards;
            const int count = static_cast<int>(it->at("steps").size());
            for (int i=0; i<count; ++i) {
              const auto& event = it->at("steps").at(i);
              if (PublicReplay::Highlight(app.id,event))
                cards.emplace_back(i);
            }
            response = Value(Map{{Value("text"),Value(PublicReplay::Describe(app.id,*it,index))},{Value("step"),Value(index)},
              {Value("count"),Value(count)},{Value("evidence"),Value(cards)}});
            return false;
          } else if (!visits && action == "delete") rows.erase(it);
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
            const auto description = (row.at("watch").get<bool>() ? "旁观 · " : "参与 · ") +
              PublicReplay::Field(row.at("result"),"label","已完成");
            bool memories = guest && std::any_of(guest->experiences.begin(),guest->experiences.end(),
                [&](const auto& item){ return item.game == id; });
            games.emplace_back(Map{{Value("id"),Value(id)},{Value("title"),Value(app.title)},
              {Value("description"),Value(description)},{Value("created"),Value(time)},{Value("hasMemories"),Value(memories)}});
          }
        }
        if (write) raw = rows.dump();
        return write;
      });
    }
    if (!visits && action=="delete") return Page(owner,false,"list","",0,nullptr,nullptr,nullptr,guest);
    if (!visits && action=="list") {
      const auto time = [](const Value& item) { return std::get<int64_t>(std::get<Map>(item).at(Value("created"))); };
      std::stable_sort(games.begin(),games.end(),[&](const Value& a,const Value& b){ return time(a)>time(b); });
      response = Value(Map{{Value("items"),Value(std::move(games))}});
    }
    return response;
  }
};
}  // namespace phub::local
