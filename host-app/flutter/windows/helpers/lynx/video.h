#pragma once

#include <mfapi.h>
#include <algorithm>
#include <cmath>
#include <map>

#ifdef PHUB_MEDIA_PREVIEW
#include "downloads.h"
#endif
#include "lynx_native_view.h"
#include "../media/registration.h"
#include "../media/quality.h"

namespace phub::lynx_host {
struct Media {
#ifdef PHUB_MEDIA_PREVIEW
  video::Downloads downloads;
#endif
  HWND hwnd = nullptr;
  std::map<std::string, media::Handler> methods;
  media::VideoFactory make;
  std::shared_ptr<media::Bridge> bridge;
  bool started = false;
  void Bind(HWND parent, std::string manifest = "{}", media::Approved grant = media::Approved()) {
    hwnd = parent;
    // The two offline packages have no network entitlement. Never accept a
    // manifest, identity, or consent flag from JS or the command line.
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
  std::string playback_, previousMp4_;
  void Forget(bool keepIdentity=false) {
    if (!keepIdentity) playback_.clear();
    previousMp4_.clear();
    resume_=0;
    wanted_=seeking_=painted_=false;
  }
  bool attached_ = false, muted_ = false;
  std::string src_, sources_, tracks_;
  std::unique_ptr<media::Player> player_;

#ifdef PHUB_MEDIA_PREVIEW
  uint64_t candidate_ = 0;
#endif
  void Withdraw() {
#ifdef PHUB_MEDIA_PREVIEW
    context_.downloads.Remove(candidate_);
    candidate_ = 0;
#endif
  }
  using Reply = std::function<void(int,Value&&)>;
  media::QualityMenu menu_;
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
    if (player_) player_->SetQualityMenu(controls_ && painted_ && !playback_.empty() ? menu_ : media::QualityMenu{},
      [this](std::string id){ Select(id,{}); });
  }
  void CompleteQuality(const std::string& error) {
    if (quality_.target.empty()) return;
    const auto id=quality_.target;
    if (player_) player_->QualityDeadline(false);
    quality_.Cancel();
    auto done=std::move(pending_);
    pending_={};
    if (error.empty()) {
      if (menu_.Contains(id)) menu_.current=id;
      QualityEvent("qualitychange",id);
    } else if (error!="cancelled") QualityEvent("qualityerror",id,{},error);
    Finish(std::move(done),error);
  }
  void CancelQuality() {
    CompleteQuality("cancelled");
    if (!fallback_.src.empty()) {
      src_=std::move(fallback_.src);
      sources_=std::move(fallback_.sources);
      tracks_=std::move(fallback_.tracks);
      fallback_={};
      Withdraw();
      player_.reset();
    }
  }
  void Select(const std::string& id,Reply done) {
    if (quality_.Preparing()) return Finish(std::move(done),"busy");
    if (!player_ || failed_ || !painted_ || seeking_ || playback_.empty() || !menu_.Contains(id))
      return Finish(std::move(done),"invalid_value");
    CancelQuality();
    if (id==menu_.current) return Finish(std::move(done));
    pending_=std::move(done);
    try {
      auto token=quality_.Begin(id);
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
      // Keep the good player alive until all replacement grants are checked.
      context_.bridge->OpenTracks(next.src,next.sources,next.tracks);
      resume_=player_->Position();
      muted_=player_->Muted();
      fullscreen_=player_->Fullscreen();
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
      if (action=="list") return Finish(std::move(reply),{},playback_.empty() ? media::QualityMenu{}.List() : menu_.List());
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
      ready_=seeking_=failed_=painted_=false;
      player_ = context_.make(context_.hwnd, bounds_, src_, Sources(), tracks_, muted_, [this](const char* event) {
        if (failed_) return;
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
            Value detail(Value::kCreateAsMapTag);
            detail.SetProperty("current",Value(current/1000.0));
            detail.SetProperty("duration",Value(duration/1000.0));
            TriggerEvent("timeupdate",std::move(detail));
          } catch (...) { /* A live stream may have no finite duration. */ }
          return;
        }
        if (std::strcmp(event,"error")==0) return Error();
        if (std::strcmp(event,"ended")==0) {
          if (quality_.Preparing()) return player_->PostError();
          CancelQuality();
          Forget(true);
          DisplayMenu();
        }
        if (std::strcmp(event,"play")==0) wanted_=true;
        if (std::strcmp(event,"pause")==0 && !seeking_) wanted_=false;
        if (std::strcmp(event,"firstframe")==0) {
          painted_=true;
          if (quality_.Preparing() && !seeking_) {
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
#ifdef PHUB_MEDIA_PREVIEW
          try { candidate_ = context_.downloads.Offer(context_.bridge->OpenTracks(src_,Sources(),tracks_)); }
          catch (...) { Withdraw(); }
#endif
          try {
            seeking_=resume_>0 || (quality_.Preparing() && !wanted_);
            if (seeking_) player_->Seek(resume_);
            else if (wanted_) player_->Play();
          } catch (...) { return player_->PostError(); }
        }
        TriggerEvent(event, Value(Value::kCreateAsMapTag));
      });
      if (fullscreen_) player_->Fullscreen(true);
      if (quality_.Preparing()) player_->QualityDeadline(true);
    } catch (const media::Denied& denial) {
      if (quality_.Preparing()) Failure(denial.code);
      else Error();
    } catch (...) { Error(); }
  }
 public:
  explicit Video(void* opaque) : context_(*static_cast<Media*>(opaque)) {}
  bool OnCreate() override {
    return GetWindowThreadProcessId(context_.hwnd, nullptr) == GetCurrentThreadId();
  }
  void OnAttach() override { attached_ = true; Open(); }
  void OnDetach() override { attached_ = false; CancelQuality(); Withdraw(); Forget(true); player_.reset(); }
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
      const auto raw=props.HasProperty("quality-menu") ? props.GetProperty("quality-menu").StdString() : menuRaw_;
      const bool menu=raw!=menuRaw_;
      if (menu) menuRaw_=raw.size()<=16384 ? raw : "";
      if (props.HasProperty("controls")) controls_=props.GetProperty("controls").Bool();
      if (props.HasProperty("muted")) muted_ = props.GetProperty("muted").Bool();
      const bool sources=props.HasProperty("media-sources"), tracks=props.HasProperty("media-tracks");
      if (props.HasProperty("src") || sources || tracks || props.HasProperty("playback-id")) {
        CancelQuality();
        menu_=media::QualityMenu::Parse(menuRaw_);
        fullscreen_=false;
        auto id=props.HasProperty("playback-id") ? props.GetProperty("playback-id").StdString() : playback_;
        auto src=props.HasProperty("src") ? props.GetProperty("src").StdString() : src_;
        auto list=sources ? props.GetProperty("media-sources").StdString() : tracks ? std::string{} : sources_;
        auto pair=tracks ? props.GetProperty("media-tracks").StdString() : sources ? std::string{} : tracks_;
        if (id.size()>128 || id.find_first_not_of(' ')==id.npos ||
            std::any_of(id.begin(),id.end(),[](unsigned char ch){return ch<32 || ch==127;})) id.clear();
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
        if (menu) {
          if (!quality_.Preparing()) CancelQuality();
          auto next=media::QualityMenu::Parse(menuRaw_);
          if (next.Contains(menu_.current)) next.current=menu_.current;
          menu_=std::move(next);
        }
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
      if (!player_ || failed_) status = kInvalidStateError;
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
        else if (ready_) player_->Stop();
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
