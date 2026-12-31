#pragma once
#include "../packages.h"
#include "../business/storage.h"
#include "../business/account.h"
#include <deque>
#include <mutex>
#include <thread>
#include "pilot_decision.h"
#include "../business/game_work.h"
#ifdef PHUB_SESSION_RELEASE
#include "live_coach.h"
#else
#include "../../../native/lynx/GameFeedback.h"
#include <fstream>
#include <sapi.h>
#endif

namespace phub::lynx_host {
// Only pinned game helpers use this bridge. Window messages carry no
// addresses, handles, model paths, or JS-controlled command strings.
class Pilot {
  using Json = nlohmann::json;
#ifdef PHUB_SESSION_RELEASE
  packages::Template table_{};
#else
  packages::CompanionProfile profile_{};
#endif
  struct Frame { std::string text; const char* event; };
  struct Request {
    std::string op, value;
    napi_threadsafe_function callback;
    void Post(std::string text, const char* event = nullptr, bool retain = false) {
      if (!callback) return;
      auto frame = std::make_unique<Frame>(Frame{std::move(text),event});
      auto status = napi_call_threadsafe_function(callback, frame.get(), napi_tsfn_nonblocking);
      if (status == napi_ok) frame.release();
      if (retain && status == napi_ok) return;
      if (status != napi_closing) napi_release_threadsafe_function(callback, napi_tsfn_release);
      callback = nullptr;
    }
    void Reply(const Json& row) { Post(row.dump()); }
    void Fail(const char* code) {
      Reply({{"ok",false},{"error",{{"code",code},{"message","游戏陪玩未完成"}}}});
    }
  };
#ifdef PHUB_SESSION_RELEASE
  // Use the same page emitter that the signed Agent SDK subscribes to.
  // A missing or throwing display listener must not consume the final reply.
  static void Emit(napi_env env, napi_value global, const char* key, napi_value payload) {
    napi_value lynx{}, module{}, name{}, emitter{}, emit{}, event{};
    if (napi_get_named_property(env, global, "lynx", &lynx) == napi_ok &&
        napi_get_named_property(env, lynx, "getJSModule", &module) == napi_ok &&
        napi_create_string_utf8(env, "GlobalEventEmitter", NAPI_AUTO_LENGTH, &name) == napi_ok &&
        napi_call_function(env, lynx, module, 1, &name, &emitter) == napi_ok &&
        napi_get_named_property(env, emitter, "emit", &emit) == napi_ok &&
        napi_create_string_utf8(env, key, NAPI_AUTO_LENGTH, &event) == napi_ok) {
      napi_value args[]{event,payload};
      napi_call_function(env, emitter, emit, 2, args, nullptr);
    }
    bool pending = false;
    if (napi_is_exception_pending(env,&pending) == napi_ok && pending) {
      napi_value ignored{};
      napi_get_and_clear_last_exception(env,&ignored);
    }
  }
#endif
  static void Deliver(napi_env env, napi_value callback, void*, void* data) {
    std::unique_ptr<Frame> frame(static_cast<Frame*>(data));
    if (!env || !callback) return;
    napi_handle_scope scope{};
    if (napi_open_handle_scope(env, &scope) != napi_ok) return;
    napi_value receiver{}, arg{};
    if (napi_get_global(env, &receiver) == napi_ok &&
        napi_create_string_utf8(env, frame->text.data(), frame->text.size(), &arg) == napi_ok) {
#ifdef PHUB_SESSION_RELEASE
      if (frame->event) Emit(env, receiver, frame->event, arg);
#endif
      if (!frame->event) napi_call_function(env, receiver, callback, 1, &arg, nullptr);
    }
    napi_close_handle_scope(env, scope);
  }
  struct Work : local::GameWork {
    Request request;
    bool decision = false;
    explicit Work(Request request) : request(std::move(request)) {}
  };
  std::mutex lock_;
  std::deque<Request> inbox_;
  bool closed_ = false, asking_ = false;
  local::GamePolicy policy_;
  std::unique_ptr<Work> work_;
  std::shared_ptr<local::RigSearch> search_=std::make_shared<local::RigSearch>();
  std::string handle_;
  int left_ = 0;
  ULONGLONG expires_ = 0;
  unsigned generation_ = 0;

