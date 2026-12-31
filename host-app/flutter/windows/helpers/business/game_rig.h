#pragma once
#include "roles.h"
#include "../../../../native/rig-runtime/rig.h"
#include <cstring>
#include <nlohmann/json.hpp>

namespace phub { struct LlamaApi; }
extern "C" const phub::LlamaApi* phub_llama_v2();

namespace phub::local {
// A grant is created from account data only. Games cannot provide a
// persona or endpoint, and only a companion event may use a remote grant.
struct GameGrant {
  std::string engine = "local", revision{}, role{}, name{}, persona{}, appId{};
  std::string sourceEngine{}, seat{}, seatVersion{};
  static GameGrant Companion(const std::string& owner,const std::string& app);
  GameGrant LocalStep(bool listening) const {
    if (!listening || role.empty()) return {};
    // The one-shot approval is local, even when the companion is online.
    // Keep the original engine solely for stale-selection checks.
    return {"local",{},role,name,persona,appId,engine};
  }
  void Apply(const Guest& guest,nlohmann::json& request) const {
    if (engine != "local" && (request.at("task") != "companion" || role.empty() ||
                              !sourceEngine.empty() || !seat.empty()))
      throw Failure{"unauthorized"};
    if (!request.contains("context")) request["context"] = nlohmann::json::object();
    if (!request.at("context").is_object()) throw Failure{"invalid_argument"};
    request["engine"] = engine;
    if (role.empty()) return;
    const auto& current = guest.Get(role);
    const auto& prefs = guest.RolesFor(appId);
    if (!seat.empty()) {
      auto it=prefs.seats.find(role);
      if (request.at("task")!="decision" || request.at("context").at("seatId")!=seat ||
          it==prefs.seats.end() || it->second.first!=seat || it->second.second!=seatVersion)
        throw Failure{"cancelled"};
    } else {
      const auto& selected = sourceEngine.empty() ? engine : sourceEngine;
      if (selected != guest.engine || prefs.companion != role ||
          name != current.name || persona != current.persona) throw Failure{"cancelled"};
    }
    // Only public persona fields. The role ID, greeting, private scenario,
    // memories and chat transcript do not enter a game turn.
    request["name"] = current.name;
    request["persona"] = current.original;
    request["override"] = current.Prompt();
    request["description"] = current.description;
  }
  const wchar_t* Disclosure() const {
    return engine == "cloud" ? L"本局事件和角色设定将发送到 PHub 云端。" :
           engine == "custom" ? L"本局事件和角色设定将发送到自定义 API。" : L"仅在本机处理。";
  }
};

struct GameRig {
  using Json = nlohmann::json;
  using Remote = std::function<std::string(const std::string&, const std::string&)>;
  const std::atomic<bool>& cancelled;
  Remote remote{};
  const char* error = nullptr;
  bool sent = false;

  static ptrdiff_t Exchange(void* opaque, const uint8_t* bytes, size_t size,
                            uint8_t* output, size_t capacity) noexcept {
    auto& job = *static_cast<GameRig*>(opaque);
    try {
      auto packet = Json::parse(bytes, bytes + size);
      Json reply;
      if (packet.at("op") == "cancelled") reply = {{"cancelled",job.cancelled.load()}};
      else {
        if (job.sent || job.cancelled || !job.remote || packet.at("op") != "model") return -1;
        job.sent = true;
        auto text = job.remote(packet.at("system").get<std::string>(),packet.at("input").get<std::string>());
        if (job.cancelled || text.empty()) return -1;
        reply = {{"text",std::move(text)}};
      }
      const auto result = reply.dump();
      if (result.size() > capacity) return -1;
      std::memcpy(output,result.data(),result.size());
      return static_cast<ptrdiff_t>(result.size());
    } catch (Failure error) {
      job.error = error.code;
      return -1;
    } catch (...) {
      job.error = "inference_failed";
      return -1;
    }
  }

