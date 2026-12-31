#include <counter_config.h>
#include "../../../native/shared/recent_progress.h"
#include "../packages.h"
#include "storage.h"
#include "host_core.h"
#include "../../../native/voice/speech.h"
#include "benchmark.h"
#include <bcrypt.h>
#include <commdlg.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <wrl/client.h>
#include <shlobj.h>
#include <wincrypt.h>
#include <array>
#include <algorithm>
#include <chrono>
#include <nlohmann/json.hpp>
#include <fstream>
#include <memory>

namespace phub::local {
namespace {
constexpr wchar_t kPreferences[] = L"Software\\PHub\\Business\\Guest";
constexpr DWORD kDocumentLimit = 16 * 1024 * 1024;
using Handle = std::unique_ptr<void, decltype(&CloseHandle)>;
using Bytes = std::vector<unsigned char>;

void Require(bool condition, const char* error = "failed") {
  if (!condition) throw Failure{error};
}

std::string Hex(const unsigned char* bytes, size_t len) {
  constexpr char digits[] = "0123456789abcdef";
  std::string value;
  for (size_t i = 0; i < len; ++i) {
    value += digits[bytes[i] >> 4];
    value += digits[bytes[i] & 15];
  }
  return value;
}

Path Directory() {
  PWSTR path = nullptr;
  Require(SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &path)));
  std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> guard(path, CoTaskMemFree);
  const Path dir = Path(path) / L"PHub" / L"Business";
  std::filesystem::create_directories(dir);
  return dir;
}

Path WeightName(int index) {
  const auto item = phub_weight_info(index);
  Require(item.name != nullptr, "invalid");
  return std::filesystem::u8path(std::string(item.name) + ".gguf");
}

Path Model(int index = 0) {
  Path installed = Directory() / WeightName(index);
  if (std::filesystem::exists(installed)) return installed;
  std::wstring file(32768, L'\0');
  auto n = GetModuleFileNameW(nullptr, file.data(), static_cast<DWORD>(file.size()));
  Require(n && n < file.size());
  file.resize(n);
  return Path(file).parent_path() / L"data" / WeightName(index);
}

bool Candidate(const Path& path, int index = 0) {
  WIN32_FILE_ATTRIBUTE_DATA attrs{};
  return GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &attrs) &&
         !(attrs.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) &&
         !attrs.nFileSizeHigh && attrs.nFileSizeLow == static_cast<DWORD>(phub_weight_info(index).bytes);
}

// Keep the handle open without write/delete sharing until the consumer is done.
Handle Verify(const Path& path, const std::atomic<bool>& cancelled, int index = 0) {
  const auto item = phub_weight_info(index);
  const auto expected = static_cast<uint64_t>(item.bytes);
  const auto digestHex = item.digest;
  Require(digestHex && Candidate(path, index), "invalid");
  auto raw = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                         FILE_FLAG_SEQUENTIAL_SCAN | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  Require(raw != INVALID_HANDLE_VALUE);
  Handle file(raw, CloseHandle);
  BCRYPT_ALG_HANDLE alg{};
  Require(BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) == 0);
  auto close = [](BCRYPT_ALG_HANDLE handle) { BCryptCloseAlgorithmProvider(handle, 0); };
  std::unique_ptr<void, decltype(close)> provider(alg, close);
  BCRYPT_HASH_HANDLE hash{};
  Require(BCryptCreateHash(alg, &hash, nullptr, 0, nullptr, 0, 0) == 0);
  std::unique_ptr<void, decltype(&BCryptDestroyHash)> cleanup(hash, BCryptDestroyHash);
  Bytes buffer(1024 * 1024);
  uint64_t size = 0;
  while (true) {
    Require(!cancelled, "cancelled");
    DWORD read = 0;
    Require(ReadFile(file.get(), buffer.data(), static_cast<DWORD>(buffer.size()), &read, nullptr));
    if (!read) break;
    size += read;
    Require(size <= expected && BCryptHashData(hash, buffer.data(), read, 0) == 0);
  }
  unsigned char digest[32]{};
  Require(BCryptFinishHash(hash, digest, sizeof(digest), 0) == 0);
  Require(size == expected && Hex(digest, sizeof(digest)) == digestHex, "invalid");
  return file;
}

struct Staging {
  Path path = Directory() / (Scope() + ".tmp");
  ~Staging() { DeleteFileW(path.c_str()); }
  void Commit(const Path& destination) {
    Require(MoveFileExW(path.c_str(), destination.c_str(),
                        MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH));
  }
};

static DWORD FileLimit(const std::string& purpose) {
  if (purpose.rfind("video-notes:",0)==0) return 17*1024*1024;
  return purpose.rfind("avatar-zip:",0) == 0 ? 65*1024*1024 : kDocumentLimit;
}
Bytes Protect(Bytes& input, bool encrypt, const std::string& purpose) {
  Require(!input.empty() && input.size() <= FileLimit(purpose));
  DATA_BLOB in{static_cast<DWORD>(input.size()), input.data()}, out{};
  DATA_BLOB tag{static_cast<DWORD>(purpose.size()), reinterpret_cast<BYTE*>(const_cast<char*>(purpose.data()))};
  auto entropy = purpose.empty() ? nullptr : &tag;
  BOOL ok = encrypt ? CryptProtectData(&in, nullptr, entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &out)
                    : CryptUnprotectData(&in, nullptr, entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &out);
  Require(ok);
  std::unique_ptr<void, decltype(&LocalFree)> memory(out.pbData, LocalFree);
  Bytes data(out.pbData, out.pbData + out.cbData);
  SecureZeroMemory(out.pbData, out.cbData);
  Require(data.size() <= FileLimit(purpose));
  return data;
}