  static bool Active(HWND hwnd) {
    return IsWindowVisible(hwnd) && !IsIconic(hwnd) && GetForegroundWindow() == hwnd;
  }
#ifdef PHUB_SESSION_RELEASE
  GameSession game_session_;
  std::string owner_;
  std::unique_ptr<LiveCoach> coach_;
  ULONGLONG prepared_ = 0;
  Request events_{};
  bool visible_ = false, resume_ = false;
  ULONGLONG ready_ = 0;
  bool Event(const char* key, std::string text) {
    std::lock_guard<std::mutex> guard(lock_);
    if (closed_ || !events_.callback) return false;
    events_.Post(std::move(text),key,true);
    return events_.callback != nullptr;
  }
  void StopCoach() {
    prepared_ = 0;
    if (!coach_) return;
    const auto stream = coach_->stream;
    coach_.reset();
    Event("hostLiveEnded",stream);
  }
  void CoachCommand(HWND hwnd, Request& request) {
    const auto data = Json::parse(request.value);
    if (!data.is_object() || data.at("protocolVersion") != 1) return request.Fail("version_mismatch");
    const bool prepare = request.op == "prepareLiveCoach";
    const bool start = request.op == "startLiveCoach";
    if (prepare || start) {
      if (coach_ || work_) return request.Fail("busy");
      if (data.size() != (prepare ? 1u : 4u)) return request.Fail("invalid_value");
      if (owner_.empty() || !local::LoginConfigured()) return request.Fail("unauthorized");
      if (start) {
        game_session_.ValidateLive(data.at("handle").get<std::string>(),&data.at("expectedRevision"));
        CoachProtocol::Snapshot(data.at("snapshot"));
      }
      const auto approval = prepared_;
      prepared_ = 0;
      if (prepare || GetTickCount64() >= approval) {
        const auto epoch = generation_;
        asking_ = true;
        const int answer = MessageBoxW(hwnd,
          L"允许当前游戏使用麦克风并将语音和公开对局状态发送给 PHub 语音服务？"
          L"\n最多 2 分钟，切出窗口会停止。请使用耳机避免回声。",
          L"PHub · 实时语音陪玩",MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2);
        asking_ = false;
        if (!Active(hwnd) || epoch != generation_) return request.Fail("closed");
        if (answer != IDYES) return request.Fail("consent_required");
      }
      if (prepare) {
        prepared_ = GetTickCount64() + 30000;
        return request.Reply({{"ok",true},{"granted",true}});
      }
      game_session_.ValidateLive(data.at("handle").get<std::string>(),&data.at("expectedRevision"));
      coach_ = std::make_unique<LiveCoach>(owner_,table_.title,data);
      request.Reply({{"ok",true},{"stream",coach_->stream}});
      return;
    }
    if (!coach_ || data.at("handle") != coach_->handle || data.at("stream") != coach_->stream)
      return request.Fail("closed");
    if (request.op == "stopLiveCoach" && data.size() == 3) StopCoach();
    else if (request.op == "updateLiveCoach" && data.size() == 5) {
      game_session_.ValidateLive(coach_->handle);
      coach_->Update(data);
    } else return request.Fail("invalid_value");
    request.Reply({{"ok",true}});
  }
  void Process(HWND hwnd, Request& request, const std::string* result = nullptr) {
    if (!Active(hwnd) && request.op != "pause") return request.Fail("closed");
    if (request.op == "prepareLiveCoach" || request.op == "startLiveCoach" ||
        request.op == "updateLiveCoach" || request.op == "stopLiveCoach")
      return CoachCommand(hwnd,request);
    if (request.op == "pause" || request.op == "finish" || request.op == "abort" ||
        request.op == "resumeSession") StopCoach();
    if (work_) {
      if (!game_session_.Cancels(request.op, request.value)) return request.Fail("busy");
      work_->Cancel();
    }
    PilotDecision parsed;
    asking_ = true;
    Json reply;
    try {
      GameSession::Host host{
        [this,hwnd](const std::wstring& message) {
          const int answer = MessageBoxW(hwnd,message.c_str(),table_.caption,
                                         MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2);
          return Active(hwnd) && answer == IDYES;
        },
        [this,hwnd](const Json& actions) -> std::string {
          StopCoach();
          for (const auto& action : actions) {
            const auto message = L"你的密封选择\n" + local::Wide(action.at("label").get<std::string>()) +
              L"？\n选择“是”确认，“否”查看下一项，“取消”暂停本轮。";
            const int result = MessageBoxW(hwnd,message.c_str(),table_.caption,MB_YESNOCANCEL | MB_DEFBUTTON3);
            if (!Active(hwnd) || result != IDNO)
              return Active(hwnd) && result == IDYES ? action.at("id").get<std::string>() : std::string();
          }
          return {};
        },
        [this] { return local::SelectedWeight(local::LoadGuest(owner_).localModel) >= 0; },
        [&](const Json& progress) { request.Post(progress.dump(),"hostAgentProgress",true); }
      };
      if (request.op == "resumeSession" || request.op == "createSession") resume_ = false;
      reply = result ? game_session_.Complete(host, *result, parsed)
                     : game_session_.Invoke(host, request.op, request.value, parsed);
    } catch (...) { asking_ = false; throw; }
    asking_ = false;
    if (!reply.is_null()) return request.Reply(reply);
    Launch(hwnd,request,std::move(parsed));
  }
  void Start(HWND hwnd, Request& request, const std::string* result = nullptr) {
    try { Process(hwnd,request,result); }
    catch (local::Failure error) { request.Fail(error.code); }
    catch (...) { request.Fail("invalid_value"); }
  }
#else
  bool listening_ = false;
  local::GameGrant grant_;
  local::CompanionAccess access_;
  std::string owner_;
  ISpVoice* voice_ = nullptr;
  GameFeedback feedback_;

