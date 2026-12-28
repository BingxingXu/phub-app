#pragma once
#include "storage.h"
#include <counter_config.h>
#ifdef _WIN32
#include <score_source.h>
#include "../lynx_approval_win.h"
#include <filesystem>
#include <fstream>
#endif
#include <flutter/encodable_value.h>
#include <memory>
#include <algorithm>

namespace phub::local {
extern "C" {
struct ScoreWorker;
#ifdef _WIN32
ScoreWorker* ph_score_create(const PhScript*, const char*);
#else
ScoreWorker* ph_score_open(const char* id);
#endif
void ph_score_close(ScoreWorker*);
int ph_score_state(ScoreWorker*, int, int, int*, int*);
}

#ifdef _WIN32
// Resolve the content locally. Verify the exact buffer passed to QuickJS.
inline ScoreWorker* ph_score_open(const char* id) {
  for (const auto& item : phScripts) {
    if (!item.id || std::strcmp(item.id,id)) continue;
    wchar_t path[32768]{};
    const auto n = GetModuleFileNameW(nullptr,path,32768);
    if (!n || n >= 32768) return nullptr;
    auto file = std::filesystem::path(path).parent_path() / L"data" / L"service-modules" /
                (std::string(item.digest) + ".js");
    std::ifstream input(file,std::ios::binary | std::ios::ate);
    const auto size = static_cast<std::streamoff>(input.tellg());
    if (size < 1 || size > 513*1024) return nullptr;
    std::string bytes(static_cast<size_t>(size), '\0');
    if (!input.seekg(0).read(bytes.data(),size) ||
        phub::approval::Cng::Digest(bytes) != item.digest) return nullptr;
    return ph_score_create(&item,bytes.c_str());
  }
  return nullptr;
}
#endif

// Only the UI thread owns the QuickJS context. Inference can ask the UI
// thread for a single getState result, never a script or a write operation.
class ScoreSession {
  using Value = flutter::EncodableValue;
  using Map = flutter::EncodableMap;
  using List = flutter::EncodableList;
  std::unique_ptr<ScoreWorker, decltype(&ph_score_close)> worker{nullptr, ph_score_close};
  const PhCounter& profile;
  ScoreInstall package;
  std::string owner;
  bool authorized = false;
  bool consumed = false;
  int score = 0, revision = 0;
  ULONGLONG expires = 0;
  std::string notice;

  void State(int next) {
    int points = 0, version = 0;
    if (!worker || !ph_score_state(worker.get(), next, revision, &points, &version) ||
        (next < 0 ? (points != score || version != revision) :
          (points != next || version <= revision || version - revision != 1))) {
      Suspend();
      throw Failure{"failed"};
    }
    score = points;
    revision = version;
  }

  std::vector<std::string> Actions(bool ready) const {
    std::vector<std::string> result{package.state ? "uninstall" : "install"};
    if (package.state) result.emplace_back(package.state == 2 ? "disable" : "enable");
    if (package.state == 2) result.emplace_back(authorized ? "revoke" : "authorize");
    if (authorized) result.emplace_back(worker ? "stop" : "start");
    if (worker && !claimed) {
      if (score <= profile.maximum - profile.step) result.emplace_back("increment");
      result.emplace_back("reset");
      if (!expires && ready) result.emplace_back("grantRead");
    }
    if (expires) result.emplace_back("revokeRead");
    return result;
  }

 public:
  const std::string id = Scope();
  int sequence = 0;
  bool claimed = false;
  bool local = true;

  ScoreSession(const std::string& account, const PhCounter& row)
      : profile(row), package(ScorePackage(account, row.slug)), owner(account) {}
  const PhCounter& Profile() const { return profile; }
  bool Running() const { return worker != nullptr; }
  bool Granted() const { return local && worker && authorized && GetTickCount64() < expires; }
  void Release(const std::string& message) {
    claimed = false;
    expires = 0;
    notice = message;
    ++sequence;
  }
  void Suspend() {
    authorized = false;
    worker.reset();
    Release("");
  }
  bool Check(bool foreground) {
    auto current = ScorePackage(owner, profile.slug);
    if (package.token != current.token || (authorized && !foreground)) {
      Suspend();
      package = current;
      return true;
    }
    if (expires && !Granted()) {
      Release("expired");
      return true;
    }
    return false;
  }
  void Claim() {
    if (!Granted() || claimed) throw Failure{"score_grant_required"};
    claimed = true;
    consumed = false;
    notice = "reading";
    ++sequence;
  }
  std::pair<int, int> Read() {
    if (!claimed || consumed || !Granted()) throw Failure{"score_grant_required"};
    consumed = true;
    State(-1);
    return {score, revision};
  }

  Value Snapshot() const {
    const bool ready = local && SelectedWeight(LoadGuest(owner).localModel) >= 0;
    List actions;
    for (const auto& name : Actions(ready)) actions.emplace_back(name);
    Map data{{Value("serviceId"), Value(profile.id)}, {Value("session"), Value(id)}, {Value("sequence"), Value(sequence)},
             {Value("installed"), Value(package.state != 0)}, {Value("enabled"), Value(package.state == 2)},
             {Value("authorized"), Value(authorized)}, {Value("running"), Value(Running())},
             {Value("busy"), Value(false)}, {Value("reading"), Value(expires != 0)},
             {Value("localReady"), Value(ready)}, {Value("notice"), Value(notice)},
             {Value("actions"), Value(actions)}};
    if (worker) {
      data.emplace(Value("score"), Value(score));
      data.emplace(Value("revision"), Value(revision));
    }
    return Value(data);
  }

  void Perform(const std::string& action, int expected) {
    auto actions = Actions(local && SelectedWeight(LoadGuest(owner).localModel) >= 0);
    if (sequence != expected || std::find(actions.begin(), actions.end(), action) == actions.end())
      throw Failure{"busy"};
    notice.clear();
    ++sequence;
    if (action == "authorize") authorized = true;
    else if (action == "revoke") Suspend();
    else if (action == "stop") {
      worker.reset();
      Release("");
    } else if (action == "start") {
      worker.reset(ph_score_open(profile.id));
      score = profile.minimum;
      revision = 0;
      State(-1);
    } else if (action == "increment" || action == "reset") State(action == "increment" ? score + profile.step : profile.minimum);
    else if (action == "grantRead") {
      expires = GetTickCount64() + 60000;
      notice = "granted";
    } else if (action == "revokeRead") Release("");
    else {
      Suspend();
      package = ScorePackage(owner, profile.slug, &package, action == "uninstall" ? 0 : action == "disable" ? 1 : 2);
    }
  }
};

inline flutter::EncodableValue ServiceList(const std::string& owner, const ScoreSession* active) {
  using Value = flutter::EncodableValue;
  flutter::EncodableList result;
  for (const auto& profile : phCounters) {
    const bool running = active && active->Running() && &active->Profile() == &profile;
    auto pkg = ScorePackage(owner, profile.slug);
    if (pkg.state) result.emplace_back(flutter::EncodableMap{
      {Value("id"), Value(profile.id)}, {Value("title"), Value(profile.title)},
      {Value("description"), Value(std::string("v") + profile.version + " · API " + std::to_string(profile.apiVersion) + (running ? " · 运行中" : " · 已停止"))},
      {Value("version"), Value(profile.version)}, {Value("apiVersion"), Value(profile.apiVersion)},
      {Value("connected"), Value(pkg.state == 2)}, {Value("running"), Value(running)}});
  }
  return Value(result);
}
}  // namespace phub::local