// Serialize protected document changes across host windows.
struct StoreLock {
  Handle lock{CreateMutexW(nullptr, FALSE, L"Local\\PHub-Business-Guest-Chat"), CloseHandle};
  StoreLock() {
    Require(lock != nullptr);
    auto status = WaitForSingleObject(lock.get(), 1000);
    Require(status == WAIT_OBJECT_0 || status == WAIT_ABANDONED, "busy");
  }
  ~StoreLock() { ReleaseMutex(lock.get()); }
};

// Other host features append their own suffix to this stable owner prefix.
Path OwnerPrefix(const std::string& owner) {
  if (owner.empty()) return Directory() / L"guest-xiaopi.dat";
  Require(owner.size() == 64 && owner.find_first_not_of("0123456789abcdef") == std::string::npos);
  return Directory() / ("chat-" + owner + ".dat");
}

Path ProfilePath(const std::string& owner) {
  return Path(OwnerPrefix(owner).wstring() + L".roles-v1");
}

std::string ReadProtected(const Path& path, const std::string& purpose) {
  if (!std::filesystem::exists(path)) return {};
  auto size = std::filesystem::file_size(path);
  Require(size > 0 && size <= FileLimit(purpose));
  Bytes bytes(static_cast<size_t>(size));
  std::ifstream stream(path, std::ios::binary);
  Require(static_cast<bool>(stream.read(reinterpret_cast<char*>(bytes.data()),
                                        static_cast<std::streamsize>(size))));
  auto plain = Protect(bytes, false, purpose);
  Require(!plain.empty());
  std::string document(plain.begin(), plain.end());
  SecureZeroMemory(plain.data(), plain.size());
  return document;
}

Guest ReadGuest(const std::string& owner) {
  return Guest::Read(ReadProtected(ProfilePath(owner), "roles-v1:" + owner));
}
}  // namespace

std::string Preference(const std::string& page, const std::string* next) {
  const bool theme = page == "profile.appearance";
  if (!theme && page != "profile.language") throw Failure{"unavailable"};
  const auto key = theme ? L"appearance" : L"language";
  const char* values[] = {theme ? "auto" : "", theme ? "light" : "zh", theme ? "dark" : "en"};
  DWORD index = 0;
  if (next) {
    while (index < 3 && *next != values[index]) ++index;
    if (index == 3) throw Failure{"invalid"};
    if (RegSetKeyValueW(HKEY_CURRENT_USER, kPreferences, key, REG_DWORD, &index, sizeof(index)) != ERROR_SUCCESS)
      throw Failure{"failed"};
  } else {
    DWORD bytes = sizeof(index);
    if (RegGetValueW(HKEY_CURRENT_USER, kPreferences, key, RRF_RT_REG_DWORD, nullptr, &index, &bytes) != ERROR_SUCCESS ||
        index >= 3) index = 0;
  }
  return values[index];
}

std::string Scope() {
  unsigned char bytes[16]{};
  Require(BCryptGenRandom(nullptr, bytes, sizeof(bytes), BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0);
  return Hex(bytes, sizeof(bytes));
}

std::wstring Wide(const std::string& text) {
  int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.c_str(), -1, nullptr, 0);
  Require(n > 0 && text.find('\0') == std::string::npos, "invalid");
  std::wstring output(n, L'\0');
  Require(MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.c_str(), -1, output.data(), n) == n);
  output.resize(n - 1);
  return output;
}

Path ChooseModel(HWND window, int index) {
  std::wstring path(32768, L'\0');
  OPENFILENAMEW dialog{};
  dialog.lStructSize = sizeof(dialog);
  dialog.hwndOwner = window;
  const auto title = WeightName(index).wstring();
  dialog.lpstrTitle = title.c_str();
  dialog.lpstrFilter = L"GGUF (*.gguf)\0*.gguf\0";
  dialog.lpstrFile = path.data();
  dialog.nMaxFile = static_cast<DWORD>(path.size());
  dialog.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
  if (!GetOpenFileNameW(&dialog)) throw Failure{CommDlgExtendedError() ? "failed" : "cancelled"};
  Path source(path.c_str());
  Require(source.is_absolute() && source.root_name().wstring().size() == 2 &&
          GetDriveTypeW(source.root_path().c_str()) == DRIVE_FIXED && Candidate(source, index), "invalid");
  return source;
}

bool ModelPresent(int index) { return index >= 0 && Candidate(Model(index), index); }

int WeightIndex(const std::string& id) {
  static const int restored = phub_weight_catalog(ModelDirectory().c_str(), nullptr);
  (void)restored;
  for (int i = 0; i < phub_weight_count(); ++i) {
    const auto item = phub_weight_info(i);
    if (*item.title && id == item.id) return i;
  }
  return -1;
}