  void Silence() {
    if (voice_) voice_->Speak(nullptr,SPF_ASYNC | SPF_PURGEBEFORESPEAK,nullptr);
    if (work_ && work_->request.op == "event") work_->Cancel();
  }
  void Speak(const std::string& line) {
    if (!listening_ || line.empty() || !voice_) return;
    auto text = local::Wide(line);
    if (text.size()>80) {
      text.resize(80);
      if (text.back()>=0xd800 && text.back()<=0xdbff) text.pop_back();
    }
    if (SUCCEEDED(voice_->Speak(text.c_str(),SPF_ASYNC | SPF_PURGEBEFORESPEAK | SPF_IS_NOT_XML,nullptr)))
      feedback_.Remember(line);
  }
  static std::string DictionaryReply(const std::string& owner,const std::string& prompt,
                                     const GameFeedback& feedback) {
    const auto lex = local::LexiconSettings(owner,"read",false,{});
    if (!lex.enabled) return {};
    std::string dictionary;
    wchar_t exe[32768];
    DWORD count = GetModuleFileNameW(nullptr,exe,32768);
    if (count && count<32768) {
      auto path = std::filesystem::path(exe).parent_path() /
        L"data/flutter_assets/android/app/src/main/assets/companion.lex";
      std::ifstream input(path,std::ios::binary | std::ios::ate);
      const auto size = static_cast<std::streamoff>(input.tellg());
      if (size>0 && size<=2097152) {
        dictionary.resize(static_cast<size_t>(size));
        input.seekg(0);
        if (!input.read(dictionary.data(),size)) dictionary.clear();
      }
    }
    return feedback.Reply(PilotDecision::Headline(prompt),std::string(lex.csv.begin(),lex.csv.end()),dictionary);
  }
  void Start(HWND hwnd, Request& request) {
    const auto& op = request.op;
    if (op == "stop" || op == "invalidate" || op == "suspend" || op == "status" || op == "restore") {
      if (op == "invalidate" && listening_) Silence();
      else if (op != "status" && op != "restore") Revoke();
      return request.Reply({{"ok",true},{"active",listening_ && Active(hwnd)}});
    }
    if (op == "releaseSeat") {
      if (!handle_.empty() && request.value == handle_) Revoke();
      return request.Reply({{"ok",true}});
    }
    if (!Active(hwnd)) return request.Fail("background");
    if (op == "start" && listening_) {
      Revoke();
      return request.Reply({{"ok",true},{"active",false}});
    }
    if (listening_ || !handle_.empty() || work_) {
      if (!local::CompanionCurrent(access_)) {
        Revoke();
        return request.Fail("inactive");
      }
    } else access_=local::CompanionSettings(owner_);
    if (!access_.allowed) return request.Fail("inactive");
    if (op == "start") {
      if (work_) return request.Fail("busy");
      const auto generation = generation_;
      const auto grant = local::GameGrant::Companion(owner_,profile_.app.id);
      auto name = local::Wide(grant.name);
      for (auto& c : name) if (c < 32 || c == 127) c = L' ';
      const auto question = L"允许" + name + L"根据本局事件和已启用的陪玩词典用系统语音陪玩？" +
          grant.Disclosure() + L"切出窗口或再次点击陪玩可停止。";
      asking_ = true;
      int result = MessageBoxW(hwnd,question.c_str(),
                               profile_.app.caption,MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2);
      asking_ = false;
      if (generation != generation_ || !Active(hwnd) || !local::CompanionCurrent(access_)) return request.Fail("closed");
      if (result != IDYES) return request.Fail("consent_required");
      if (!voice_ && FAILED(CoCreateInstance(CLSID_SpVoice,nullptr,CLSCTX_INPROC_SERVER,IID_ISpVoice,
                                              reinterpret_cast<void**>(&voice_)))) return request.Fail("unavailable");
      handle_.clear();
      left_ = 0;
      grant_ = grant;
      listening_ = true;
      return request.Reply({{"ok",true},{"active",true}});
    }
    if (op == "event") {
      if (local::Wide(request.value).size()>1800) return request.Fail("invalid_event");
      std::string prompt = request.value;
      int64_t ttl = 20000;
      if (!prompt.empty() && prompt.front()=='{') {
        auto packet = Json::parse(prompt,nullptr,false);
        if (!packet.is_object() || packet.value("protocol","") != "game.feedback.v1" ||
            !packet.contains("ttlMs") || !packet.at("ttlMs").is_number_integer()) return request.Fail("invalid_event");
        prompt = packet.value("prompt","");
        ttl = packet.at("ttlMs").get<int64_t>();
      }
      if (ttl < 1000 || ttl > 30000 || prompt.find('\0') != std::string::npos || !PilotDecision::Text(prompt,1800))
        return request.Fail("invalid_event");
      if (!listening_) return request.Fail("inactive");
      Launch(hwnd,request,PilotDecision{prompt},ttl);
      return;
    }
    const bool seat = op == "seatAction", grant = op == "authorizeSeat";
    if (work_ || (!seat && !handle_.empty())) return request.Fail("busy");
    PilotDecision parsed;
    if (grant) {
      if (!*profile_.delegateSeat || request.value != profile_.delegateSeat) return request.Fail("invalid_value");
    } else if (seat || op == "act" || op == "play") {
      if (seat && (handle_.empty() || left_ <= 0)) return request.Fail("inactive");
      parsed = PilotDecision::Parse(op, request.value, handle_);
    } else return request.Fail("unavailable");
    if (local::SelectedWeight(local::LoadGuest(owner_).localModel) < 0) return request.Fail("model_missing");
    if (!seat) {
      const auto generation = generation_;
      asking_ = true;
      const auto question = std::wstring(L"允许小皮代操作") + profile_.delegateLabel + L"席位 3 分钟，最多 5 步？";
      const auto step = std::wstring(listening_ ? L"允许当前陪玩角色" : L"允许小皮") +
          (op == "act" ? L"使用本机模型选择一次操作？" : L"使用本机模型提供一次建议？");
      auto answer = MessageBoxW(hwnd, grant ? question.c_str() : step.c_str(),
          profile_.app.caption, MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2);
      asking_ = false;
      if (generation != generation_ || !Active(hwnd) || !local::CompanionCurrent(access_)) return request.Fail("closed");
      if (answer != IDYES) return request.Fail("consent_required");
    }
    if (grant) {
      handle_ = local::Scope();
      left_ = 5;
      expires_ = GetTickCount64() + 180000;
      return request.Reply({{"ok",true},{"handle",handle_},{"limit",left_}});
    }
    if (seat) --left_;
    Launch(hwnd,request,std::move(parsed));
  }
#endif
  void Launch(HWND hwnd,Request& request,PilotDecision parsed,int64_t ttl = 60000) {
    auto job = std::make_unique<Work>(request);
    job->decision = !parsed.actions.empty();
#ifdef PHUB_SESSION_RELEASE
    const local::CompanionAccess* access=nullptr;
#else
    const auto* access=&access_;
#endif
    const auto status = job->Begin(policy_,owner_,Active(hwnd),work_!=nullptr,job->decision,ttl,access);
    if (status != "accepted") return request.Fail(status.c_str());
    local::GameGrant grant;
    std::function<std::string()> dictionary;
#ifdef PHUB_SESSION_RELEASE
    const auto title = table_.title;
    if (!parsed.seatRole.empty()) {
      grant.role=std::move(parsed.seatRole);
      grant.appId=table_.id;
      grant.seat=parsed.context.at("seatId").get<std::string>();
      grant.seatVersion=std::move(parsed.seatVersion);
    }
#else
    const auto title = profile_.app.title;
    if (request.op == "act" || request.op == "play") {
      grant = grant_.LocalStep(listening_);
    } else if (request.op == "event") {
      grant = grant_;
      dictionary = [owner=owner_,prompt=parsed.prompt,feedback=feedback_] {
        return DictionaryReply(owner,prompt,feedback);
      };
    }
#endif
    Json input{{"task",job->decision ? "decision" : "companion"},{"event",std::move(parsed.prompt)},
               {"context",std::move(parsed.context)}};
    if (job->decision) input["actions"] = std::move(parsed.actions);
    job->Start(owner_,title,std::move(grant),std::move(input),search_,std::move(dictionary));
    if (request.op == "event") {
      request.Reply({{"ok",true},{"active",true}});
      job->request.callback = nullptr;
    }
    work_ = std::move(job);
    request.callback = nullptr;
  }

