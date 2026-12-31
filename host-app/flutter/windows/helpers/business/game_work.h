#pragma once
#include "account.h"
#include "storage.h"
#include "game_rig.h"
#include <thread>
#include <optional>
#include <algorithm>

namespace phub::local {
inline bool CompanionCurrent(const CompanionAccess& access) noexcept {
  try { return access.Matches(CompanionSettings(access.owner)); }
  catch (...) { return false; }
}

inline GameGrant GameGrant::Companion(const std::string& owner,const std::string& app) {
  if (RestoreAccount().owner != owner) throw Failure{"unauthorized"};
  const auto guest = LoadGuest(owner);
  const auto& role = guest.Get(guest.RolesFor(app).companion);
  const auto revision = guest.engine == "custom" ? CustomModel::Load(owner).revision : std::string{};
  return {guest.engine,revision,role.id,role.name,role.persona,app};
}

struct GameWork {
 private:
  // The pilot owns the policy, and destroys its worker first. The worker
  // thread reads only the deadline and atomic cancellation flag.
  GamePolicy* policy_ = nullptr;
  uint64_t ticket_ = 0;
  // Only independently authorized paid table sessions omit this preference.
  std::optional<CompanionAccess> access_;
  bool Authorized(const std::string& owner) const noexcept {
    try {
      return RestoreAccount().owner == owner &&
             (!access_ || (access_->owner==owner && CompanionCurrent(*access_)));
    }
    catch (...) { return false; }
  }
 public:
  using Json = nlohmann::json;
  std::atomic<bool> cancelled{false}, done{false};
  uint64_t deadline = 0;
  std::thread thread;
  const char* failure = nullptr;
  std::string result;
  std::string Begin(GamePolicy& policy,const std::string& owner,bool active,bool busy,bool decision,int64_t ttl,
                    const CompanionAccess* access) {
    if (access) access_=*access;
    if (active && !busy) active = Authorized(owner);
    auto status = policy.Begin(GetTickCount64(),active,busy,decision,ttl,ticket_,deadline);
    if (status == "accepted") policy_ = &policy;
    return status;
  }
  bool Finish(const std::string& owner,bool active) {
    auto* policy = std::exchange(policy_,nullptr);
    if (!policy) return false;
    active = active && !cancelled && Authorized(owner);
    return policy->Finish(ticket_,GetTickCount64(),active);
  }
  void Cancel() {
    cancelled = true;
    if (auto* policy = std::exchange(policy_,nullptr)) policy->Cancel();
  }
  ~GameWork() {
    Cancel();
    if (thread.joinable()) thread.join();
  }

  void Start(std::string owner, std::string title, GameGrant grant, Json input,
             std::shared_ptr<RigSearch> search, std::function<std::string()> dictionary = {}) {
    thread = std::thread([this,owner=std::move(owner),title=std::move(title),grant=std::move(grant),
        request=std::move(input),search=std::move(search),dictionary=std::move(dictionary)]() mutable {
      try {
        if (cancelled || !Authorized(owner)) throw Failure{"cancelled"};
        const auto guest = LoadGuest(owner);
        grant.Apply(guest,request);
        if (dictionary && !cancelled) {
          try { result = dictionary(); } catch (...) {}  // Optional dictionary, as before.
        }
        if (result.empty() && !cancelled) {
          request["op"] = "turn";
          const auto now = GetTickCount64();
          if (cancelled || now >= deadline) throw Failure{"cancelled"};
          request["ttlMs"] = std::clamp<uint64_t>(deadline-now,1000,60000);
          const auto web = search->Lookup(owner,"game",title,cancelled);
          if (!web.empty()) request["context"]["search"] = web;
          GameRig rig{cancelled};
          VerifiedModel files;
          if (grant.engine == "local") {
            files = VerifyModel(SelectedWeight(guest.localModel),false,cancelled);
            request["path"] = files.path;
            request["profile"] = files.profile;
          } else if (!grant.role.empty() && request.at("task") == "companion") {
            rig.remote = [&](const std::string& system, const std::string& prompt) {
              if (cancelled || !Authorized(owner)) throw Failure{"cancelled"};
              if (grant.engine == "cloud") {
                auto account = RestoreAccount();
                if (account.owner != owner) throw Failure{"unauthorized"};
                return CloudChat(account,guest.cloudModel,grant.role,system,prompt,cancelled);
              }
              if (grant.engine != "custom") throw Failure{"invalid"};
              const auto endpoint = CustomModel::Load(owner);
              if (endpoint.revision.empty() || endpoint.revision != grant.revision ||
                  (LoginConfigured() && RestoreAccount().owner != owner)) throw Failure{"cancelled"};
              return endpoint.Send(system,prompt,cancelled);
            };
          } else throw Failure{"unauthorized"};
          if (cancelled || !Authorized(owner)) throw Failure{"cancelled"};
          grant.Apply(LoadGuest(owner),request);
          result = rig.Run(request);
        }
      } catch (Failure problem) { failure = problem.code; }
        catch (...) { failure = "inference_failed"; }
      done = true;
    });
  }
};
}  // namespace phub::local
