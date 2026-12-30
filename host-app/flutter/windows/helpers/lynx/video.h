#pragma once

#include <mfapi.h>
#include <algorithm>
#include <cmath>
#include <map>

#ifdef PHUB_MEDIA_PREVIEW
#include "downloads.h"
#include "../../../../plugins/phub_media/windows/authorized.h"
#endif
#include "lynx_native_view.h"
#include "../media/registration.h"
#include "../media/quality.h"
#include "../media/hls_source.h"
#include "../media/quality_license.h"

namespace phub::lynx_host {
struct Media {
#ifdef PHUB_MEDIA_PREVIEW
  video::Downloads downloads;
  video::AuthorizedPlayer authorized;
#endif
  HWND hwnd = nullptr;
  std::map<std::string, media::Handler> methods;
  media::VideoFactory make;
  std::shared_ptr<media::Bridge> bridge;
  bool started = false;
  void Bind(HWND parent, std::string manifest = "{}", media::Approved grant = media::Approved()) {
    hwnd = parent;
    // Only the native owner supplies verified declarations and window consent.
    bridge = media::Register({
      [this](const auto& key, auto fn) { methods.emplace(key, std::move(fn)); },
      [this](const auto& key, auto fn) {
        if (key == "media-sources") make = std::move(fn);
      },
    }, manifest, std::move(grant));
  }
  bool Start() {
    if (!started) started = SUCCEEDED(MFStartup(MF_VERSION));
    return started;
  }
  void Shutdown() {
    if (started) MFShutdown();
    started = false;
  }
};

// MFPlay uses the creating STA's message queue (MFP_OPTION_NONE). All
// element callbacks and destruction therefore stay on the window thread.
class Video final : public lynx::pub::LynxNativeView {
  using Value = lynx::pub::LynxValue;
  Media& context_;
  RECT bounds_{};
  bool ready_=false, wanted_=false, seeking_=false, failed_=false, painted_=false;
  int64_t resume_=0, lastPosition_=-1;
  float playbackRate_=1;
  std::string playback_, previousMp4_;
  void Forget(bool keepIdentity=false) {
    if (!keepIdentity) playback_.clear();
    previousMp4_.clear();
    cursor_={};
    resume_=0;
    playbackRate_=1;
    wanted_=seeking_=painted_=false;
  }
  bool attached_ = false, muted_ = false;
  std::string src_, sources_, tracks_;
  // A full Lynx props snapshot can accompany a danmaku-only update. Compare
  // the declared source, not the temporary source chosen by the quality menu.
  media::QualitySource declared_;
  media::ClearKeyBinding license_;
  media::QualityLicense levels_;
  media::Danmaku::Batch danmaku_;
  media::PlaybackCycle cycle_;
  std::unique_ptr<media::Player> player_;

#ifdef PHUB_MEDIA_PREVIEW
  uint64_t candidate_ = 0;
  std::string sourceId_;
  void Offer() {
    if (license_.Protected() || hls_) return;
    using Op=video::PlaybackOp;
    auto tracks=context_.bridge->OpenTracks(src_,Sources(),tracks_);
    auto current=std::move(tracks.current);
    candidate_=context_.downloads.Offer(std::move(tracks));
    uint64_t random[2]{};
    if (BCryptGenRandom(nullptr,reinterpret_cast<BYTE*>(random),sizeof(random),
                        BCRYPT_USE_SYSTEM_PREFERRED_RNG)!=0) return;
    sourceId_=video::Key(random[0])+video::Key(random[1]);
    context_.authorized.Offer(sourceId_,[this,current=std::move(current)]{
      media::Require(attached_ && player_ && ready_ && !failed_);
      current();
    },[this](video::Session& session) {
      session.playing=player_->Playing();
      try { session.duration=player_->Duration(); } catch (...) { session.duration=0; }
      try { session.position=player_->Position(); } catch (...) {}
    },[this](Op op,double value){
      if (op==Op::play || op==Op::pause) {
        wanted_=op==Op::play;
        if (wanted_) player_->Play();
        else player_->Pause();
      } else if (op==Op::seek) player_->Seek(static_cast<int64_t>(value));
      else if (op==Op::volume) player_->Volume(static_cast<float>(value));
      else if (op==Op::speed) {
        player_->Speed(static_cast<float>(value));
        playbackRate_=static_cast<float>(value);
      }
    });
  }
#endif
  void Withdraw() {
#ifdef PHUB_MEDIA_PREVIEW
    context_.authorized.Withdraw(sourceId_);
    sourceId_.clear();
    context_.downloads.Remove(candidate_);
    candidate_ = 0;
#endif
  }
  using Reply = std::function<void(int,Value&&)>;
  bool hls_=false, hlsHint_=false;
  uint64_t estimate_=0, nextAdaptation_=0;
  std::shared_ptr<hls::Stream> stream_;
  hls::Cursor cursor_;
  media::QualityMenu menu_;
  void HLSMenu() {
    const auto& heights=stream_->Heights();
    if (heights.empty()) { menu_={}; return; }
    menu_.options={{"auto","自动"}};
    for (int height:heights) {
      auto id=std::to_string(height);
      menu_.options.emplace_back(id,id+"P");
    }
    if (!menu_.Contains(menu_.current)) menu_.current="auto";
    DisplayMenu();
  }
  media::QualityRequest quality_;
  media::QualitySource fallback_;
  Reply pending_;
  std::string menuRaw_;
  bool controls_=true, fullscreen_=false;
  static void Finish(Reply done,const std::string& error={},const std::string& data="{}") {
    if (!done) return;
    Value result(Value::kCreateAsMapTag);
    result.SetProperty("success",Value(error.empty()));
    if (error.empty()) result.SetProperty("data",Value(data));
    else result.SetProperty("errorCode",Value(error));
    done(error.empty() ? kSuccess : kInvalidStateError,std::move(result));
  }
  void QualityEvent(const char* name,const std::string& id,const std::string& token={},const std::string& code={}) {
    Value detail(Value::kCreateAsMapTag);
    detail.SetProperty("id",Value(id));
    if (!token.empty()) detail.SetProperty("token",Value(token));
    if (!code.empty()) detail.SetProperty("code",Value(code));
    TriggerEvent(name,std::move(detail));
  }
  void DisplayMenu() {
    if (player_) player_->SetQualityMenu(controls_ && painted_ && (hls_ || !playback_.empty()) ? menu_ : media::QualityMenu{},
      [this](std::string id){ Select(id,{}); });
  }
  void CompleteQuality(const std::string& error) {
    if (quality_.target.empty()) return;
    const auto id=quality_.target;
    const bool adapting=estimate_!=0;
    estimate_=0;
    if (player_) player_->QualityDeadline(false);
    quality_.Cancel();
    auto done=std::move(pending_);
    pending_={};
    if (error.empty()) {
      if (menu_.Contains(id)) menu_.current=id;
      if (!adapting) QualityEvent("qualitychange",id);
    } else if (!adapting && error!="cancelled") QualityEvent("qualityerror",id,{},error);
    Finish(std::move(done),error);
  }
  void CancelQuality() {
    CompleteQuality("cancelled");
    if (!fallback_.src.empty()) {
      levels_.Rollback();
      src_=std::move(fallback_.src);
      sources_=std::move(fallback_.sources);
      tracks_=std::move(fallback_.tracks);
      fallback_={};
      Withdraw();
      player_.reset();
    }
  }
  void Select(const std::string& id,Reply done,uint64_t estimate=0) {
    if (quality_.Preparing()) return Finish(std::move(done),"busy");
    if (!player_ || failed_ || !painted_ || seeking_ || (!hls_ && playback_.empty()) || !menu_.Contains(id))
      return Finish(std::move(done),"invalid_value");
    CancelQuality();
    if (!estimate && id==menu_.current) return Finish(std::move(done));
    pending_=std::move(done);
    try {
      auto token=quality_.Begin(id);
      if (hls_) {
        context_.bridge->CheckHLS(src_);
        resume_=player_->Position();
        cursor_=stream_->Position(resume_>0 ? uint64_t(resume_) : 0);
        muted_=player_->Muted();
        fullscreen_=player_->Fullscreen();
        estimate_=estimate;
        nextAdaptation_=GetTickCount64()+12000;
        quality_.Take(token);
        fallback_={src_,{},{}};
        player_.reset();
        Open();
        return;
      }
      player_->QualityDeadline(true);
      QualityEvent("qualityrequest",id,token);
    } catch (...) {
      if (quality_.target.empty()) Finish(std::move(pending_),"video_error");
      else CompleteQuality("video_error");
    }
  }
  void Failure(const std::string& reason) {
    const auto code=media::QualityError(reason);
    const bool replacing=!fallback_.src.empty();
    CompleteQuality(code);
    if (!replacing) return;
    CancelQuality();
    if (code=="session_revoked" || code=="closed" || code=="background" ||
        code=="not_declared" || code=="consent_required") return Error();
    Open(); // the factory validates the original source again, including both split tracks
  }
  void Replace(const nlohmann::json& request) {
    try {
      auto next=media::QualitySource::Resolve(request);
      auto approval=media::QualityLicense::Resolve(request,license_.Protected());
      // Keep the good player alive until all replacement grants are checked.
      if (approval) {
        context_.bridge->OpenSingle(next.src);
        next.sources.clear();
      } else context_.bridge->OpenTracks(next.src,next.sources,next.tracks);
      resume_=player_->Position();
      muted_=player_->Muted();
      fullscreen_=player_->Fullscreen();
      levels_.Begin(std::move(approval));
      fallback_={std::move(src_),std::move(sources_),std::move(tracks_)};
      src_=std::move(next.src);
      sources_=std::move(next.sources);
      tracks_=std::move(next.tracks);
      previousMp4_.clear();
      Withdraw();
      player_.reset();
      Open();
    } catch (const media::Denied& denial) { Failure(denial.code); }
      catch (...) { Failure("invalid_value"); }
  }
  void QualityCommand(const Value& args,Reply reply) {
    try {
      auto raw=args.GetProperty("request").StdString();
      media::Require(raw.size()<=80000);
      auto command=nlohmann::json::parse(raw);
      auto action=command.at("action").get<std::string>();
      if (action=="list") return Finish(std::move(reply),{},!hls_ && playback_.empty() ? media::QualityMenu{}.List() : menu_.List());
      if (action=="select") {
        auto id=command.at("id").get<std::string>();
        return Select(id,std::move(reply));
      }
      media::Require(action=="resolve" || action=="reject");
      if (!quality_.Take(command.at("token").get<std::string>())) return Finish(std::move(reply),"cancelled");
      if (action=="resolve") Replace(command);
      else Failure(command["code"].is_string() ? command["code"].get<std::string>() : "video_error");
      Finish(std::move(reply));
    } catch (...) { Finish(std::move(reply),"invalid_value"); }
  }
  void Error() {
    if (quality_.Preparing()) return Failure("video_error");
    if (license_.Protected()) {
      CancelQuality();
      levels_.Clear(); license_.Stop();
      player_.reset();
      ready_=false;
    }
    CompleteQuality("cancelled");
    if (failed_) return;
    failed_=true;
    Withdraw();
    Value detail(Value::kCreateAsMapTag);
    detail.SetProperty("code", Value("video_error"));
    TriggerEvent("error", std::move(detail));
  }
  std::string Sources() const {
    if (!sources_.empty() || !tracks_.empty()) return sources_;
    return nlohmann::json::array({{{"src",src_}}}).dump();
  }
  void Open() {
    if (!attached_ || player_ || IsRectEmpty(&bounds_) || src_.empty()) return;
    try {
      if (!context_.Start()) return Error();
      lastPosition_=-1;
      cycle_={};
      ready_=seeking_=failed_=painted_=false;
      auto notify=[this](const char* event) {
        if (failed_ || !player_) return;
        if (!std::strcmp(event,"play")) cycle_.Play();
        if (!std::strcmp(event,"ended")) {
          if (quality_.Preparing()) return player_->PostError();
          // ENDLIST can arrive after the last window has already played.
          if (hls_ && stream_->Finished()) {
            if (!cursor_.follow || cycle_.ended) return;
            cycle_.ended=true;
          } else {
            if (!cycle_.End()) return;
            if (hls_ && stream_->Next().follow) {
              cursor_=stream_->Next();
              muted_=player_->Muted();
              fullscreen_=player_->Fullscreen();
              resume_=0;
              player_.reset();
              return Open();
            }
          }
        } else if (cycle_.ended && (!std::strcmp(event,"pause") || !std::strcmp(event,"timeupdate"))) return;
        player_->DanmakuEvent(event);
#ifdef PHUB_MEDIA_PREVIEW
        context_.authorized.Event(sourceId_,event);
#endif
        // Internal notifications only. Preserve the existing Lynx event set.
        if (!std::strcmp(event,"seeking") || !std::strcmp(event,"pausing") ||
            !std::strcmp(event,"buffering") || !std::strcmp(event,"buffered")) return;
        if (!std::strcmp(event,"qualitytimeout")) return Failure("timeout");
        if (std::strcmp(event,"timeupdate")==0) {
          if (!player_ || seeking_) return;
          if (!painted_ && wanted_) {
            // Replaying a stopped item reuses an existing EVR surface.
            painted_=true;
            DisplayMenu();
          }
          if (!painted_) return;
          try {
            const auto current=player_->Position();
            if (current==lastPosition_) return;
            const auto duration=player_->Duration();
            lastPosition_=current;
            if (hls_ && quality_.target.empty() && wanted_ && menu_.current=="auto" &&
                current+4000<duration && GetTickCount64()>=nextAdaptation_) {
              auto estimate=stream_->TakeEstimate();
              if (estimate) return Select("auto",{},estimate);
            }
            Value detail(Value::kCreateAsMapTag);
            detail.SetProperty("current",Value(current/1000.0));
            detail.SetProperty("duration",Value(duration/1000.0));
            TriggerEvent("timeupdate",std::move(detail));
          } catch (...) { /* A live stream may have no finite duration. */ }
          return;
        }
        if (std::strcmp(event,"error")==0) return Error();
        if (std::strcmp(event,"ended")==0) {
          const auto id=playback_;
          CancelQuality();
          Forget(true);
          DisplayMenu();
          Value detail(Value::kCreateAsMapTag);
          if (!id.empty()) detail.SetProperty("playbackId",Value(id));
          TriggerEvent("ended",std::move(detail));
          return;
        }
        if (std::strcmp(event,"play")==0) wanted_=true;
        if (std::strcmp(event,"pause")==0 && !seeking_) wanted_=false;
        if (std::strcmp(event,"firstframe")==0) {
          painted_=true;
          if (quality_.Preparing() && !seeking_) {
            levels_.Commit();
            fallback_={};
            CompleteQuality({});
          }
          DisplayMenu();
        }
        if (std::strcmp(event,"seeked")==0 && seeking_) {
          seeking_=false;
          if (wanted_) {
            try { player_->Play(); } catch (...) { return player_->PostError(); }
          }
        }
        // Media Foundation "loaded" is metadata readiness, not a first frame.
        if (std::strcmp(event, "loaded") == 0) {
          ready_ = true;
          if (hls_) {
            if (!cursor_.url.empty()) resume_=int64_t(stream_->Resume());
            HLSMenu();
            if (quality_.Preparing() && !menu_.Contains(quality_.target)) return player_->PostError();
          }
#ifdef PHUB_MEDIA_PREVIEW
          try { Offer(); }
          catch (...) { Withdraw(); }
#endif
          try {
            if (playbackRate_!=1) player_->Speed(playbackRate_);
            seeking_=resume_>0 || (quality_.Preparing() && !wanted_);
            if (seeking_) player_->Seek(resume_);
            else if (wanted_) player_->Play();
          } catch (...) { return player_->PostError(); }
        }
        TriggerEvent(event, Value(Value::kCreateAsMapTag));
      };
      if (hls_) {
        media::Require(!license_.Protected() && tracks_.empty() && sources_.empty() && menuRaw_.empty());
        auto id=quality_.Preparing() ? quality_.target : menu_.current;
        auto input=media::HLSSource::Start(context_.bridge,src_,id.empty() ? "auto" : id,estimate_,cursor_);
        stream_=std::move(input.stream);
        player_=std::make_unique<media::Player>(context_.hwnd,bounds_,std::move(input.fetch),std::move(notify),
                                                media::Fetch{},false,std::move(input.ready),std::move(input.tracks));
        if (muted_) player_->Mute(true);
      } else {
        player_=context_.make(context_.hwnd,bounds_,src_,license_.Protected() ? "" : Sources(),
                              tracks_,levels_.Current(license_),muted_,std::move(notify));
      }
      player_->SetDanmaku(danmaku_);
      if (fullscreen_) player_->Fullscreen(true);
      if (quality_.Preparing()) player_->QualityDeadline(true);
    } catch (const media::Denied& denial) {
      if (quality_.Preparing()) Failure(denial.code);
      else Error();
    } catch (...) { Error(); }
  }
 public:
  explicit Video(void* opaque) : context_(*static_cast<Media*>(opaque)) {}
  ~Video() override { Withdraw(); }
  bool OnCreate() override {
    return GetWindowThreadProcessId(context_.hwnd, nullptr) == GetCurrentThreadId();
  }
  void OnAttach() override { attached_ = true; Open(); }
  void OnDetach() override {
    attached_=false;
    stream_.reset();
    CancelQuality();
    Withdraw();
    Forget(true);
    levels_.Clear(); license_.Stop();
    player_.reset();
  }
  void OnDestroy() override { OnDetach(); }
  void OnLayoutChanged(float x, float y, float width, float height, float) override {
    if (!(std::abs(x) < 65536 && std::abs(y) < 65536 && width > 0 && width < 65536 &&
          height > 0 && height < 65536)) {
      bounds_ = {};
      CancelQuality(); Withdraw(); player_.reset();
      return;
    }
    bounds_ = {std::lround(x), std::lround(y), std::lround(x + width), std::lround(y + height)};
    try {
      if (player_) player_->SetBounds(bounds_);
      else Open();
    } catch (...) { player_.reset(); Error(); }
  }
  void OnPropertiesChanged(const Value& props, const Value&) override {
    try {
      std::shared_ptr<media::PlaybackKeys> keys;
      if (props.HasProperty("cenc-kid") || props.HasProperty("cenc-key")) {
        keys=std::make_shared<media::PlaybackKeys>();
        if (props.HasProperty("cenc-kid") && props.HasProperty("cenc-key")) {
          auto kid=props.GetProperty("cenc-kid"),key=props.GetProperty("cenc-key");
          if (kid.Type()==lynx_value_string && key.Type()==lynx_value_string) {
            keys->kid=kid.StdString();
            keys->key=key.StdString();
          }
        }
      }
      const auto raw=props.HasProperty("quality-menu") ? props.GetProperty("quality-menu").StdString() : menuRaw_;
      const bool menu=raw!=menuRaw_;
      if (menu) menuRaw_=raw.size()<=16384 ? raw : "";
      if (props.HasProperty("controls")) controls_=props.GetProperty("controls").Bool();
      if (props.HasProperty("muted")) muted_ = props.GetProperty("muted").Bool();
      const bool sources=props.HasProperty("media-sources"), tracks=props.HasProperty("media-tracks");
      const bool update=props.HasProperty("danmaku");
      auto id=props.HasProperty("playback-id") ? props.GetProperty("playback-id").StdString() : playback_;
      auto src=props.HasProperty("src") ? props.GetProperty("src").StdString() : declared_.src;
      auto list=sources ? props.GetProperty("media-sources").StdString() : tracks ? std::string{} : declared_.sources;
      auto pair=tracks ? props.GetProperty("media-tracks").StdString() : sources ? std::string{} : declared_.tracks;
      if (id.size()>128 || id.find_first_not_of(' ')==id.npos ||
          std::any_of(id.begin(),id.end(),[](unsigned char ch){return ch<32 || ch==127;})) id.clear();
      const bool bare=!src.empty() && !sources && !tracks && list.empty() && pair.empty() &&
                      (raw.empty() || (!id.empty() && !media::QualityMenu::Parse(raw).options.empty()));
      const bool keyChanged=license_.Update(src,bare,std::move(keys));
      if (props.HasProperty("media-type")) hlsHint_=props.GetProperty("media-type").StdString()=="hls";
      const bool hls=hlsHint_ || phub::hls::Manifest(src);
      const bool changed=hls!=hls_ || keyChanged || id!=playback_ || src!=declared_.src ||
                         list!=declared_.sources || pair!=declared_.tracks;
      if (update) {
        try { danmaku_=media::Danmaku::Parse(props.GetProperty("danmaku").StdString()); }
        catch (...) { danmaku_.clear(); }
      } else if (changed && (id.empty() || id!=playback_)) danmaku_.clear();
      if (changed || (failed_ && !update && props.HasProperty("src"))) {
        declared_={src,list,pair};
        fullscreen_=player_ && player_->Fullscreen() && (cycle_.ended || (!id.empty() && id==playback_));
        CancelQuality();
        levels_.Clear();
        stream_.reset();
        cursor_={};
        estimate_=0;
        hls_=hls;
        nextAdaptation_=0;
        menu_=hls_ ? media::QualityMenu{} : media::QualityMenu::Parse(menuRaw_);
        // A retry after a failed quality change may only restore the
        // original, freshly authorized single-file source on this element.
        const bool restore=failed_ && !previousMp4_.empty() && previousMp4_==src && pair.empty();
        if (id.empty() || id!=playback_ || (failed_ && !restore)) Forget();
        else if (player_ && ready_ && !seeking_ && !failed_ && painted_) {
          try { resume_=player_->Position(); } catch (...) { resume_=0; }
          if (tracks_.empty() && !pair.empty()) previousMp4_=src_;
        }
        if (pair.empty()) previousMp4_.clear();
        Withdraw();
        player_.reset();
        playback_=std::move(id);
        src_=std::move(src);
        sources_=std::move(list);
        tracks_=std::move(pair);
        Open();
      } else {
        if (menu && !hls_) {
          if (!quality_.Preparing()) CancelQuality();
          auto next=media::QualityMenu::Parse(menuRaw_);
          if (next.Contains(menu_.current)) next.current=menu_.current;
          menu_=std::move(next);
        }
        if (player_ && update) player_->SetDanmaku(danmaku_);
        if (menu || props.HasProperty("controls")) DisplayMenu();
        if (player_ && props.HasProperty("muted")) player_->Mute(muted_);
      }
    } catch (...) { player_.reset(); Error(); }
  }
  void OnMethodInvoked(const char* method, const Value& args,
                       std::function<void(int, Value&&)> reply) override {
    if (!std::strcmp(method,"quality")) return QualityCommand(args,std::move(reply));
    int status = kSuccess;
    try {
      if (license_.Protected() && !std::strcmp(method,"stop")) {
        // A stop may arrive before layout has created the native player.
        CancelQuality();
        Forget(true);
        levels_.Clear(); license_.Stop();
        Withdraw();
        player_.reset();
        ready_=false;
      } else if (!player_ || failed_) status = kInvalidStateError;
      else if (!std::strcmp(method, "play")) {
        wanted_=true;
        if (ready_ && !seeking_) player_->Play();
      } else if (!std::strcmp(method, "pause")) {
        wanted_=false;
        if (ready_ && !seeking_) player_->Pause();
      } else if (!std::strcmp(method, "stop")) {
        CancelQuality();
        Forget(true);
        DisplayMenu();
        if (!player_) Open();
        else if (ready_) {
          cycle_={};
          player_->Stop();
          player_->DanmakuEvent("stop");
#ifdef PHUB_MEDIA_PREVIEW
          context_.authorized.Event(sourceId_,"stop");
#endif
        }
      }
      else if (!std::strcmp(method, "requestFullscreen")) player_->Fullscreen(true);
      else if (!std::strcmp(method, "exitFullscreen")) player_->Fullscreen(false);
      else if (!std::strcmp(method, "seek")) {
        double seconds = args.GetProperty("position").Double();
        if (!(seconds >= 0 && seconds <= 9e11)) status = kInvalidParameter;
        else player_->Seek(std::llround(seconds * 1000));
      } else status = kMethodNotFound;
    } catch (...) { status = kInvalidStateError; }
    Value result(Value::kCreateAsMapTag);
    result.SetProperty("success", Value(status == kSuccess));
    reply(status, std::move(result));
  }
};
}  // namespace phub::lynx_host
