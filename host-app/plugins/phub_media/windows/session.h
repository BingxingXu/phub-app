#pragma once
#include <deque>
#include <string>
#include <nlohmann/json.hpp>

namespace phub::video {
// UI-thread only. Keep terminal state readable after the native window closes.
class Session {
  using Json=nlohmann::json;
  std::string id_;
  int64_t seq_=0,generation_=1;
  std::deque<Json> events_;
 public:
  int64_t position=0,duration=0;
  bool playing=false,closed=false;
  std::string role;
  explicit Session(std::string id):id_(std::move(id)) { Emit("buffering"); }
  bool Valid(const std::string& id,int64_t generation,bool read) const {
    return id==id_ && generation>0 && (read ? generation<=generation_ : !closed && generation==generation_);
  }
  void Emit(const std::string& type,bool invalidate=false,const std::string& error={}) {
    if (closed) return;
    if (invalidate) ++generation_;
    if (type=="playing") playing=true;
    if (type=="ended" || type=="paused" || type=="closed" || type=="error") playing=false;
    if (type=="closed") closed=true;
    if (type=="progress" && !events_.empty() && events_.back().at("type")==type) events_.pop_back();
    Json e={{"type",type},{"seq",++seq_},{"positionMs",position},{"durationMs",duration},
            {"generation",generation_},{"playing",playing}};
    if (!error.empty()) e["error"]=error;
    if (!role.empty()) e["roleId"]=role;
    events_.push_back(std::move(e));
    if (events_.size()>32) events_.pop_front();
  }
  Json Read(int64_t after=-1) const {
    Json result={{"session",{{"id",id_},{"generation",generation_}}},{"player",events_.back()}};
    if (after>=0) {
      auto& rows=result["events"]=Json::array();
      for (const auto& event:events_) if (event.at("seq")>after) rows.push_back(event);
    }
    return result;
  }
};
}  // namespace phub::video
