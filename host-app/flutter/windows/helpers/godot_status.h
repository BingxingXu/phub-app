#pragma once
#include <nlohmann/json.hpp>
#include "../../native/shared/recent_progress.h"
#include <cstdint>
#include <set>
#include <string>
#include <utility>

namespace phub {
// Read-only Godot bridge. Accept context only as a projection of the latest
// public state. The child cannot grant itself executable actions.
class GodotStatus {
  using Json=nlohmann::json;
  int64_t revision_=0,lastId_=0;
  Json published_;
  bool painted_=false,paused_=false,configured_=false;
  std::set<int64_t> pending_;
  Json context_;
  uint64_t progress_ = 0;
  bool Progress(const Json& data) {
    RecentProgress value;
    if (data.size()==1 && data.contains("clear") && data.at("clear")==true) {
      progress_=value.Pack();
      return true;
    }
    std::string frame;
    if (data.size()==1 && data.contains("percent") && data.at("percent").is_number_integer())
      frame="p"+data.at("percent").dump();
    else if (data.size()==2 && data.contains("current") && data.at("current").is_number_integer() &&
             data.contains("total") && data.at("total").is_number_integer())
      frame="r"+data.at("current").dump()+"/"+data.at("total").dump();
    if (!RecentProgress::Read(frame,value)) return false;
    progress_=value.Pack();
    return true;
  }
  static size_t Points(const std::string& text) {
    size_t count=0;
    for (unsigned char c:text) if ((c&0xc0)!=0x80) ++count;
    return count;
  }
  static bool ValidContext(const Json& fields) {
    if (fields.empty() || fields.size()>20 || Points(fields.dump())>1024) return false;
    for (const auto& [key,value]:fields.items()) {
      if (key.empty() || Points(key)>32 || key=="__proto__" || key=="constructor" || key=="prototype") return false;
      if (value.is_string()) {
        if (Points(value.get_ref<const std::string&>())>128) return false;
      } else if (!value.is_boolean() && !value.is_number()) return false;
    }
    return true;
  }
  void Publish(const Json& state) {
    for (auto key : {"seq","paused","actions"}) if (!state.contains(key)) return;
    if (!state.at("seq").is_number_integer() || !state.at("paused").is_boolean() ||
        state.at("actions") != Json::array()) return;
    auto revision=state.at("seq").get<int64_t>();
    if (revision <= revision_ || revision > 9007199254740991LL) return;
    bool paused=state.at("paused").get<bool>();
    if (paused && (paused_ || !revision_)) return;
    auto fields=state;
    for (auto key:{"seq","paused","actions"}) fields.erase(key);
    if (fields.contains("publicStateVersion")) {
      const auto& version=fields.at("publicStateVersion");
      if (!version.is_number_integer() || version!=2) return;
      fields.erase("publicStateVersion");
      if (!ValidContext(fields)) return;
    }
    if (paused!=paused_) {
      if (fields!=published_) return;
      pending_.clear();
    }
    paused_=paused;
    context_=nullptr;
    published_=std::move(fields);
    revision_=revision;
  }
  bool Matches(const Json& data) const {
    if (data.empty() || data.dump().size() > 16384) return false;
    for (const auto& [key,value] : data.items())
      if (!published_.contains(key) || published_.at(key) != value) return false;
    return true;
  }
  std::string Agent(const Json& packet) {
    if (!packet.contains("id") || !packet.at("id").is_number_integer()) return {};
    const auto id=packet.at("id").get<int64_t>();
    if (id<=0 || id>9007199254740991LL) return {};
    std::string status="invalid_argument";
    if (packet.size()==4 && packet.contains("v") && packet.contains("op") && packet.contains("data") &&
        id>lastId_ && packet.at("v").is_number_integer() && packet.at("v")==1 &&
        packet.at("data").is_object() && packet.at("op").is_string()) {
      lastId_=id;
      const auto& data=packet.at("data");
      if (paused_ || !revision_) status="closed";
      else if (pending_.size()>=32) status="busy";
      else if (packet.at("op")=="setRecentProgress") {
        if (Progress(data)) status="ok";
      } else if (packet.at("op")=="init" && data.size()==2 && data.contains("version") &&
               data.contains("description") && data.at("version").is_number_integer() &&
               data.at("version")==1 && data.at("description").is_string() &&
               !data.at("description").get_ref<const std::string&>().empty() &&
               data.at("description").get_ref<const std::string&>().size() <= 512) {
        configured_=true;
        status="ok";
      } else if (packet.at("op")=="updateContext" && configured_ && Matches(data)) {
        context_=data;
        status="ok";
      } else if (packet.at("op")=="emit") status="inactive";
      if (status=="ok") pending_.insert(id);
    }
    return Json{{"type","agent_result"},{"id",id},{"status",status}}.dump()+"\n";
  }
 public:
  bool TakeProgress(RecentProgress& value) {
    return RecentProgress::Decode(std::exchange(progress_,0),value);
  }
  bool Ready() const { return painted_ && revision_>0; }
  bool HasContext() const { return context_.is_object(); }
  std::string Line(const std::string& line) noexcept {
    try {
      if (line=="PHUB_FRAME 4.4.1") { painted_=true; return {}; }
      auto space=line.find(' ');
      if (space==line.npos || line.size()>32768) return {};
      const auto op=line.substr(0,space);
      if (op!="PHUB_PUBLISH" && op!="PHUB_AGENT" && op!="PHUB_RECEIPT") return {};
      auto packet=Json::parse(line.substr(space+1),nullptr,false);
      if (!packet.is_object()) return {};
      if (op=="PHUB_PUBLISH") Publish(packet);
      if (op=="PHUB_AGENT") return Agent(packet);
      if (op=="PHUB_RECEIPT" && packet.size()==2 && packet.contains("status") &&
          packet.contains("id") && packet.at("id").is_number_integer() &&
          packet.at("status")=="ok") pending_.erase(packet.at("id").get<int64_t>());
    } catch (...) { /* Invalid untrusted fields do not advance the page. */ }
    return {};
  }
};
}  // namespace phub
