#pragma once
#include <map>
#include <utility>
#include <string>
#include <vector>

namespace phub::packages {
// Build-time catalog for pinned helpers. Never derive these bindings from a
// market title, a pipe message, or a file supplied by the requesting page.
struct Template {
  const char* id;
  const char* title;
  const wchar_t* caption;
  const wchar_t* model;
};
#ifdef PHUB_SERVICE_DEMO
static constexpr Template demo{"service-demo","MiniService",L"MiniService · 本地示例",L"PHub.Lynx.MiniService"};
#else
static constexpr Template demo{"","",L"",L""};
#endif
// Drawing and input share these integer bounds even at fractional DPI.
constexpr std::pair<int,int> Fit(int w, int h, int width, int height) {
  if (w<=0 || h<=0 || width<=0 || height<=0) return {0,0};
  if (static_cast<long long>(w)*height > static_cast<long long>(h)*width)
    return {static_cast<int>(static_cast<long long>(h)*width/height),h};
  return {w,static_cast<int>(static_cast<long long>(w)*height/width)};
}
struct Game {
  const char* id;
  const char* title;
  const wchar_t* caption;
  const wchar_t* model;
  const char* digest;
  int width, height, resource;
  const char* configDigest;
};
// A helper can select only an embedded game from its own engine. It cannot
// turn a command-line string into a path, a capability or an account.
inline const Game* Select(const std::vector<Game>& games, const wchar_t* args) {
  if (!args || !*args) return games.empty() ? nullptr : &games.front();
  const std::wstring option(args);
  for (const auto& game : games) {
    const std::string id(game.id);
    if (option == L"--app=" + std::wstring(id.begin(),id.end())) return &game;
  }
  return nullptr;
}
struct StoragePolicy {
  Template app;
  const char* onlyKey;
  const char* urlRecord;
  std::vector<std::string> requiredUrls;
  std::vector<std::string> optionalUrls;
};
// The resource index is meaningful only within this helper's reviewed list.
inline size_t StorageIndex(const std::vector<StoragePolicy>& profiles, const wchar_t* args) {
  if (!args || !*args) return profiles.size() == 1 ? 0 : profiles.size();
  const std::wstring option(args);
  for (size_t index = 0; index < profiles.size(); ++index) {
    const std::string id(profiles[index].app.id);
    if (option == L"--app=" + std::wstring(id.begin(), id.end())) return index;
  }
  return profiles.size();
}
struct CompanionProfile {
  Template app;
  const char* delegateSeat;
  const wchar_t* delegateLabel;
};
struct TableProfile {
  Template app;
  const char *release, *previous;
  std::vector<std::string> seats;
  std::map<std::string,std::string> labels;
};
struct MarketBinding { const char *id, *project, *digest, *updateKey, *policy; };
#include <reviewed.inc>
inline const TableProfile* Table(const std::string& id) {
  for (const auto& profile : tableProfiles) if (profile.app.id == id) return &profile;
  return nullptr;
}
inline const TableProfile* SelectTable(const wchar_t* args) {
  if (!args || !*args) return tableProfiles.size()==1 ? &tableProfiles.front() : nullptr;
  const std::wstring option(args);
  for (const auto& profile : tableProfiles) {
    const std::string id(profile.app.id);
    if (option == L"--app=" + std::wstring(id.begin(),id.end())) return &profile;
  }
  return nullptr;
}
// Only the original archive used unqualified handles in saved role memories.
inline std::string GameHandle(const std::string& app,const std::string& version) {
  return !app.empty() && app == legacyTableID ? "game:"+version : "game:"+app+":"+version;
}
inline const TableProfile* TableForHandle(const std::string& handle) {
  if (handle.size()<37 || handle.size()>102 ||
      handle.find_first_not_of("0123456789abcdef",handle.size()-32)!=std::string::npos) return nullptr;
  const auto version=handle.substr(handle.size()-32);
  for (const auto& table : tableProfiles)
    if (GameHandle(table.app.id,version)==handle) return &table;
  return nullptr;
}
inline const CompanionProfile* Companion(const std::string& id) {
  for (const auto& profile : companionProfiles) if (profile.app.id == id) return &profile;
  return nullptr;
}
inline const CompanionProfile* SelectCompanion(const wchar_t* args) {
  if (!args || !*args) return companionProfiles.size()==1 ? &companionProfiles.front() : nullptr;
  const std::wstring option(args);
  for (const auto& profile : companionProfiles) {
    const std::string id(profile.app.id);
    if (option == L"--app=" + std::wstring(id.begin(),id.end())) return &profile;
  }
  return nullptr;
}
inline const Template* Media(const std::string& id) {
  for (const auto& profile : mediaProfiles) if (profile.app.id == id) return &profile.app;
  return nullptr;
}
inline const Template* Market(const std::string& id) {
  for (const auto& app:market) if (app.id==id) return &app;
  return nullptr;
}
inline bool WebMarket(const std::string& id) {
  if (!Market(id)) return false;
  for (const auto& game:webGames) if (game.id==id) return true;
  return false;
}
inline std::string MarketProject(const std::string& id) {
  for (const auto& row : marketBindings) if (row.id == id) return row.project;
  return {};
}
inline std::string MarketTarget(std::string project, std::string title,
                                const std::string& digest = {}) {
  auto fold = [](std::string value) {
    for (char& c : value) if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
    return value;
  };
  if (project.empty()) return {};
  project = fold(project);
  title = fold(title);
  for (const auto& row : marketBindings) {
    if (project == row.project)
      return digest.empty() || digest == row.digest ? row.id : std::string();
  }
  std::string target;
  for (const auto& row : marketBindings) {
    const auto* app = Market(row.id);
    if (!app) continue;
    if (digest.empty() ? title != row.id && title != fold(app->title) : digest != row.digest) continue;
    if (*row.project || !target.empty()) return {};
    target = row.id;
  }
  return target;
}
inline std::string MarketTitle(const std::string& id) {
  const auto* app=Market(id);
  return app ? app->title : id;
}
}  // namespace phub::packages
