#pragma once
#include <algorithm>
#include <cstdint>
#include <deque>
#include <string>
#include <utility>
#include <vector>
#include <nlohmann/json.hpp>

namespace phub::media {
// Timed, untrusted text only. JSON parsing has checked the UTF-8 sequences.
class Danmaku {
 public:
  using Cue=std::pair<int64_t,std::string>;
  using Batch=std::vector<Cue>;
  struct Line {
    Cue cue;
    int lane,width,x;
  };
  // Fixed mixer coordinates keep the same trajectory when entering fullscreen.
  static constexpr int width=960,height=150,lanes=5;
  static Batch Parse(const std::string& raw) {
    if (raw.empty() || raw.size()>32768) return {};
    const auto data=nlohmann::json::parse(raw,nullptr,false);
    if (!data.is_array() || data.size()>64) return {};
    Batch result;
    for (const auto& item:data) {
      if (!item.is_object() || !item.contains("atMs") || !item.at("atMs").is_number_integer() ||
          !item.contains("text") || !item.at("text").is_string()) return {};
      const auto at=item.at("atMs").get<int64_t>();
      const auto& text=item.at("text").get_ref<const std::string&>();
      if (at<0 || at>86400000 || (!result.empty() && result.back().first>at) || text.empty()) return {};
      int units=0;
      for (size_t i=0;i<text.size();++i) {
        unsigned char ch=text[i];
        if (ch<32 || ch==127 || (ch==0xc2 && static_cast<unsigned char>(text[i+1])<=0x9f)) return {};
        if ((ch&0xc0)!=0x80) units+=ch>=0xf0 ? 2 : 1;
      }
      if (units>100) return {};
      result.emplace_back(at,text);
    }
    return result;
  }
 private:
  Batch cues_;
  std::deque<Cue> recent_;
  std::vector<Line> active_;
  size_t next_=0;
  int64_t previous_=-1;
  bool running_=false,waiting_=false;
  static int X(int64_t elapsed) { return width-static_cast<int>(elapsed*width/6000); }
 public:
  void Set(Batch batch) {
    cues_=std::move(batch);
    next_=0;
    if (cues_.empty()) Seek();
  }
  void Seek() {
    active_.clear();
    recent_.clear();
    previous_=-1;
    next_=0;
  }
  void Event(const std::string& event) {
    if (event=="play") running_=true;
    if (event=="pause" || event=="pausing") running_=false;
    if (event=="buffering") waiting_=true;
    if (event=="buffered") waiting_=false;
    if (event=="seeking" || event=="ended" || event=="stop" || event=="error") {
      if (event!="seeking") running_=waiting_=false;
      Seek();
    }
  }
  bool Moving() const { return running_ && !waiting_ && (!active_.empty() || next_<cues_.size()); }
  bool Empty() const { return cues_.empty(); }
  const std::vector<Line>& Lines() const { return active_; }
  template<class Measure>
  bool Frame(int64_t now,Measure measure) {
    if (!Moving() || now<0 || now>86400000 || now==previous_) return false;
    if (now<previous_) Seek();
    previous_=now;
    const bool hadLines=!active_.empty();
    bool occupied[lanes]{};
    for (auto& line:active_) {
      line.x=X(now-line.cue.first);
      if (line.x+line.width+24>width) occupied[line.lane]=true;
    }
    active_.erase(std::remove_if(active_.begin(),active_.end(),[](const Line& line){
      return line.x+line.width<=0;
    }),active_.end());
    while (next_<cues_.size() && cues_[next_].first<=now) {
      const auto& cue=cues_[next_++];
      if (now-cue.first>1000 || std::find(recent_.begin(),recent_.end(),cue)!=recent_.end()) continue;
      recent_.push_back(cue);
      if (recent_.size()>128) recent_.pop_front();
      const int x=X(now-cue.first);
      for (int lane=0;lane<lanes && active_.size()<32;++lane) {
        if (occupied[lane] || std::any_of(active_.begin(),active_.end(),[&](const Line& line){
          return line.lane==lane && line.x+line.width+24>x;
        })) continue;
        const int span=measure(cue.second);
        if (span>0) {
          active_.push_back({cue,lane,span,x});
          occupied[lane]=true;
        }
        break;
      }
    }
    return hadLines || !active_.empty();
  }
};

// Only a playing item may naturally end. Ignore duplicate terminal callbacks
// and late time updates until the item is replayed or a new source is loaded.
struct PlaybackCycle {
  bool started=false,ended=false;
  void Play() { started=true; ended=false; }
  bool End() {
    if (!started || ended) return false;
    ended=true;
    return true;
  }
};
}  // namespace phub::media
