#pragma once

#include "roles.h"
#include "game_archive.h"
#include "../../../../native/rig-runtime/model_speed.h"
#include <windows.h>
#include <filesystem>
#include <functional>

namespace phub::local {
using Path = std::filesystem::path;

std::string ProxySetting(const std::string* update = nullptr);
using SavedDevices = std::map<std::string, std::string>;
SavedDevices DeviceBookmarks(const std::string& owner, const std::string& address = std::string(),
                             const std::string& name = std::string(),
                             const std::string& binding = std::string(), SavedDevices* links = nullptr);
std::string VideoNotes(const std::string& owner,const std::string& id,const std::string* update=nullptr);
std::string SearchSettings(const std::string& owner, const std::string* update = nullptr);
std::string CustomSettings(const std::string& owner, const std::string* update = nullptr);
// Absent, disabled or enabled. A changed token invalidates live grants.
struct ScoreInstall { int state = 0; std::string token; };
ScoreInstall ScorePackage(const std::string& owner, const std::string& slug, const ScoreInstall* expected = nullptr, int next = 0);
std::wstring Wide(const std::string& utf8);
std::vector<uint8_t> PickModelZip(HWND window);
std::vector<uint8_t> ReadModelZip(const std::string& owner,const std::string& key);
void WriteModelZip(const std::string& owner,const std::string& key,const std::vector<uint8_t>& data);
int WeightIndex(const std::string& id);
int SelectedWeight(const std::string& id);
bool RemovableWeight(int index);
void RemoveWeight(int index);
bool RefreshWeights(const std::atomic<bool>& cancelled);
ModelSpeed BenchmarkVerified(const std::atomic<bool>& cancelled, int index = 0);
std::string ModelDirectory();
std::string VoiceDirectory();
int FetchVoice(const char* url, int64_t offset, int64_t size, void* transfer);
std::vector<uint8_t> PickVoice(HWND window);
std::string ReadVoice(const std::string& owner, const std::string& id);
void WriteVoice(const std::string& owner, const std::string& id, const std::string& bytes);
Path ChooseModel(HWND window, int index = 0);
std::vector<uint8_t> PickAvatar(HWND window, Photo* photo = nullptr);
std::string JpegURL(const std::vector<uint8_t>& bytes, bool chat = false);
std::vector<uint8_t> AvatarPreview(const std::string& url);
bool ModelPresent(int index = 0);
void Install(const Path& source, const std::atomic<bool>& cancelled, int index = 0);
std::string RunGame(const std::string& prompt, const std::vector<std::string>& actions,
                    const std::atomic<bool>& cancelled, const std::string& companionStyle = std::string(), int index = 0);
std::string RunVerified(const std::vector<Message>& history, const std::string& prompt,
                        const std::atomic<bool>& cancelled,
                        const std::function<void(std::string)>& delta,
                        const std::string& persona, const std::string& scene, const Photo* image = nullptr,
                        const ScoreRead& read = ScoreRead(), int index = 0);
std::string Preference(const std::string& page, const std::string* next = nullptr);
std::string ReadPackage(const std::string& owner, const std::string& id, std::string& revision);
void RemovePackage(const std::string& owner, const std::string& id, const std::string& revision);
struct StagedPackage {
  StagedPackage() = default;
  StagedPackage(const StagedPackage&) = delete;
  StagedPackage& operator=(const StagedPackage&) = delete;
  ~StagedPackage();
  void Prepare(const std::string& owner, const std::string& id, const std::string& data);
  void Commit(const std::string& revision);
 private:
  Path path, destination;
};
std::string ReadMedia(const std::string& key);
void WriteMedia(const std::string& key, const std::string& bytes);
std::vector<uint8_t> PickLexicon(HWND window,bool hook=false);
using HookSources = std::map<std::string,std::string>;
HookSources VideoHooks(const std::string& owner, const std::string& id=std::string(), const std::string& source=std::string(),
                       const std::vector<std::string>& replace={});
Lexicon LexiconSettings(const std::string& owner, const std::string& action, bool enabled,
                        const std::vector<uint8_t>& csv);
struct Visit {
  std::string id, handle;
  int64_t time;
  std::string progress{};
};
std::vector<Visit> Visits(const std::string& owner, const std::string& action, const std::string& target,
                          const std::string& progress = {});
std::string RecordVisit(const std::string& owner, const std::string& id, const std::string& progress = {}) noexcept;
std::string ReadSession();
void ReplaceSession(const std::string& text, const std::function<bool()>& current);
Guest LoadGuest(const std::string& owner);
std::vector<uint8_t> ChatImage(const std::string& owner, const Target& target, const std::string& id);
void UpdateGuest(const std::string& owner, const std::function<void(Guest&)>& change,
                 const Photo* photo = nullptr);
}  // namespace phub::local