int SelectedWeight(const std::string& id) {
  // Loading the catalog also restores installed companion updates.
  (void)WeightIndex(id);
  std::vector<std::string> ids;
  for (int i = 0; i < phub_weight_count(); ++i)
    if (*phub_weight_info(i).title && ModelPresent(i)) ids.emplace_back(phub_weight_info(i).id);
  const auto choice=HostCore("localChoice",{{"model",id},{"ids",ids}});
  return choice.contains("model") ? WeightIndex(choice.at("model").get<std::string>()) : -1;
}

bool RemovableWeight(int index) {
  return index >= 0 && Candidate(Directory() / WeightName(index), index);
}

void RemoveWeight(int index) {
  Require(RemovableWeight(index), "invalid");
  for (int part : {phub_weight_info(index).projector, index})
    if (RemovableWeight(part)) Require(DeleteFileW((Directory() / WeightName(part)).c_str()) != 0);
}

void Install(const Path& source, const std::atomic<bool>& cancelled, int index) {
  Staging staging;
  Require(CopyFileW(source.c_str(), staging.path.c_str(), TRUE));
  Verify(staging.path, cancelled, index);
  Require(!cancelled, "cancelled");
  staging.Commit(Directory() / WeightName(index));
}

ModelSpeed BenchmarkVerified(const std::atomic<bool>& cancelled, int index) {
  const auto path = Model(index);
  const auto lock = Verify(path, cancelled, index);
  auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(120);
  return benchmark(path.u8string(), [&] { return cancelled || std::chrono::steady_clock::now() >= deadline; });
}

VerifiedModel VerifyModel(int index, bool vision, const std::atomic<bool>& cancelled) {
  Require(index >= 0, "model_missing");
  const auto path = Model(index);
  Require(path.is_absolute() && Candidate(path, index), "model_missing");
  VerifiedModel files;
  files.modelHandle = Verify(path, cancelled, index);
  files.path = path.u8string();
  const auto profile = weightProfile(files.path);
  files.profile = profile == Profile::MiniCPM ? "mini" : profile == Profile::Companion ? "companion" : "qwen";
  if (vision) {
    const int extra = phub_weight_info(index).projector;
    Require(extra >= 0, "vision_missing");
    const auto projector = Model(extra);
    Require(projector.is_absolute() && Candidate(projector, extra), "vision_missing");
    files.projectorHandle = Verify(projector, cancelled, extra);
    files.projector = projector.u8string();
  }
  return files;
}

std::string ReadVerifiedScore(int index, const std::string& prompt, const std::atomic<bool>& cancelled,
                              const ScoreRead& read) {
  const auto model = VerifyModel(index, false, cancelled);
  return ReadScore(model.path, prompt, cancelled, read);
}

static void WriteProtected(const Path& path, const std::string& purpose, std::string text) {
  Bytes plain(text.begin(), text.end());
  SecureZeroMemory(text.data(), text.size());
  auto bytes = Protect(plain, true, purpose);
  SecureZeroMemory(plain.data(), plain.size());
  Staging staging;
  std::ofstream stream(staging.path, std::ios::binary | std::ios::trunc);
  stream.write(reinterpret_cast<const char*>(bytes.data()), static_cast<std::streamsize>(bytes.size()));
  stream.close();
  Require(stream.good());
  staging.Commit(path);
}

std::map<std::string,SeatRole> GameCast(const std::string& owner, const std::string& app) {
  const auto guest = LoadGuest(owner);
  std::map<std::string,SeatRole> cast;
  for (const auto& [id,binding] : guest.RolesFor(app).seats) {
    const auto& role = guest.Get(id);
    auto name = Wide(role.name);
    for (auto& c : name) if (c < 32 || c == 127) c = L' ';
    cast[binding.first] = {binding.second,name,role.id};
  }
  return cast;
}

void ServiceArchive(const std::string& owner, const std::function<bool(std::string&)>& update) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".services");
  const auto purpose = "services:v1:" + owner;
  auto rows = ReadProtected(path, purpose);
  if (!update(rows)) return;
  Require(!rows.empty() && rows.size() <= 12 * 1024 * 1024, "storage_error");
  WriteProtected(path, purpose, std::move(rows));
}

void BackupGameSave(const std::string& owner, const std::string& app,
                    const std::string& version, const std::string& image) {
  Require(packages::Table(app) && version.size()==32 &&
          version.find_first_not_of("0123456789abcdef")==std::string::npos &&
          !image.empty() && image.size()<=1024*1024, "storage_error");
  const auto suffix = ".game-v1-" + app + "." + version + ".previous";
  const Path path(OwnerPrefix(owner).wstring() + std::wstring(suffix.begin(),suffix.end()));
  const auto purpose = app + ":previous:" + owner + ":" + version;
  // A retry after a failed commit can reuse only the identical protected snapshot.
  if (std::filesystem::exists(path)) {
    Require(ReadProtected(path,purpose)==image,"storage_error");
  } else {
    WriteProtected(path,purpose,image);
  }
}

