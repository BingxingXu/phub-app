#pragma once
#include "business/game_rig.h"
#include "../../native/shared/recent_progress.h"
#include <cstdint>
#include <functional>
#include <set>
#include <string>
#include <utility>

namespace phub {
// Only the host can arm a one-shot decision. An untrusted snapshot cannot
// replace options, replay a sequence or supply an executable command.
class GodotStatus {
  using Json=nlohmann::json;
 public:
  using Emit = std::function<std::string(const std::string&,const Json&,bool)>;
 private:
  int64_t revision_=0,lastId_=0,armed_=0;
  Json actions_=Json::array();
  bool legacy_=false;
  local::GamePolicy publication_;
  Json published_;
  bool engine_=false,painted_=false,paused_=false,configured_=false;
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
  void Publish(const Json& state) {
    // A publication never confers consent. Only an uninterrupted pause
    // handshake following the host click can use Rust's validated options.
    armed_=0;
    bool decision=false;
    auto fields=publication_.Publish(state,&decision);
    if (!fields.is_object()) return;
    const auto revision=state.at("seq").get<int64_t>();
    const bool paused=state.at("paused").get<bool>();
    if (paused!=paused_) {
      if (decision) armed_=revision;
      pending_.clear();
    }
    legacy_=!paused && !paused_ && !state.contains("publicStateVersion") &&
            fields.contains("score") && fields.at("score").is_number_integer() &&
            fields.contains("observation") && fields.at("observation").is_string() &&
            fields!=published_;
    actions_=state.at("actions");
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
  std::string Event(const Json& data,const Emit& emit) {
    if (!data.contains("event") || !data.at("event").is_string() ||
        data.size()!=1+data.count("silent")+data.count("context") ||
        (data.contains("silent") && !data.at("silent").is_boolean())) return "invalid_argument";
    const auto& event=data.at("event").get_ref<const std::string&>();
    if (event.find_first_not_of(" \r\n\t")==event.npos || event.find('\0')!=event.npos) return "invalid_argument";
    if (Points(event)>256) return "too_large";
    if (data.contains("context")) {
      const auto& context=data.at("context");
      if (!context.is_object() || !Matches(context)) return "invalid_argument";
      context_=context;
    }
    legacy_=false;
    if (!emit || !configured_ || !HasContext()) return "inactive";
    return emit(event,context_,data.value("silent",false));
  }
  std::string Agent(const Json& packet,const Emit& emit) {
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
      } else if (packet.at("op")=="emit") status=Event(data,emit);
      if (status=="ok" || status=="stored" || status=="accepted") pending_.insert(id);
    }
    return Json{{"type","agent_result"},{"id",id},{"status",status}}.dump()+"\n";
  }
 public:
  bool TakeProgress(RecentProgress& value) {
    return RecentProgress::Decode(std::exchange(progress_,0),value);
  }
  bool Ready() const { return engine_ && painted_ && revision_>0; }
  bool HasContext() const { return context_.is_object(); }
  // Old packs only publish a score and observation. Consume at most once
  // after draining the SDK batch, giving any explicit emit precedence.
  std::string TakeObservation() {
    if (!legacy_ || !Ready() || !configured_ || !HasContext()) return {};
    legacy_=false;
    auto event=published_.at("observation").get<std::string>();
    if (event.find_first_not_of(" \r\n\t")==event.npos || event.find('\0')!=event.npos ||
        event.size()>16384) return {};
    return event;
  }
  const Json& Context() const { return context_; }
  static Json GameContext(const Json& fields) {
    Json result=Json::object();
    for (const auto* key:{"phase","score"}) if (fields.contains(key)) result[key]=fields.at(key);
    if (fields.contains("snapshot") && fields.at("snapshot").is_object())
      result["snapshot"]=fields.at("snapshot");
    else result["snapshot"]=fields;
    return result;
  }
  bool Paused() const { return paused_; }
  bool CanChoose() const { return Ready() && !paused_ && !actions_.empty() && !armed_; }
  uint64_t Arm() {
    if (!CanChoose()) return 0;
    const auto timeout=publication_.Arm();
    if (timeout) armed_=revision_;
    return timeout;
  }
  uint64_t Remaining(bool active) { return publication_.Remaining(active); }
  bool Armed() const { return armed_!=0; }
  void Disarm() {
    armed_=0;
    publication_.Resume();
  }
  bool AwaitingChoice() const { return paused_ && armed_ && armed_==revision_; }
  Json Decision() const {
    if (!AwaitingChoice()) return nullptr;
    return {{"task","decision"},{"event",published_.at("observation")},{"actions",actions_}};
  }
  std::string Commit(const std::string& id,bool active) {
    if (!AwaitingChoice()) return {};
    auto command=publication_.Commit(revision_,id,active);
    Disarm();
    return command;
  }
  std::string Line(const std::string& line,const Emit& emit={}) noexcept {
    try {
      if (!engine_) {
        engine_=line=="PHUB_ENGINE 4.4.1";
        return {};
      }
      if (line=="PHUB_FRAME 4.4.1") { painted_=true; return {}; }
      auto space=line.find(' ');
      if (space==line.npos) return {};
      const auto op=line.substr(0,space);
      if (op!="PHUB_PUBLISH" && op!="PHUB_AGENT" && op!="PHUB_RECEIPT") return {};
      auto packet=line.size()>32768 ? Json() : Json::parse(line.substr(space+1),nullptr,false);
      if (!packet.is_object()) {
        if (op=="PHUB_PUBLISH") Disarm();
        return {};
      }
      if (op=="PHUB_PUBLISH") Publish(packet);
      if (op=="PHUB_AGENT") return Agent(packet,emit);
      if (op=="PHUB_RECEIPT" && packet.size()==2 && packet.contains("status") &&
          packet.contains("id") && packet.at("id").is_number_integer() &&
          (packet.at("status")=="ok" || packet.at("status")=="stored" || packet.at("status")=="accepted")) pending_.erase(packet.at("id").get<int64_t>());
    } catch (...) { /* Invalid untrusted fields do not advance the page. */ }
    return {};
  }
};
}  // namespace phub
