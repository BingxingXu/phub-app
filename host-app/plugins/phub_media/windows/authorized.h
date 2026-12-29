#pragma once
#include "playback_request.h"
#include "session.h"
#include <cmath>
#include <cstring>
#include <functional>
#include <memory>

namespace phub::video {
// Owned by the approved Lynx window. Only the element that most recently
// finished loading may register and only that element can withdraw its offer.
class AuthorizedPlayer {
  using Json=nlohmann::json;
  using Op=PlaybackOp;
  std::string source_;
  std::unique_ptr<Session> session_;
  std::function<void()> check_;
  std::function<void(Op,double)> command_;
  std::function<void(Session&)> sample_;
  uint64_t epoch_=0;
  bool pausing_=false,seeking_=false;
  std::string Handle(uint64_t epoch) const {
    auto text=source_+std::string(16,'0');
    for (int i=47;i>=32;--i,epoch>>=4) text[i]="0123456789abcdef"[epoch&15];
    return text;
  }
  static PlaybackReply Success(const Json& value) {
    auto data=value.dump();
    PlaybackReply out{};
    if (data.size()>sizeof(out.data)) return out;
    out.status=PlaybackStatus::success;
    out.size=static_cast<uint32_t>(data.size());
    std::memcpy(out.data,data.data(),data.size());
    return out;
  }
 public:
  void Offer(std::string source,std::function<void()> check,std::function<void(Session&)> sample,
             std::function<void(Op,double)> command) {
    Withdraw(source_);
    if (source.size()!=32 || source.find_first_not_of("0123456789abcdef")!=source.npos) return;
    check_=std::move(check);
    sample_=std::move(sample);
    command_=std::move(command);
    source_=std::move(source);
  }
  void Withdraw(const std::string& source) {
    if (source!=source_) return;
    source_.clear();
    session_.reset();
    sample_={};
    command_={};
    check_={};
    pausing_=seeking_=false;
  }
  void Event(const std::string& source,const std::string& event) {
    if (!session_ || source_!=source || session_->closed) return;
    auto& s=*session_;
    if (event=="seeking") {
      seeking_=true;
      s.Emit("buffering",true);
      return;
    }
    if (event=="pausing") {
      pausing_=true;
      s.Emit("paused",true);
      return;
    }
    if (event=="buffering") return s.Emit("buffering");
    const auto before=s.position;
    try { sample_(s); } catch (...) { /* Metadata can be unavailable mid-seek. */ }
    if (event=="timeupdate") {
      if (!seeking_ && before!=s.position) s.Emit("progress");
    } else if (event=="play") {
      pausing_=false;
      s.Emit("playing");
    } else if (event=="pause" || event=="stop") {
      s.Emit("paused",!pausing_);
      pausing_=false;
    } else if (event=="seeked") {
      s.Emit("seeked",!seeking_);
      seeking_=false;
    } else if (event=="ended") s.Emit("ended",true);
    else if (event=="buffered") s.Emit(s.playing ? "playing" : "ready");
  }
  PlaybackReply Dispatch(const PlaybackRequest& req) {
    PlaybackReply out{};
    if (source_.empty() || !req.epoch) return out;
    try { check_(); } catch (...) { Withdraw(source_); return out; }
    if (req.epoch!=epoch_) {
      session_.reset();
      epoch_=req.epoch;
    }
    const auto op=req.op;
    const auto handle=Handle(epoch_);
    if (op==Op::inspect) return Success({{"authorizedSourceId",handle}});
    if (handle.compare(0,handle.size(),req.source,sizeof(req.source))) return out;
    const std::string id(req.session,sizeof(req.session));
    if (op==Op::attach) {
      if (id.find_first_not_of("0123456789abcdef")!=id.npos) return out;
      auto next=std::make_unique<Session>(id);
      sample_(*next);
      next->Emit(next->playing ? "playing" : "paused");
      session_=std::move(next);
      pausing_=seeking_=false;
    } else {
      if (!session_ || !session_->Valid(id,req.generation,op==Op::events)) return out;
      if (op==Op::events && req.after>=0) return Success(session_->Read(req.after));
      if (op==Op::detach) {
        session_->Emit("closed",true);
        return Success(session_->Read());
      }
      const auto v=req.value;
      if (!(op==Op::play || op==Op::pause ||
            (op==Op::seek && v>=0 && v<=session_->duration && std::floor(v)==v) ||
            (op==Op::volume && v>=0 && v<=1) || (op==Op::speed && v>=0.25 && v<=4))) {
        out.status=PlaybackStatus::invalid;
        return out;
      }
      try { command_(op,v); }
      catch (...) { out.status=PlaybackStatus::failed; return out; }
    }
    if (!session_ || handle!=Handle(epoch_)) return out;
    return Success(session_->Read());
  }
};
}  // namespace phub::video