void GameArchive(const std::string& owner, const std::string& app, const std::function<bool(std::string&)>& update) {
  StoreLock guard;
  Require(packages::Table(app)!=nullptr, "unavailable");
  const auto base = OwnerPrefix(owner).wstring();
  const Path path(base + L".game-v1-" + std::wstring(app.begin(),app.end()));
  const auto purpose = app + ":v1:" + owner;
  // First write checkpoints to the new file, preserving the original for rollback.
  const bool legacy = app == packages::legacyTableID && !std::filesystem::exists(path);
  auto rows = ReadProtected(legacy ? Path(base + L".seven") : path, purpose);
  if (!update(rows)) return;
  Require(!rows.empty() && rows.size() <= 12 * 1024 * 1024, "storage_error");
  WriteProtected(path, purpose, std::move(rows));
}

std::string ProxySetting(const std::string* update) {
  const auto path = Directory().parent_path() / L"host-proxy-v2";
  if (update) {
    Staging staging;
    std::ofstream stream(staging.path, std::ios::binary | std::ios::trunc);
    stream.write(update->data(), static_cast<std::streamsize>(update->size()));
    stream.close();
    Require(stream.good());
    staging.Commit(path);
    return *update;
  }
  if (!std::filesystem::exists(path)) return "system";
  std::ifstream stream(path, std::ios::binary);
  char bytes[291];
  stream.read(bytes, sizeof(bytes));
  Require(stream.eof() && stream.gcount() > 0 && stream.gcount() <= 290);
  return std::string(bytes, static_cast<size_t>(stream.gcount()));
}

SavedDevices DeviceBookmarks(const std::string& owner, const std::string& address,
                             const std::string& name, const std::string& binding, SavedDevices* links) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".devices");
  const auto purpose = "devices:" + owner;
  const auto raw = ReadProtected(path, purpose);
  auto rows = raw.empty() ? SavedDevices{} : nlohmann::json::parse(raw).get<SavedDevices>();
  SavedDevices bindings;
  for (auto it = rows.begin(); it != rows.end();) {
    if (it->first.compare(0,8,"service:") == 0) {
      bindings.emplace(it->first.substr(8),it->second);
      it = rows.erase(it);
    } else ++it;
  }
  if (!address.empty()) {
    if (name.empty()) {
      rows.erase(address);
      bindings.erase(address);
    } else {
      rows[address] = name;
      if (!binding.empty()) {
        Require(binding.size() == 64 && binding.find_first_not_of("0123456789abcdef") == binding.npos, "invalid");
        bindings[address] = binding;
      }
    }
    if (rows.size() > 40) throw Failure{"busy"};
    auto records = rows;
    for (const auto& item : bindings)
      if (rows.count(item.first)) records["service:" + item.first] = item.second;
    WriteProtected(path, purpose, nlohmann::json(records).dump());
  }
  if (links) *links = std::move(bindings);
  return rows;
}

HookSources VideoHooks(const std::string& owner, const std::string& id, const std::string& source,
                       const std::vector<std::string>& replace) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring()+L".hooks");
  const auto purpose="video-hooks:"+owner;
  auto raw=ReadProtected(path,purpose);
  auto rows=raw.empty() ? HookSources{} : nlohmann::json::parse(raw).get<HookSources>();
  if (!id.empty()) {
    Require(id.size()==64 && id.find_first_not_of("0123456789abcdef")==id.npos && source.size()<=262144,"invalid");
    if (source.empty()) Require(rows.erase(id)==1,"invalid");
    else {
      for (const auto& old:replace) rows.erase(old);
      rows[id]=source;
    }
    Require(rows.size()<=32,"invalid");
    WriteProtected(path,purpose,nlohmann::json(rows).dump());
  }
  return rows;
}

std::string VideoNotes(const std::string& owner,const std::string& id,const std::string* update) {
  Require(id.size()==16 && id.find_first_not_of("0123456789abcdef")==id.npos);
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring()+L".video-"+Wide(id));
  const auto purpose="video-notes:"+owner+":"+id;
  if (!update) return ReadProtected(path,purpose);
  if (update->empty()) {
    Require(DeleteFileW(path.c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
  } else {
    Require(update->size()<16*1024*1024);
    WriteProtected(path,purpose,*update);
  }
  return {};
}

std::string SearchSettings(const std::string& owner, const std::string* update) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".rig-search");
  const auto purpose = "rig-search:" + owner;
  if (!update) return ReadProtected(path, purpose);
  WriteProtected(path, purpose, *update);
  return {};
}

std::string CustomSettings(const std::string& owner, const std::string* update) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".custom");
  const auto purpose = "custom:" + owner;
  if (!update) return ReadProtected(path, purpose);
  if (update->empty()) {
    Require(DeleteFileW(path.c_str()) || GetLastError() == ERROR_FILE_NOT_FOUND);
  } else WriteProtected(path, purpose, *update);
  return {};
}

