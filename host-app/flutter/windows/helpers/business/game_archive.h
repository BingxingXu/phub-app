#pragma once
#include <functional>
#include <map>
#include <string>

namespace phub::local {
std::string Scope();
struct SeatRole {
  std::string version;
  std::wstring name;
  std::string style;
};
std::map<std::string,SeatRole> GameCast(const std::string& owner, const std::string& app);
// Called inside GameArchive after matching the saved version, before replacing it.
void BackupGameSave(const std::string& owner, const std::string& app,
                    const std::string& version, const std::string& image);
// Apply an atomic, account-scoped compare/update. Never prompt or infer under this lock.
void GameArchive(const std::string& owner, const std::string& app, const std::function<bool(std::string&)>& update);
}  // namespace phub::local
