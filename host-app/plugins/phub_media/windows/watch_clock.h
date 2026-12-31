#pragma once
#include "timeline.h"
#include "../../../flutter/windows/helpers/business/host_core.h"
#include <atomic>
#include <memory>

namespace phub::video {
// Tick and cancellation run on the window thread. A worker may finish after
// invalidation. It owns only its reply and can never publish directly to the UI.
class WatchClock {
 public:
  struct Reply {
    int64_t at=0;
    std::string answer;
    bool failed=false;
    std::atomic<bool> cancelled{false},finished{false};
    virtual bool Current() const=0;
    virtual ~Reply()=default;
  };
 private:
  std::string shown_;
  std::vector<Track> tracks_;
  Json notes_;
  std::vector<std::string> history_;
  std::shared_ptr<Reply> pending_;
  int64_t next_=0,hide_=0,earliest_=0,lastMs_=-1;
  bool awaitingSeek_=false;
  bool failed_=false;

  Json Recent(const char* field,int64_t ms,bool dialogue) const {
    const auto& rows=notes_.at(field);
    auto end=std::upper_bound(rows.begin(),rows.end(),ms,
        [](int64_t time,const Json& row){ return time<row.at(0).get<int64_t>(); });
    auto it=end;
    for (int n=0;n<8 && it!=rows.begin();++n) --it;
    Json values=Json::array();
    for (;it!=end;++it) {
      const auto until=it->at(1).get<int64_t>();
      if (until<=ms-8000 || (dialogue && until>ms) ||
          (dialogue ? until : it->at(0).get<int64_t>())<earliest_) continue;
      // Check speech against its original end before bounding the visual
      // interval. A frame can be visible even at the exact start of a shot.
      const auto observed=dialogue ? until : std::min(until,ms);
      values.push_back(Json::array({it->at(0),observed,Limited(it->at(2).get_ref<const std::string&>(),160)}));
    }
    return values;
  }
 public:
  explicit WatchClock(Json notes):notes_(std::move(notes)) {
    tracks_=Tracks(notes_,notes_.at("analysis"));
    tracks_.erase(std::remove_if(tracks_.begin(),tracks_.end(),[](const Track& track){
      return track.source.at("extension")==prepId && track.spec.at("id")!="scene.summary";
    }),tracks_.end());
  }
  ~WatchClock() { Cancel(); }
  WatchClock(const WatchClock&)=delete;
  WatchClock& operator=(const WatchClock&)=delete;
  void Cancel(bool seek=false) {
    if (pending_) { pending_->cancelled=true; pending_.reset(); next_=0; }
    shown_.clear();
    if (seek) { awaitingSeek_=true; next_=0; history_.clear(); }
  }
  template<class Start>
  std::string Tick(int64_t ms,Start start,int64_t duration=0) {
    // MF can report a new clock position before the seek notification.
    // Discard even a completed reply and any visible/history text from
    // later in the clip before checking generation or cooldown.
    if (ms<0 || ms>86400000) { Cancel(true); return {}; }
    Json tick{{"ms",ms},{"last",lastMs_},{"next",next_},{"duration",std::max<int64_t>(0,duration)},
              {"requested",pending_ ? pending_->at : -1}};
    auto clock = local::HostCore("watchClock",tick);
    if (clock.at("reset")==true) Cancel(true);
    lastMs_=ms;
    if (awaitingSeek_) { earliest_=ms; awaitingSeek_=false; }
    if (ms>=hide_) shown_.clear();
    if (pending_) {
      if (!pending_->finished) {
        if (clock.at("fresh")!=true) Cancel();
        return shown_;
      }
      auto turn=std::move(pending_);
      if (!turn->cancelled && clock.at("fresh")==true) {
        bool current=false;
        try { current=turn->Current(); } catch (...) {}
        if (!current || turn->failed) {
          failed_=true;
          hide_=ms+5000;
          shown_="陪看模型连接失败，视频继续播放";
          return shown_;
        }
        if (turn->answer.empty()) return shown_;
        shown_=turn->answer;
        hide_=ms+5000;
        tick["history"]=history_;
        tick["reply"]=shown_;
        history_=local::HostCore("watchClock",tick).at("history").get<std::vector<std::string>>();
      }
    }
    if (failed_ || clock.at("due")!=true) return shown_;
    auto dialogue=Recent("dialogue",ms,true);
    auto narration=Recent("narration",ms,false);
    auto analysis=Query(tracks_,std::max(earliest_,ms-7999),ms+1,12,true);
    if (dialogue.empty() && narration.empty() && analysis.empty()) return shown_;
    next_=clock.at("next").get<int64_t>();
    std::string history;
    for (const auto& line:history_) {
      if (!history.empty()) history+='\n';
      history+=line;
    }
    auto input=Json{{"mode","watch"},{"kind","auto"},
        {"state",{{"positionMs",ms},{"analysis",std::move(analysis)}}},{"history",std::move(history)},
        {"evidence",{{"dialogue",std::move(dialogue)},{"narration",std::move(narration)}}}};
    pending_=start(ms,std::move(input));
    return shown_;
  }
};
}  // namespace phub::video
