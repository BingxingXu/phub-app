#pragma once
#include "video_preparation.h"
#include <cstring>

namespace phub::video {
// The player supplies only recent evidence. A worker owns each Rig turn,
// so closing the window never waits for HTTP and no worker touches an HWND.
class VideoWatch {
  static std::string Limit(const std::string& text,size_t chars) {
    size_t i=0;
    for (;i<text.size();++i) {
      if ((static_cast<unsigned char>(text[i])&0xc0)==0x80) continue;
      if (!chars) break;
      --chars;
    }
    return text.substr(0,i);
  }
  struct Turn {
    std::string owner, revision, answer;
    int64_t at;
    bool failed=false;
    std::atomic<bool> cancelled{false}, finished{false};
    static ptrdiff_t Exchange(void* context,const uint8_t* data,size_t size,uint8_t* output,size_t capacity) {
      auto& turn=*static_cast<Turn*>(context);
      try {
        auto request=Json::parse(data,data+size);
        Require(!turn.cancelled && request.at("op")=="model");
        const auto& messages=request.at("body").at("messages");
        Require(messages.is_array() && !messages.empty());
        auto config=local::CustomModel::Load(turn.owner);
        Require(!turn.cancelled && !turn.revision.empty() && config.revision==turn.revision);
        auto response=config.Video(Json{{"messages",messages},{"stream",false},
                                        {"tools",Json::array()}}.dump(),turn.cancelled);
        Require(!turn.cancelled && response.size()<=capacity);
        std::memcpy(output,response.data(),response.size());
        return static_cast<ptrdiff_t>(response.size());
      } catch (...) { return -1; }
    }
    void Run(Json request, local::RigSearch& search) {
      try {
        request["webContext"]=search.Lookup(owner,"video",request.at("state").at("title").get<std::string>(),cancelled);
        Require(!cancelled);
        auto input=request.dump();
        std::vector<uint8_t> buffer(512*1024);
        auto size=phub_video_chunk(reinterpret_cast<const uint8_t*>(input.data()),input.size(),this,
                                   Exchange,buffer.data(),buffer.size());
        Require(!cancelled && size>0 && static_cast<size_t>(size)<=buffer.size());
        auto reply=Json::parse(buffer.begin(),buffer.begin()+size);
        auto text=reply.at("text").get<std::string>();
        Require(text.find('\0')==std::string::npos);
        if (reply.at("bullet").get<bool>()) answer=Limit(text,100);
      } catch (...) { failed=true; }
      finished=true;
    }
  };
  std::string owner_,revision_,persona_,shown_;
  Json notes_;
  std::vector<std::string> history_;
  std::shared_ptr<Turn> pending_;
  std::shared_ptr<local::RigSearch> search_=std::make_shared<local::RigSearch>();
  int64_t next_=0, hide_=0;
  bool failed_=false;

  Json Recent(const char* field,int64_t ms,bool dialogue) const {
    const auto& rows=notes_.at(field);
    auto end=std::upper_bound(rows.begin(),rows.end(),ms,
        [](int64_t time,const Json& row){ return time<row.at(0).get<int64_t>(); });
    auto it=end;
    for (int n=0;n<8 && it!=rows.begin();++n) --it;
    Json values=Json::array();
    for (;it!=end;++it) {
      auto until=it->at(1).get<int64_t>();
      if (until<=ms-8000 || (dialogue && until>ms)) continue;
      values.push_back(Json::array({it->at(0),until,Limit(it->at(2).get_ref<const std::string&>(),160)}));
    }
    return values;
  }
 public:
  VideoWatch(std::string owner,std::string revision,std::string persona,Json notes)
      :owner_(std::move(owner)),revision_(std::move(revision)),persona_(std::move(persona)),notes_(std::move(notes)) {}
  ~VideoWatch() { Cancel(); }
  void Cancel(bool seek=false) {
    if (pending_) pending_->cancelled=true;
    shown_.clear();
    if (seek) { next_=0; history_.clear(); }
  }
  std::string Tick(int64_t ms) {
    if (ms<0 || ms>86400000) return {};
    if (ms>=hide_) shown_.clear();
    if (pending_) {
      if (!pending_->finished) {
        if (ms<pending_->at || ms>pending_->at+12000) pending_->cancelled=true;
        return shown_;
      }
      auto turn=std::move(pending_);
      if (!turn->cancelled && ms>=turn->at && ms<=turn->at+12000) {
        if (turn->failed) {
          failed_=true;
          hide_=ms+5000;
          shown_="陪看模型连接失败，视频继续播放";
          return shown_;
        }
        if (turn->answer.empty()) return shown_;
        shown_=turn->answer;
        hide_=ms+5000;
        history_.push_back(shown_);
        if (history_.size()>4) history_.erase(history_.begin());
      }
    }
    if (failed_ || ms<next_) return shown_;
    auto dialogue=Recent("dialogue",ms,true);
    auto narration=Recent("narration",ms,false);
    if (dialogue.empty() && narration.empty()) return shown_;
    next_=ms+30000;
    std::string history;
    for (const auto& line:history_) {
      if (!history.empty()) history+='\n';
      history+=line;
    }
    const auto rawTitle=notes_.value("title",std::string{});
    auto title=TrackPages::DisplayText(rawTitle) ? Limit(rawTitle,160) : std::string{};
    auto input=Json{{"mode","watch"},{"kind","auto"},{"persona",persona_},
        {"state",{{"positionMs",ms},{"title",title}}},{"history",history},
        {"evidence",{{"dialogue",dialogue},{"narration",narration}}}};
    auto turn=std::make_shared<Turn>();
    turn->owner=owner_;
    turn->revision=revision_;
    turn->at=ms;
    std::thread([turn,search=search_,input=std::move(input)]() mutable {
      turn->Run(std::move(input),*search);
    }).detach();
    pending_=std::move(turn);
    return shown_;
  }
};
}  // namespace phub::video