#ifdef PHUB_SCORE
ScoreInstall ScorePackage(const std::string& owner, const std::string& slug, const ScoreInstall* expected, int next) {
  StoreLock guard;
  const auto key = slug + "-v1";
  const Path path(OwnerPrefix(owner).wstring() + L"." + Wide(key));
  const auto purpose = key + ":" + owner;
  const auto raw = ReadProtected(path, purpose);
  ScoreInstall current;
  if (!raw.empty()) {
    Require(raw.size() > 1 && (raw.front() == '1' || raw.front() == '2'));
    current = {raw.front() - '0', raw.substr(1)};
  }
  if (!expected) return current;
  Require(current.token == expected->token && current.state == expected->state, "busy");
  if (!next) {
    Require(std::filesystem::remove(path));
    return {};
  }
  Require(next == 1 || next == 2);
  ScoreInstall result{next, Scope()};
  WriteProtected(path, purpose, std::to_string(next) + result.token);
  return result;
}

#endif

static Path Package(const std::string& owner, const std::string& id) {
  Require(packages::Market(id)!=nullptr, "invalid");
  return Path(OwnerPrefix(owner).wstring() + L"." + Wide(id) + L".package");
}

// A second process can atomically replace an installation while a list or
// confirmation dialog is on screen. Only mutate the file originally observed.
static std::string PackageRevision(const Path& path) {
  HANDLE file = CreateFileW(path.c_str(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ, nullptr,
                            OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  if (file == INVALID_HANDLE_VALUE) {
    Require(GetLastError() == ERROR_FILE_NOT_FOUND);
    return {};
  }
  Handle handle(file, CloseHandle);
  BY_HANDLE_FILE_INFORMATION info{};
  Require(GetFileInformationByHandle(file, &info) &&
          !(info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)), "invalid");
  return std::to_string(info.dwVolumeSerialNumber) + "/" + std::to_string(info.nFileIndexHigh) +
         "/" + std::to_string(info.nFileIndexLow) + "/" + std::to_string(info.ftLastWriteTime.dwHighDateTime) +
         "/" + std::to_string(info.ftLastWriteTime.dwLowDateTime);
}

std::string ReadPackage(const std::string& owner, const std::string& id, std::string& revision) {
  StoreLock guard;
  const auto path = Package(owner, id);
  revision = PackageRevision(path);
  return revision.empty() ? std::string() : ReadProtected(path, "market:" + owner + ":" + id);
}

// Stage the protected contents on the worker. Rename only on the window
// thread, after re-checking the owner and the active runtime.
StagedPackage::~StagedPackage() {
  if (!path.empty()) DeleteFileW(path.c_str());
}

void StagedPackage::Prepare(const std::string& owner, const std::string& id, const std::string& data) {
  destination = Package(owner, id);
  path = Directory() / (Scope() + ".partial");
  WriteProtected(path, "market:" + owner + ":" + id, data);
}

static void Publication(const char* action, bool latest, bool verified) {
  const auto plan = HostCore("marketPlan", {{"phase","publish"},{"action",action},{"owner",true},
      {"latest",latest},{"busy",false},{"verified",verified}});
  if (plan.at("next") == "cancelled") throw Failure{"cancelled"};
  Require(plan.at("invalidate") == true);
}

void StagedPackage::Commit(const std::string& revision) {
  StoreLock guard;
  Publication("download", PackageRevision(destination) == revision, !path.empty());
  Require(!path.empty() && MoveFileExW(path.c_str(), destination.c_str(),
                                       MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH));
  path.clear();
}

void RemovePackage(const std::string& owner, const std::string& id, const std::string& revision) {
  StoreLock guard;
  const auto file = Package(owner, id);
  Publication("remove", !revision.empty() && PackageRevision(file) == revision, true);
  Require(DeleteFileW(file.c_str()));
}

static Path MediaFile(const std::string& key) {
  Require(key.size() == 64 && key.find_first_not_of("0123456789abcdef") == std::string::npos);
  return Directory() / ("role-media-" + key + ".dat");
}

std::string ReadMedia(const std::string& key) {
  return ReadProtected(MediaFile(key), "role-media:" + key);
}

void WriteMedia(const std::string& key, const std::string& bytes) {
  Require(!bytes.empty() && bytes.size() <= 1000000);
  WriteProtected(MediaFile(key), "role-media:" + key, bytes);
}

std::vector<uint8_t> PickLexicon(HWND window,bool hook) {
  std::wstring path(32768, L'\0');
  OPENFILENAMEW dialog{};
  dialog.lStructSize = sizeof(dialog);
  dialog.hwndOwner = window;
  dialog.lpstrFilter = hook ? L"JavaScript\0*.js\0" : L"CSV / TSV\0*.csv;*.tsv;*.txt\0";
  dialog.lpstrFile = path.data();
  dialog.nMaxFile = static_cast<DWORD>(path.size());
  dialog.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
  if (!GetOpenFileNameW(&dialog)) throw Failure{CommDlgExtendedError() ? "failed" : "cancelled"};
  const Path source(path.c_str());
  Require(source.is_absolute() && source.root_name().wstring().size() == 2 &&
          GetDriveTypeW(source.root_path().c_str()) == DRIVE_FIXED, "invalid");
  auto input = CreateFileW(source.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                           FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  Require(input != INVALID_HANDLE_VALUE);
  Handle file(input, CloseHandle);
  BY_HANDLE_FILE_INFORMATION info{};
  Require(GetFileType(input) == FILE_TYPE_DISK && GetFileInformationByHandle(input, &info) &&
          !(info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) &&
          !info.nFileSizeHigh && info.nFileSizeLow && info.nFileSizeLow <= (hook ? 262144u : Lexicon::limit), "invalid");
  Bytes bytes(info.nFileSizeLow);
  DWORD count = 0;
  Require(ReadFile(input, bytes.data(), info.nFileSizeLow, &count, nullptr) && count == info.nFileSizeLow);
  return bytes;
}

std::vector<uint8_t> PickModelZip(HWND window) {
  std::wstring path(32768, L'\0');
  OPENFILENAMEW dialog{};
  dialog.lStructSize = sizeof(dialog);
  dialog.hwndOwner = window;
  dialog.lpstrFilter = L"Live2D ZIP\0*.zip\0";
  dialog.lpstrFile = path.data();
  dialog.nMaxFile = static_cast<DWORD>(path.size());
  dialog.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
  if (!GetOpenFileNameW(&dialog)) throw Failure{CommDlgExtendedError() ? "failed" : "cancelled"};
  const Path source(path.c_str());
  Require(source.is_absolute() && source.root_name().wstring().size() == 2 &&
          GetDriveTypeW(source.root_path().c_str()) == DRIVE_FIXED, "invalid");
  auto input = CreateFileW(source.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                           FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  Require(input != INVALID_HANDLE_VALUE);
  Handle file(input, CloseHandle);
  BY_HANDLE_FILE_INFORMATION info{};
  Require(GetFileType(input) == FILE_TYPE_DISK && GetFileInformationByHandle(input, &info) &&
          !(info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) &&
          !info.nFileSizeHigh && info.nFileSizeLow && info.nFileSizeLow <= 67108864, "invalid");
  Require(!_wcsicmp(source.extension().c_str(),L".zip") && info.nFileSizeLow >= 22,"invalid");
  Bytes bytes(info.nFileSizeLow);
  DWORD count = 0;
  Require(ReadFile(input, bytes.data(), info.nFileSizeLow, &count, nullptr) && count == info.nFileSizeLow);
  Require(bytes[0] == 'P' && bytes[1] == 'K',"invalid");
  return bytes;
}

static Path AvatarPath(const std::string& owner,const std::string& key) {
  Require(key.size() == 32 && key.find_first_not_of("0123456789abcdef") == std::string::npos,"invalid");
  return Path(OwnerPrefix(owner).wstring() + L".avatar-" + Wide(key));
}

std::vector<uint8_t> ReadModelZip(const std::string& owner,const std::string& key) {
  if (key == "builtin") {
    std::wstring path(32768,L'\0');
    auto count = GetModuleFileNameW(nullptr,path.data(),static_cast<DWORD>(path.size()));
    Require(count && count < path.size());
    path.resize(count);
    const auto file = Path(path).parent_path() / L"data" / L"companion" / L"avatar.zip";
    const auto size = std::filesystem::file_size(file);
    Require(size >= 22 && size <= 67108864);
    Bytes bytes(static_cast<size_t>(size));
    std::ifstream input(file,std::ios::binary);
    Require(static_cast<bool>(input.read(reinterpret_cast<char*>(bytes.data()),static_cast<std::streamsize>(size))));
    return bytes;
  }
  auto bytes = ReadProtected(AvatarPath(owner,key),"avatar-zip:"+owner+":"+key);
  Require(bytes.size()>=22 && bytes.size()<=67108864);
  return {bytes.begin(),bytes.end()};
}
void WriteModelZip(const std::string& owner,const std::string& key,const std::vector<uint8_t>& data) {
  auto path = AvatarPath(owner,key);
  if (data.empty()) { DeleteFileW(path.c_str()); return; }
  Require(data.size() <= 67108864);
  WriteProtected(path,"avatar-zip:"+owner+":"+key,std::string(data.begin(),data.end()));
}

// Matches path_provider_windows and the company/product in Runner.rc.
std::string TaskDirectory() {
  PWSTR path=nullptr;
  Require(SUCCEEDED(SHGetKnownFolderPath(FOLDERID_RoamingAppData,0,nullptr,&path)));
  std::unique_ptr<wchar_t,decltype(&CoTaskMemFree)> guard(path,CoTaskMemFree);
  return (Path(path) / L"com.mydeepdesign" / L"PHub").u8string();
}
std::string ModelDirectory() { return Directory().u8string(); }
std::string VoiceDirectory() { return (Directory() / L"voices-v1").u8string(); }

static Path SampleFile(const std::string& owner, const std::string& id) {
  Require(id.size() == 32 && id.find_first_not_of("0123456789abcdef") == std::string::npos,"invalid");
  return Path(OwnerPrefix(owner).wstring() + L".sample-" + Wide(id));
}
std::string ReadVoice(const std::string& owner, const std::string& id) {
  return ReadProtected(SampleFile(owner,id),"voice:"+owner+":"+id);
}
void WriteVoice(const std::string& owner, const std::string& id, const std::string& bytes) {
  const auto path = SampleFile(owner,id);
  if (bytes.empty()) std::filesystem::remove(path);
  else WriteProtected(path,"voice:"+owner+":"+id,bytes);
}

std::vector<uint8_t> PickVoice(HWND window) {
  std::wstring path(32768, L'\0');
  OPENFILENAMEW dialog{};
  dialog.lStructSize = sizeof(dialog);
  dialog.hwndOwner = window;
  dialog.lpstrFilter = L"WAV / MP3\0*.wav;*.mp3\0";
  dialog.lpstrFile = path.data();
  dialog.nMaxFile = static_cast<DWORD>(path.size());
  dialog.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
  if (!GetOpenFileNameW(&dialog)) throw Failure{CommDlgExtendedError() ? "failed" : "cancelled"};
  const Path source(path.c_str());
  Require(source.is_absolute() && source.root_name().wstring().size() == 2 &&
          GetDriveTypeW(source.root_path().c_str()) == DRIVE_FIXED, "invalid");
  auto input = CreateFileW(source.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                           FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  Require(input != INVALID_HANDLE_VALUE);
  Handle file(input, CloseHandle);
  BY_HANDLE_FILE_INFORMATION info{};
  Require(GetFileType(input) == FILE_TYPE_DISK && GetFileInformationByHandle(input, &info) &&
          !(info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) &&
          !info.nFileSizeHigh && info.nFileSizeLow && info.nFileSizeLow <= 16777216, "invalid");
  using Microsoft::WRL::ComPtr;
  Require(!_wcsicmp(source.extension().c_str(),L".wav") || !_wcsicmp(source.extension().c_str(),L".mp3"),"invalid");
  Require(SUCCEEDED(MFStartup(MF_VERSION)));
  struct Shutdown { ~Shutdown() { MFShutdown(); } } shutdown;
  ComPtr<IMFSourceReader> reader;
  Require(SUCCEEDED(MFCreateSourceReaderFromURL(source.c_str(),nullptr,&reader)),"invalid");
  constexpr DWORD stream = MF_SOURCE_READER_FIRST_AUDIO_STREAM;
  ComPtr<IMFMediaType> native, type, actual;
  GUID codec{};
  Require(SUCCEEDED(reader->GetNativeMediaType(stream,0,&native)) &&
          SUCCEEDED(native->GetGUID(MF_MT_SUBTYPE,&codec)) &&
          (codec == MFAudioFormat_PCM || codec == MFAudioFormat_Float || codec == MFAudioFormat_MP3) &&
          MFGetAttributeUINT32(native.Get(),MF_MT_AUDIO_NUM_CHANNELS,3) <= 2,"invalid");
  Require(SUCCEEDED(MFCreateMediaType(&type)) &&
          SUCCEEDED(type->SetGUID(MF_MT_MAJOR_TYPE,MFMediaType_Audio)) &&
          SUCCEEDED(type->SetGUID(MF_MT_SUBTYPE,MFAudioFormat_PCM)) &&
          SUCCEEDED(type->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS,1)) &&
          SUCCEEDED(type->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE,16)) &&
          SUCCEEDED(type->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND,24000)) &&
          SUCCEEDED(reader->SetCurrentMediaType(stream,nullptr,type.Get())) &&
          SUCCEEDED(reader->GetCurrentMediaType(stream,&actual)) &&
          SUCCEEDED(actual->GetGUID(MF_MT_SUBTYPE,&codec)) && codec == MFAudioFormat_PCM &&
          MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_NUM_CHANNELS,0) == 1 &&
          MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_BITS_PER_SAMPLE,0) == 16 &&
          MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_SAMPLES_PER_SECOND,0) == 24000,"invalid");
  Bytes pcm;
  pcm.reserve(720000);
  for (int i = 0; ; ++i) {
    ComPtr<IMFSample> sample;
    DWORD flags = 0;
    Require(i < 16384 && SUCCEEDED(reader->ReadSample(stream,0,nullptr,&flags,nullptr,&sample)) &&
            !(flags & (MF_SOURCE_READERF_ERROR | MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED)),"invalid");
    if (sample) {
      ComPtr<IMFMediaBuffer> buffer;
      BYTE* bytes = nullptr;
      DWORD length = 0;
      Require(SUCCEEDED(sample->ConvertToContiguousBuffer(&buffer)) &&
              SUCCEEDED(buffer->Lock(&bytes,nullptr,&length)));
      bool valid = length <= 720000-pcm.size();
      if (valid && length) pcm.insert(pcm.end(),bytes,bytes+length);
      buffer->Unlock();
      Require(valid,"invalid");
    }
    if (flags & MF_SOURCE_READERF_ENDOFSTREAM) break;
  }
  Require(pcm.size() >= 48000 && pcm.size()%2 == 0,"invalid");
  double energy = 0;
  for (size_t i=0; i<pcm.size(); i+=2) {
    double v = static_cast<int16_t>(pcm[i] | pcm[i+1]<<8)/32768.0;
    energy += v*v;
  }
  Require(energy > pcm.size()*0.0000005,"invalid");
  return pcm;
}