  static Json Call(const Json& request, GameRig* job = nullptr, const void* llama = nullptr) {
    const auto input = request.dump();
    std::vector<uint8_t> output(job ? RigLimit : 32768);
    const auto size = phub_game_run(reinterpret_cast<const uint8_t*>(input.data()),input.size(),
        llama, job, job ? Exchange : nullptr,
        output.data(),output.size());
    if (job && job->cancelled) throw Failure{"cancelled"};
    if (job && job->error) throw Failure{job->error};
    if (size <= 0 || static_cast<size_t>(size) > output.size()) throw Failure{"inference_failed"};
    auto response = Json::parse(output.data(),output.data()+size);
    if (response.contains("error")) throw Failure{"inference_failed"};
    return response;
  }

  std::string Run(const Json& request) {
    if (cancelled) throw Failure{"cancelled"};
    const auto reply = Call(request,this,remote ? nullptr : phub_llama_v2());
    if (remote && !sent) throw Failure{"inference_failed"};
    auto text = reply.at("text").get<std::string>();
    if (text.empty() || text.size() > 4096 || text.find('\0') != text.npos) throw Failure{"invalid_reply"};
    if (request.at("task") == "decision") {
      if (reply.at("actionId") != text) throw Failure{"invalid_reply"};
      for (const auto& option : request.at("actions"))
        if (option.at("id") == text) return text;
      throw Failure{"invalid_reply"};
    }
    return text;
  }
};

// Only the owning UI thread advances the private Rust state. Game input is
// nested under snapshot, never merged into the session command.
class GamePolicy {
  using Json = nlohmann::json;
  Json state_;
  Json Step(Json request) {
    request["op"]="session";
    request["state"]=state_;
    auto reply=GameRig::Call(request);
    if (!reply.at("state").is_object()) throw Failure{"inference_failed"};
    state_=std::move(reply.at("state"));
    return reply;
  }
 public:
  std::string Begin(uint64_t now,bool active,bool busy,bool decision,int64_t ttl,
                    uint64_t& ticket,uint64_t& deadline) {
    auto reply=Step({{"action","begin"},{"nowMs",now},{"active",active},{"busy",busy},
                     {"task",decision ? "decision" : "companion"},{"ttlMs",ttl}});
    const auto status=reply.at("status").get<std::string>();
    if (status=="accepted") {
      ticket=reply.at("ticket").get<uint64_t>();
      deadline=reply.at("deadlineMs").get<uint64_t>();
      if (!ticket || deadline<=now) throw Failure{"inference_failed"};
    }
    return status;
  }
  bool Finish(uint64_t ticket,uint64_t now,bool active) noexcept {
    try {
      return Step({{"action","finish"},{"ticket",ticket},{"nowMs",now},{"active",active}})
          .at("status")=="accepted";
    } catch (...) { return false; }
  }
  void Cancel() noexcept {
    try { Step({{"action","cancel"}}); } catch (...) {}
  }
  uint64_t Remaining(bool active) noexcept {
    try {
      return Step({{"action","pilotPoll"},{"active",active}}).value("remainingMs",uint64_t{0});
    } catch (...) { return 0; }
  }
  uint64_t Arm() noexcept {
    try {
      auto reply=Step({{"action","arm"},{"active",true}});
      if (reply.at("status")=="accepted") return reply.at("timeoutMs").get<uint64_t>();
    } catch (...) {}
    return 0;
  }
  std::string Commit(int64_t seq,const std::string& id,bool active) noexcept {
    try {
      auto reply=Step({{"action","commit"},{"seq",seq},{"id",id},{"active",active}});
      if (reply.at("status")=="accepted") return reply.at("command").dump()+"\n";
    } catch (...) {}
    return {};
  }
  Json Publish(const Json& snapshot,bool* decision=nullptr) {
    if (decision) *decision=false;
    auto reply=Step({{"action","publish"},{"snapshot",snapshot},{"strict",true}});
    if (reply.at("status")!="accepted") return nullptr;
    if (decision) *decision=reply.at("decision").get<bool>();
    return std::move(reply.at("fields"));
  }
  bool Consume(int64_t seq,const std::string& id,bool active) noexcept {
    try {
      return Step({{"action","consume"},{"seq",seq},{"id",id},{"active",active}})
          .at("status")=="accepted";
    } catch (...) { return false; }
  }
  void Resume() noexcept {
    try { Step({{"action","resume"}}); } catch (...) {}
  }
};
}  // namespace phub::local