 public:
#ifdef PHUB_SESSION_RELEASE
  bool Attach(napi_env env, napi_value exports) {
    napi_value name{}, callback{};
    std::lock_guard<std::mutex> guard(lock_);
    if (closed_ || events_.callback) return false;
    return napi_get_named_property(env,exports,"agentSession",&callback) == napi_ok &&
      napi_create_string_utf8(env,"PHubEvents",NAPI_AUTO_LENGTH,&name) == napi_ok &&
      napi_create_threadsafe_function(env,callback,nullptr,name,32,1,nullptr,nullptr,
                                     nullptr,Deliver,&events_.callback) == napi_ok;
  }
  void Init(std::string owner, std::string selection, const packages::TableProfile& profile) {
    table_ = profile.app;
    resume_ = !selection.empty();
    owner_ = owner;
    game_session_.Init(std::move(owner),std::move(selection),table_.id,profile.release,profile.previous);
  }
#else
  void Init(std::string owner, const packages::CompanionProfile& profile) {
    owner_ = std::move(owner);
    profile_ = profile;
  }
#endif
  static constexpr UINT_PTR timer = 109;
  bool Submit(napi_env env, napi_value callback, std::string op, std::string value) {
    napi_value name{};
    Request request{std::move(op), std::move(value), nullptr};
    if (napi_create_string_utf8(env, "PHubAgent", NAPI_AUTO_LENGTH, &name) != napi_ok ||
        napi_create_threadsafe_function(env, callback, nullptr, name, 8, 1, nullptr, nullptr,
          nullptr, Deliver, &request.callback) != napi_ok) return false;
    std::lock_guard<std::mutex> guard(lock_);
    if (closed_) request.Fail("closed");
    else if (request.op == "stop" || request.op == "invalidate" || request.op == "suspend") {
      for (auto& pending : inbox_) pending.Fail("closed");
      inbox_.clear();
      inbox_.push_back(std::move(request));
    } else if (inbox_.size() >= 8) request.Fail("busy");
    else inbox_.push_back(std::move(request));
    return true;
  }
  void Revoke() {
#ifdef PHUB_SESSION_RELEASE
    StopCoach();
    game_session_.Revoke();
    if (visible_) Event("hostVisibility","hidden");
    visible_ = false;
#else
    Silence();
    listening_ = false;
    grant_ = {};
    feedback_.Reset();
    if (voice_) { voice_->Release(); voice_ = nullptr; }
#endif
    ++generation_;
    handle_.clear();
    left_ = 0;
    if (work_) work_->Cancel();
    std::deque<Request> discarded;
    { std::lock_guard<std::mutex> guard(lock_); discarded.swap(inbox_); }
    for (auto& item : discarded) item.Fail("closed");
  }
  void Tick(HWND hwnd) {
    if (asking_) return;
    const auto now = GetTickCount64();
#ifndef PHUB_SESSION_RELEASE
    if ((listening_ && !Active(hwnd)) ||
        ((listening_ || !handle_.empty() || (work_ && !work_->cancelled)) && !local::CompanionCurrent(access_)))
      Revoke();
#endif
    if (!handle_.empty() && (now >= expires_ || !Active(hwnd))) Revoke();
    // Resolve pending revocations before delivering a completed action.
    Request cancel{};
    {
      std::lock_guard<std::mutex> guard(lock_);
      auto it = std::find_if(inbox_.begin(), inbox_.end(), [&](const Request& item) {
#ifdef PHUB_SESSION_RELEASE
        return game_session_.Cancels(item.op, item.value) || item.op == "stopLiveCoach";
#else
        return item.op == "stop" || item.op == "invalidate" || item.op == "suspend" ||
            (item.op == "releaseSeat" && !handle_.empty() && item.value == handle_);
#endif
      });
      if (it != inbox_.end()) {
        cancel = std::move(*it);
        inbox_.erase(it);
      }
    }
    if (cancel.callback) Start(hwnd, cancel);
#ifdef PHUB_SESSION_RELEASE
    if (Active(hwnd)) {
      if (!visible_ && Event("hostVisibility","visible")) {
        visible_ = true;
        ready_ = GetTickCount64();
      }
      if (visible_ && resume_ && GetTickCount64() - ready_ >= 400) {
        resume_ = false;
        Event("hostAgentControl","resume");
      }
    } else if (visible_) Revoke();
    if (coach_) {
      if (!Active(hwnd)) Revoke();
      else try {
        auto caption = coach_->Tick(game_session_);
        if (!caption.empty() && !Event("hostLiveCaption",coach_->stream + "|" + caption)) StopCoach();
      } catch (...) { StopCoach(); }
    }
#endif
    if (work_) {
      if (!work_->done && (!Active(hwnd) || now >= work_->deadline)) work_->Cancel();
      if (work_->done) {
        auto job = std::move(work_);
        job->thread.join();
        bool active = Active(hwnd);
#ifndef PHUB_SESSION_RELEASE
        if (job->request.op == "event") active = active && listening_;
        if (job->request.op == "seatAction") active = active && !handle_.empty() && GetTickCount64() < expires_;
#endif
        if (!job->Finish(owner_,active) || !Active(hwnd)) job->request.Fail(GetTickCount64() >= job->deadline ? "timeout" : "closed");
        else if (job->failure) job->request.Fail(job->failure);
        else {
#ifdef PHUB_SESSION_RELEASE
          Start(hwnd,job->request,&job->result);
#else
          if (job->request.op == "event") {
            try { Speak(job->result); } catch (...) {}
          } else if (job->result.empty()) job->request.Fail("invalid_reply");
          else job->request.Reply({{"ok",true},{job->decision ? "actionId" : "reply", job->result}});
          if (!left_) handle_.clear();
#endif
        }
      }
    }
    Request request{};
    {
      std::lock_guard<std::mutex> guard(lock_);
      if (inbox_.empty()) return;
      request = std::move(inbox_.front());
      inbox_.pop_front();
    }
    try { Start(hwnd, request); }
    catch (local::Failure error) { request.Fail(error.code); }
    catch (...) { request.Fail("invalid_value"); }
  }
  void Close() {
    {
      std::lock_guard<std::mutex> guard(lock_);
      closed_ = true;
#ifdef PHUB_SESSION_RELEASE
      if (events_.callback) napi_release_threadsafe_function(events_.callback,napi_tsfn_release);
      events_.callback = nullptr;
#endif
    }
    Revoke();
    if (work_) {
      work_->thread.join();
      work_->request.Fail("closed");
      work_.reset();
    }
  }
};
}  // namespace phub::lynx_host