// Both the runner and Lynx helpers read this single registry value. Keep
// it separate from the potentially multi-megabyte protected CSV.
CompanionAccess CompanionSettings(const std::string& owner,const bool* next) {
  constexpr wchar_t key[]=L"Software\\PHub\\Business\\Companion";
  Require(owner.empty() || (owner.size()==64 && owner.find_first_not_of("0123456789abcdef")==owner.npos),"invalid");
  const auto name=owner.empty() ? L"windows-guest-v1" : std::wstring(owner.begin(),owner.end());
  auto read=[&] {
    char data[33]{};
    DWORD size=sizeof(data);
    const auto status=RegGetValueW(HKEY_CURRENT_USER,key,name.c_str(),RRF_RT_REG_BINARY,nullptr,data,&size);
    if (status==ERROR_FILE_NOT_FOUND || status==ERROR_PATH_NOT_FOUND) return CompanionAccess::Read(owner,{});
    Require(status==ERROR_SUCCESS && size==sizeof(data),"storage_error");
    return CompanionAccess::Read(owner,std::string(data,size));
  };
  if (!next) return read();
  StoreLock guard;
  auto current=read();
  if (current.allowed==*next) return current;
  CompanionAccess updated{owner,Scope(),*next};
  const auto data=updated.Write();
  Require(RegSetKeyValueW(HKEY_CURRENT_USER,key,name.c_str(),REG_BINARY,data.data(),
                          static_cast<DWORD>(data.size()))==ERROR_SUCCESS,"storage_error");
  return updated;
}

Lexicon LexiconSettings(const std::string& owner, const std::string& action, bool enabled,
                        const std::vector<uint8_t>& csv) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".lexicon");
  const auto purpose = "lexicon:" + owner;
  auto state = Lexicon::Read(ReadProtected(path, purpose));
  if (action != "read") {
    state.Update(action, enabled, csv);
    WriteProtected(path, purpose, state.Write());
  }
  return state;
}

std::vector<Visit> Visits(const std::string& owner, const std::string& action, const std::string& target,
                          const std::string& progress) {
  StoreLock guard;
  const Path path(OwnerPrefix(owner).wstring() + L".visits");
  const auto purpose = "visits:" + owner;
  const auto data = ReadProtected(path, purpose);
  std::vector<Visit> items;
  if (!data.empty()) {
    Require(data.size() <= 65536);
    const auto rows = nlohmann::json::parse(data);
    Require(rows.is_array() && rows.size() <= 100);
    for (const auto& row : rows) {
      items.push_back({row.at("id").get<std::string>(), row.at("handle").get<std::string>(),
                       row.at("time").get<int64_t>()});
      if (row.contains("progress") && row.at("progress").is_string()) {
        auto frame = row.at("progress").get<std::string>();
        phub::RecentProgress value;
        if (phub::RecentProgress::Read(frame, value) && value.current >= 0)
          items.back().progress = std::move(frame);
      }
    }
  }
  if (action == "list") return items;
  phub::RecentProgress value;
  if (action == "progress" || !progress.empty()) Require(phub::RecentProgress::Read(progress, value), "invalid");
  const std::string frame = value.current < 0 ? "" : progress;
  if (action == "visit") {
    const auto now = std::chrono::system_clock::now().time_since_epoch();
    items.erase(std::remove_if(items.begin(), items.end(), [&](const Visit& item) {
      return item.id == target;
    }), items.end());
    items.insert(items.begin(), Visit{target, Scope(), std::chrono::duration_cast<std::chrono::milliseconds>(now).count(), frame});
    if (items.size() > 100) items.pop_back();
  } else {
    auto row = std::find_if(items.begin(), items.end(), [&](const Visit& item) { return item.handle == target; });
    Require(row != items.end(), "unavailable");
    if (action == "resolve") return {*row};
    if (action == "progress") {
      if (row->progress == frame) return items;
      row->progress = frame;
    } else {
      Require(action == "hide", "invalid");
      items.erase(row);
    }
  }
  auto output = nlohmann::json::array();
  for (const auto& item : items) {
    output.push_back({{"id", item.id}, {"handle", item.handle}, {"time", item.time}});
    if (!item.progress.empty()) output.back()["progress"] = item.progress;
  }
  WriteProtected(path, purpose, output.dump());
  return items;
}

std::string RecordVisit(const std::string& owner, const std::string& id, const std::string& progress) noexcept {
  try { return Visits(owner, "visit", id, progress).front().handle; } catch (...) { return {}; }
}

std::string ReadSession() {
  StoreLock guard;
  return ReadProtected(Directory() / L"session-v1.dat", "phub-session-v1");
}

void ReplaceSession(const std::string& text, const std::function<bool()>& current) {
  StoreLock guard;
  if (!current()) throw Failure{"account_changed"};
  const auto file = Directory() / L"session-v1.dat";
  if (text.empty()) {
    Require(DeleteFileW(file.c_str()) || GetLastError() == ERROR_FILE_NOT_FOUND);
  } else {
    WriteProtected(file, "phub-session-v1", text);
  }
}

Guest LoadGuest(const std::string& owner) {
  StoreLock guard;
  return ReadGuest(owner);
}

void UpdateGuest(const std::string& owner, const std::function<void(Guest&)>& change) {
  StoreLock guard;
  auto guest = ReadGuest(owner);
  change(guest);
  WriteProtected(ProfilePath(owner), "roles-v1:" + owner, guest.Write());
}

}  // namespace phub::local
