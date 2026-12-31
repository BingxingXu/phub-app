#include "../helpers/packages.h"
#include "runtime_manager.h"
#include "../helpers/image_studio_win.h"
#include "../helpers/recent_progress_win.h"

#include <windows.h>
#include "../helpers/pet_menu.h"
#include <bcrypt.h>
#include "../helpers/lynx_approval_win.h"
#include "../helpers/video_transfer.h"

#include <algorithm>
#include <array>
#include <utility>
#include <cstring>

#include "runtime_pins.h"
#ifdef PHUB_GODOT_BRIDGE
#include "../helpers/godot_status.h"
#include "../../../native/rig-runtime/rig.h"
#ifdef PHUB_GODOT_PILOT
#include "../helpers/godot_pilot.h"
#include "../helpers/godot_tasks.h"
#endif
#endif

namespace phub {
namespace {
struct Resource {
  std::wstring name;
  const char* digest;
};
enum class Channel { service, owner, storage, web, frames, scene, session, media };
struct Package {
  const char* id;
  const char* title;
  const char* description;
  const char* runtime;
  const wchar_t* executable;
  const char* digest;
  std::vector<Resource> resources;
  Channel channel;
  bool MediaConsent() const { return channel == Channel::media; }
};
const std::vector<Resource> lynx_resources = {
    {L"lynx.dll", PHUB_LYNX_DLL_PIN}, {L"lynx_core.js", PHUB_LYNX_JS_PIN},
    {L"lynx-data\\icudtl.dat", PHUB_LYNX_ICU_PIN}};
const Package importedPackage = {"local", "PHub", "", "lynx", L"PHubLocal.exe",
                                 PHUB_LOCAL_LYNX_PIN, lynx_resources, Channel::service};
const Package demoPackage = {packages::demo.id, packages::demo.title, "", "lynx",
                             L"PHubServiceDemo.exe", PHUB_SERVICE_DEMO_PIN, lynx_resources, Channel::service};
const std::vector<Package> catalog = [] {
  std::vector<Package> apps;
  for (const auto& game : packages::phaserGames)
    apps.push_back({game.id, game.title, "原生小游戏", "phaser", L"PHubPhaser.exe",
      PHUB_PHASER_PIN, {{L"phub_phaser.dll", PHUB_PHASER_DLL_PIN}}, Channel::frames});
  for (const auto& game : packages::webGames)
    apps.push_back({game.id, game.title, "网页小游戏", "webview", L"PHubWeb.exe",
      PHUB_WEB_PIN, {{L"WebView2Loader.dll", PHUB_WEB_LOADER_PIN}}, Channel::web});
  for (const auto& game : packages::godotGames) {
    const std::string id(game.id);
    const auto folder = L"godot\\" + std::wstring(id.begin(),id.end());
    apps.push_back({game.id, game.title, "Godot 小游戏", "godot", L"godot\\PHubGodot.exe",
      PHUB_GODOT_PIN, {{folder + L"\\game.pck", game.digest}, {L"godot\\PhubGame.gd", PHUB_GODOT_BRIDGE_PIN},
      {L"godot\\PhubRig.gdextension", PHUB_GODOT_EXTENSION_PIN}, {L"godot\\phub_rig_runtime.dll", PHUB_GODOT_DLL_PIN},
      {folder + L"\\override.cfg", game.configDigest}}, Channel::scene});
  }
  for (const auto& profile : packages::companionProfiles)
    apps.push_back({profile.app.id, profile.app.title, "游戏陪玩", "lynx", L"PHubLynx.exe",
                    PHUB_LYNX_PIN, lynx_resources, Channel::owner});
  for (const auto& profile : packages::tableProfiles)
    apps.push_back({profile.app.id, profile.app.title, "多人对局", "lynx", L"PHubSession.exe",
                  PHUB_SESSION_PIN, lynx_resources, Channel::session});
  for (const auto& profile : packages::mediaProfiles)
    apps.push_back({profile.app.id, profile.app.title, "视频播放 · 临时网络授权", "lynx", L"PHubMedia.exe",
                    PHUB_MEDIA_PIN, lynx_resources, Channel::media});
  for (const auto& profile : packages::storageProfiles)
    apps.push_back({profile.app.id, profile.app.title, "小程序 · 本地存储", "lynx", L"PHubStorage.exe",
                    PHUB_STORAGE_PIN, lynx_resources, Channel::storage});
  return apps;
}();

std::wstring Root() {
  std::array<wchar_t, 32768> buf{};
  const auto len = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
  if (!len || len >= buf.size()) return {};
  std::wstring path(buf.data(), len);
  return path.substr(0, path.find_last_of(L'\\') + 1);
}

bool Regular(const std::wstring& path) {
  DWORD parent = GetFileAttributesW(path.substr(0, path.find_last_of(L'\\')).c_str());
  if (parent == INVALID_FILE_ATTRIBUTES || (parent & FILE_ATTRIBUTE_REPARSE_POINT)) return false;
  DWORD attrs = GetFileAttributesW(path.c_str());
  return attrs != INVALID_FILE_ATTRIBUTES &&
         !(attrs & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT));
}

bool Present(const Package& app, const std::wstring& root) {
  return !root.empty() && *app.digest && Regular(root + app.executable) &&
         std::all_of(app.resources.begin(), app.resources.end(), [&](const Resource& resource) {
           return *resource.digest && Regular(root + resource.name);
         });
}

struct Handle {
  HANDLE value = nullptr;
  Handle() = default;
  Handle(const Handle&) = delete;
  Handle& operator=(const Handle&) = delete;
  ~Handle() { Reset(); }
  void Reset() {
    if (value && value != INVALID_HANDLE_VALUE) CloseHandle(value);
    value = nullptr;
  }
};

// Hash the file through a read-only, no-write/no-delete-shared handle. Hold
// the handle for the session to prevent a delayed load of a substituted pack.
bool Verify(Handle& file, const std::wstring& path, const char* digest) {
  file.value = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                           OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
  BY_HANDLE_FILE_INFORMATION info{};
  if (!GetFileInformationByHandle(file.value, &info) ||
      (info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) ||
      info.nFileSizeHigh || !info.nFileSizeLow || info.nFileSizeLow > 512 * 1024 * 1024) return false;
  BCRYPT_ALG_HANDLE alg = nullptr;
  BCRYPT_HASH_HANDLE hash = nullptr;
  if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) < 0) return false;
  bool ok = BCryptCreateHash(alg, &hash, nullptr, 0, nullptr, 0, 0) >= 0;
  std::array<unsigned char, 32768> bytes{};
  DWORD read = 0;
  while (ok) {
    ok = !!ReadFile(file.value, bytes.data(), static_cast<DWORD>(bytes.size()), &read, nullptr);
    if (!ok || !read) break;
    ok = BCryptHashData(hash, bytes.data(), read, 0) >= 0;
  }
  unsigned char result[32]{};
  if (ok) ok = BCryptFinishHash(hash, result, sizeof(result), 0) >= 0;
  if (hash) BCryptDestroyHash(hash);
  BCryptCloseAlgorithmProvider(alg, 0);
  if (!ok) return false;
  static constexpr char hex[] = "0123456789abcdef";
  std::string actual;
  for (auto byte : result) {
    actual += hex[byte >> 4];
    actual += hex[byte & 15];
  }
  return actual == digest;
}

struct Window {
  DWORD pid;
  HWND hwnd;
  bool mediaRoot;
};
BOOL CALLBACK FindWindowForPid(HWND hwnd, LPARAM data) {
  auto* window = reinterpret_cast<Window*>(data);
  DWORD pid = 0;
  GetWindowThreadProcessId(hwnd, &pid);
  if (pid == window->pid && IsWindowVisible(hwnd) && !GetWindow(hwnd, GW_OWNER) &&
      !(GetWindowLongPtrW(hwnd, GWL_EXSTYLE) & WS_EX_TOOLWINDOW)) {
    if (window->mediaRoot) {
      // Fullscreen moves the EVR child to a top-level STATIC. Commands must
      // still enter the original Lynx window procedure.
      wchar_t name[64]{};
      if (!GetClassNameW(hwnd,name,64) || wcscmp(name,L"PHub.Lynx.View")) return TRUE;
    }
    window->hwnd = hwnd;
    return FALSE;
  }
  return TRUE;
}

// No inherited session credentials, proxy overrides or loader search paths.
std::wstring Environment(HANDLE writer, HANDLE reader, HANDLE transfer, HANDLE service, HANDLE update, HANDLE progress, HANDLE studio,
                         HANDLE gameRead, HANDLE gameWrite) {
  std::wstring block;
  for (const auto* name : {L"APPDATA", L"LOCALAPPDATA", L"PHUB_GODOT_READ", L"PHUB_GODOT_WRITE", L"PHUB_OWNER_PIPE", L"PHUB_PROGRESS", L"PHUB_READY", L"PHUB_SERVICE", L"PHUB_STUDIO", L"PHUB_UPDATE", L"PHUB_VIDEO", L"ProgramData", L"SystemRoot",
                            L"TEMP", L"TMP", L"USERPROFILE", L"WINDIR"}) {
    if (wcscmp(name,L"PHUB_GODOT_READ")==0 || wcscmp(name,L"PHUB_GODOT_WRITE")==0) {
      HANDLE endpoint=wcscmp(name,L"PHUB_GODOT_READ")==0 ? gameRead : gameWrite;
      if (endpoint) block.append(name).append(L"=").append(std::to_wstring(reinterpret_cast<uintptr_t>(endpoint))).push_back(0);
      continue;
    }
    if (wcscmp(name, L"PHUB_OWNER_PIPE") == 0) {
      if (reader) block.append(L"PHUB_OWNER_PIPE=").append(std::to_wstring(reinterpret_cast<uintptr_t>(reader))).push_back(0);
      continue;
    }
    if (wcscmp(name, L"PHUB_STUDIO") == 0) {
      if (studio) block.append(L"PHUB_STUDIO=").append(std::to_wstring(reinterpret_cast<uintptr_t>(studio))).push_back(0);
      continue;
    }
    if (wcscmp(name, L"PHUB_PROGRESS") == 0) {
      if (progress) block.append(L"PHUB_PROGRESS=").append(std::to_wstring(reinterpret_cast<uintptr_t>(progress))).push_back(0);
      continue;
    }
    if (wcscmp(name,L"PHUB_SERVICE")==0) {
      if (service) block.append(L"PHUB_SERVICE=").append(std::to_wstring(reinterpret_cast<uintptr_t>(service))).push_back(0);
      continue;
    }
    if (wcscmp(name,L"PHUB_UPDATE")==0) {
      if (update) block.append(L"PHUB_UPDATE=").append(std::to_wstring(reinterpret_cast<uintptr_t>(update))).push_back(0);
      continue;
    }
    if (wcscmp(name, L"PHUB_VIDEO") == 0) {
      if (transfer) block.append(L"PHUB_VIDEO=").append(std::to_wstring(reinterpret_cast<uintptr_t>(transfer))).push_back(0);
      continue;
    }
    if (wcscmp(name, L"PHUB_READY") == 0) {
      if (writer) block.append(L"PHUB_READY=").append(std::to_wstring(reinterpret_cast<uintptr_t>(writer))).push_back(0);
      continue;
    }
    const DWORD size = GetEnvironmentVariableW(name, nullptr, 0);
    if (!size || size > 32768) continue;
    std::vector<wchar_t> data(size);
    if (GetEnvironmentVariableW(name, data.data(), size) + 1 != size) continue;
    block.append(name).append(L"=").append(data.data()).push_back(0);
  }
  block.push_back(0);
  return block;
}
}  // namespace

struct RuntimeManager::Task {
  Snapshot snapshot;
  int64_t activation = 0;
  Channel channel = Channel::service;
  Handle executable, job, process, signal;
  video::Transfer transfer;
  std::shared_ptr<StudioSlot> studioSlot = std::make_shared<StudioSlot>();
  bool agentOpen = false;
  phub::ProgressSlot progressSlot;
  std::string progress, visitHandle;
#ifdef PHUB_GODOT_BRIDGE
  // The Rust session borrows these handles. Destroy it before closing either
  // endpoint, including startup failure and account-switch unwinding.
  Handle fromGame, toGame;
  std::unique_ptr<void,decltype(&phub_godot_free)> transport{nullptr,phub_godot_free};
  GodotStatus orbit;
#ifdef PHUB_GODOT_PILOT
  std::unique_ptr<GodotPilot> pilot;
  std::shared_ptr<GodotTasks> sceneTasks;
#endif
  bool SendScene(const std::string& command) {
    return command.empty() || phub_godot_write(transport.get(),
        reinterpret_cast<const uint8_t*>(command.data()),command.size())==0;
  }
  bool DrainScene() {
#ifdef PHUB_GODOT_PILOT
    while (!sceneTasks->outgoing.empty()) {
      if (!SendScene(sceneTasks->outgoing.front())) return false;
      sceneTasks->outgoing.pop_front();
    }
#endif
    // Bound UI-thread dispatch. Rust owns buffering, partial frames and I/O.
    std::array<uint8_t,65536> packet;
    for (int count=0;count<32;++count) {
      const auto size=phub_godot_read(transport.get(),packet.data(),packet.size());
      if (size<0 || static_cast<size_t>(size)>packet.size()) return false;
      if (!size) break;
      const std::string line(reinterpret_cast<const char*>(packet.data()),static_cast<size_t>(size));
#ifdef PHUB_GODOT_PILOT
      if (line.compare(0,9,"PHUB_RIG ")==0) {
        if (!sceneTasks->Receive(line)) return false;
      } else if (!SendScene(pilot->Line(orbit,line))) return false;
#else
      if (!SendScene(orbit.Line(line))) return false;
#endif
    }
#ifdef PHUB_GODOT_PILOT
    return SendScene(pilot->Tick(WindowHandle(),orbit));
#else
    return true;
#endif
  }
#endif

  std::vector<std::unique_ptr<Handle>> resources;
  DWORD pid = 0;
  ULONGLONG deadline = 0;

  HWND WindowHandle(bool mediaRoot=false) const {
    if (!process.value || WaitForSingleObject(process.value, 0) != WAIT_TIMEOUT) return nullptr;
    Window match{pid, nullptr,mediaRoot};
    EnumWindows(FindWindowForPid, reinterpret_cast<LPARAM>(&match));
    return match.hwnd;
  }

  bool Start(const Package& app, const std::wstring& root, const std::string& owner, const std::string& selection,
             const std::vector<uint8_t>* binding=nullptr, std::string_view update={}) {
    channel = app.channel;
    const auto path = root + app.executable;
    if (!Verify(executable, path, app.digest)) return false;
    for (const auto& resource : app.resources) {
      auto file = std::make_unique<Handle>();
      if (!Verify(*file, root + resource.name, resource.digest)) return false;
      resources.push_back(std::move(file));
    }
    job.value = CreateJobObjectW(nullptr, nullptr);
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!job.value || !SetInformationJobObject(job.value, JobObjectExtendedLimitInformation,
                                                &limits, sizeof(limits))) return false;
    auto working = path.substr(0, path.find_last_of(L'\\'));
    std::wstring args = L"\"" + path + L"\"";
    const std::string id(app.id);
    const std::wstring package(id.begin(),id.end());
    if (channel == Channel::frames || channel == Channel::web || channel == Channel::storage || channel == Channel::media || channel == Channel::owner || channel == Channel::session) args += L" --app=" + package;
    if (channel == Channel::scene) {
#ifdef PHUB_GODOT_BRIDGE
#ifdef PHUB_GODOT_PILOT
      pilot=std::make_unique<GodotPilot>(owner,id,app.title);
      sceneTasks=std::make_shared<GodotTasks>();
#endif
      const auto script = working + L"\\PhubGame.gd";
      working += L"\\" + package;
      args += L" --main-pack \"" + working + L"\\game.pck\" --script \"" + script +
              L"\" --rendering-method gl_compatibility --max-fps 60 --disable-crash-handler";
#else
      return false;
#endif
    }
    STARTUPINFOEXW startup{};
    startup.StartupInfo.cb = sizeof(STARTUPINFOW);
    Handle writer, reader, service, gameRead, gameWrite;
    HANDLE inherited = nullptr, videoMap = nullptr;
    std::vector<unsigned char> attributes;
    DWORD flags = CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT;
#ifdef PHUB_GODOT_BRIDGE
    if (channel == Channel::scene) {
      // Only these two private endpoints reach the child. The engine's
      // stdout and stderr never enter the extension protocol.
      DWORD mode=PIPE_NOWAIT;
      if (!CreatePipe(&gameRead.value,&toGame.value,nullptr,65536) ||
          !CreatePipe(&fromGame.value,&gameWrite.value,nullptr,65536) ||
          !SetNamedPipeHandleState(toGame.value,&mode,nullptr,nullptr) ||
          !SetNamedPipeHandleState(gameWrite.value,&mode,nullptr,nullptr) ||
          !SetHandleInformation(gameRead.value,HANDLE_FLAG_INHERIT,HANDLE_FLAG_INHERIT) ||
          !SetHandleInformation(gameWrite.value,HANDLE_FLAG_INHERIT,HANDLE_FLAG_INHERIT)) return false;
      transport.reset(phub_godot_open(reinterpret_cast<uintptr_t>(fromGame.value),
                                     reinterpret_cast<uintptr_t>(toGame.value)));
      if (!transport) return false;
      inherited=gameRead.value;
    }
#endif
    if (channel == Channel::service) {
      const bool local = &app == &importedPackage;
      if (!binding || binding->size() > (local ? (130u << 20) : 2098176u)) return false;
      const DWORD capacity = local ? static_cast<DWORD>(binding->size()+4) : 2098180u;
      // Only the verified child inherits a read-only view. Neither script
      // bytes nor an account identifier enter the environment or argv.
      const auto size=static_cast<uint32_t>(binding->size());
      Handle memory;
      memory.value=CreateFileMappingW(INVALID_HANDLE_VALUE,nullptr,PAGE_READWRITE,0,capacity,nullptr);
      if (!memory.value) return false;
      auto p=static_cast<uint8_t*>(MapViewOfFile(memory.value,FILE_MAP_WRITE,0,0,capacity));
      if (!p) return false;
      std::memcpy(p,&size,sizeof(size));
      if (size) std::memcpy(p+sizeof(size),binding->data(),size);
      UnmapViewOfFile(p);
      if (!DuplicateHandle(GetCurrentProcess(),memory.value,GetCurrentProcess(),&service.value,
                           FILE_MAP_READ,TRUE,0)) return false;
      inherited=service.value;
    } else if (channel == Channel::frames) {
      // Only one end of a dedicated pipe may be inherited.
      if (!CreatePipe(&signal.value, &writer.value, nullptr, 0) ||
          !SetHandleInformation(writer.value, HANDLE_FLAG_INHERIT, HANDLE_FLAG_INHERIT)) return false;
      inherited = writer.value;
    } else if (app.MediaConsent() || channel == Channel::session || ((channel == Channel::owner || channel == Channel::web || channel == Channel::storage) && !owner.empty())) {
      std::string data = owner.empty() ? std::string(64,'-') : owner;
      if (data.size() != 64) return false;
      if (app.MediaConsent()) {
        videoMap = transfer.Create();
        if (!videoMap) return false;
        unsigned char epoch[16];
        if (BCryptGenRandom(nullptr, epoch, sizeof(epoch), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0) return false;
        for (auto c : epoch) {
          data += "0123456789abcdef"[c >> 4];
          data += "0123456789abcdef"[c & 15];
        }
      }
      if (channel == Channel::session) data += selection.empty() ? std::string(32,'-') : selection;
      Handle output;
      DWORD written = 0;
      if (!CreatePipe(&reader.value, &output.value, nullptr, 0) ||
          !SetHandleInformation(reader.value, HANDLE_FLAG_INHERIT, HANDLE_FLAG_INHERIT) ||
          !WriteFile(output.value, data.data(), static_cast<DWORD>(data.size()), &written, nullptr) || written != data.size()) return false;
      inherited = reader.value;
    }
    Handle script;
    Handle progressMap;
    Handle studioMap;
    HANDLE handles[5]{};
    size_t count = 0;
    if (channel == Channel::frames || channel == Channel::storage || channel == Channel::session ||
        channel == Channel::media || channel == Channel::owner || channel == Channel::web) {
      SECURITY_ATTRIBUTES security{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
      progressMap.value = CreateFileMappingW(INVALID_HANDLE_VALUE, &security, PAGE_READWRITE, 0, 8, nullptr);
      if (progressMap.value && progressSlot.Attach(progressMap.value)) handles[count++] = progressMap.value;
      else progressMap.Reset();
    }
    if (!std::strcmp(app.runtime, "lynx") && !snapshot.entry.empty() && !snapshot.session.empty()) {
      SECURITY_ATTRIBUTES security{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
      studioMap.value = CreateFileMappingW(INVALID_HANDLE_VALUE,&security,PAGE_READWRITE,0,StudioSlot::capacity,nullptr);
      if (studioMap.value && studioSlot->Attach(studioMap.value)) handles[count++] = studioMap.value;
      else studioMap.Reset();
    }
    if (inherited) handles[count++] = inherited;
    if (HANDLE extra = videoMap ? videoMap : gameWrite.value) handles[count++] = extra;
    if (!update.empty()) {
      if ((channel != Channel::storage && channel != Channel::owner && channel != Channel::session &&
           channel != Channel::media && channel != Channel::web) || !approval::CreateUpdate(update,script.value)) return false;
      handles[count++] = script.value;
    }
    if (count) {
      SIZE_T size = 0;
      InitializeProcThreadAttributeList(nullptr, 1, 0, &size);
      attributes.resize(size);
      startup.lpAttributeList = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attributes.data());
      if (!InitializeProcThreadAttributeList(startup.lpAttributeList, 1, 0, &size)) return false;
      if (!UpdateProcThreadAttribute(startup.lpAttributeList, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                                     handles, count * sizeof(HANDLE), nullptr, nullptr)) {
        DeleteProcThreadAttributeList(startup.lpAttributeList);
        return false;
      }
      startup.StartupInfo.cb = sizeof(startup);
      flags |= EXTENDED_STARTUPINFO_PRESENT;
    }
    auto environment = Environment(writer.value, reader.value, videoMap, service.value, script.value, progressMap.value, studioMap.value,
                                   gameRead.value, gameWrite.value);
    PROCESS_INFORMATION child{};
    const BOOL created = CreateProcessW(path.c_str(), args.data(), nullptr, nullptr, count != 0,
        flags, environment.data(), working.c_str(), &startup.StartupInfo, &child);
    if (videoMap) SetHandleInformation(videoMap, HANDLE_FLAG_INHERIT, 0);
    if (startup.lpAttributeList) DeleteProcThreadAttributeList(startup.lpAttributeList);
    if (!created) return false;
    process.value = child.hProcess;
    pid = child.dwProcessId;
    bool ok = AssignProcessToJobObject(job.value, process.value) &&
              ResumeThread(child.hThread) != static_cast<DWORD>(-1);
    CloseHandle(child.hThread);
    if (!ok) TerminateProcess(process.value, 1);
    deadline = GetTickCount64() + 30000;
    return ok;
  }

  bool Control(bool close) {
    if (!process.value) return false;
    HWND hwnd = WindowHandle();
    if (!close) {
      if (snapshot.state == "closing") return false;
      if (!hwnd) return snapshot.state == "opening";
      ShowWindowAsync(hwnd, SW_RESTORE);
      return !!SetForegroundWindow(hwnd);
    }
    if (snapshot.state == "closing") return true;
    if (hwnd && channel != Channel::media) {
      if (!PostMessageW(hwnd, WM_CLOSE, 0, 0)) return false;
    } else if (!TerminateJobObject(job.value, 0) && WaitForSingleObject(process.value, 0) != WAIT_OBJECT_0) {
      return false;
    }
#ifdef PHUB_GODOT_PILOT
    pilot.reset();
    sceneTasks.reset();
#endif
    snapshot.state = "closing";
    deadline = GetTickCount64() + 4000;
    return true;
  }

  bool Ready() {
    if (!WindowHandle()) return false;
#ifdef PHUB_GODOT_BRIDGE
    if (channel==Channel::scene) return transport && orbit.Ready();
#endif
    if (!signal.value) return true;
    DWORD available = 0, received = 0;
    char token = 0;
    return PeekNamedPipe(signal.value, nullptr, 0, nullptr, &available, nullptr) && available &&
           ReadFile(signal.value, &token, 1, &received, nullptr) && received == 1 && token == 'R';
  }

  bool Poll() {
    if (!process.value) return false;
    const bool closing = snapshot.state == "closing";
    if (WaitForSingleObject(process.value, 0) == WAIT_OBJECT_0) {
      DWORD code = 1;
      GetExitCodeProcess(process.value, &code);
      snapshot.state = closing || (!code && snapshot.state != "opening") ? "closed" : "failed";
      if (snapshot.state == "failed") snapshot.error = code == 65 ? "webview2_missing" : "runtime_failed";
      process.Reset();
      job.Reset();
      executable.Reset();
      resources.clear();
      signal.Reset();
#ifdef PHUB_GODOT_BRIDGE
      transport.reset();
      fromGame.Reset();
      toGame.Reset();
#ifdef PHUB_GODOT_PILOT
      pilot.reset();
      sceneTasks.reset();
#endif
      orbit=GodotStatus{};
#endif
      return true;
    }
#ifdef PHUB_GODOT_BRIDGE
    if (transport && !closing && !DrainScene()) {
#ifdef PHUB_GODOT_PILOT
      pilot.reset();
      sceneTasks.reset();
#endif
      transport.reset();
      TerminateJobObject(job.value,1);
      return false;
    }
#endif
    if (snapshot.state == "opening" && Ready()) {
      signal.Reset();
      snapshot.state = "ready";
    } else if (snapshot.state == "ready" || snapshot.state == "background") {
      const HWND hwnd = WindowHandle();
      const bool active = hwnd && !IsIconic(hwnd) && GetForegroundWindow() == hwnd;
      if (active == (snapshot.state == "ready")) return false;
      snapshot.state = active ? "ready" : "background";
    } else if ((closing || snapshot.state == "opening") && GetTickCount64() >= deadline) {
      TerminateJobObject(job.value, 1);
      return false;
    } else {
      return false;
    }
    return true;
  }
};

RuntimeManager::RuntimeManager() = default;
RuntimeManager::~RuntimeManager() = default;

void RuntimeManager::ChangeOwner(const std::string& owner) {
  if (owner == owner_) return;
  // Dropping the last job handle terminates each old process, including its children.
  demo_.reset();
  if (onRigClose) {
    for (auto& t:imports_) if (t->agentOpen) onRigClose(t->snapshot.session);
    for (auto& t:tasks_) if (t->agentOpen) onRigClose(t->snapshot.session);
  }
  imports_.clear();
  tasks_.clear();
  owner_ = owner;
}

bool RuntimeManager::OpenLocal(const std::vector<uint8_t>& bytes,const std::string& id) {
  if (!PHUB_LOCAL_LYNX_PIN[0] || bytes.size() < 12) return false;
  for (auto it = imports_.begin(); it != imports_.end();) {
    if (WaitForSingleObject((*it)->process.value,0) == WAIT_OBJECT_0) {
      if ((*it)->agentOpen && onRigClose) onRigClose((*it)->snapshot.session);
      it = imports_.erase(it);
    }
    else ++it;
  }
  auto task = std::make_unique<Task>();
  task->snapshot.entry=id;
  task->snapshot.session="import-"+std::to_string(++generation_);
  if (!task->Start(importedPackage,Root(),{},{},&bytes)) return false;
  imports_.push_back(std::move(task));
  return true;
}

bool RuntimeManager::DemoAvailable() const {
  return *demoPackage.id && PHUB_SERVICE_DEMO_PIN[0] && Present(demoPackage, Root());
}

void RuntimeManager::CloseDemo() { demo_.reset(); }

bool RuntimeManager::OpenDemo(const std::vector<uint8_t>& binding) {
  if (!DemoAvailable()) return false;
  if (demo_ && WaitForSingleObject(demo_->process.value, 0) != WAIT_OBJECT_0) return false;
  auto task = std::make_unique<Task>();
  task->snapshot.entry = demoPackage.id;
  if (!task->Start(demoPackage, Root(), {}, {}, &binding)) return false;
  demo_ = std::move(task);
  return true;
}

std::vector<Entry> RuntimeManager::Catalog() const {
  const auto root = Root();
  std::vector<Entry> entries;
  for (const auto& app : catalog) {
    if (!*app.id || (app.MediaConsent() && !Present(app,root))) continue;
    entries.push_back({app.id, app.title, app.description, app.runtime,
                       Present(app, root) ? "" : "此版本未安装对应的原生运行器", app.MediaConsent()});
  }
  return entries;
}

std::vector<video::Record*> RuntimeManager::VideoStatus() const {
  std::vector<Task*> live;
  for (const auto& task : tasks_) {
    if (task->channel == Channel::media && task->snapshot.state != "closing" &&
        task->process.value && WaitForSingleObject(task->process.value, 0) == WAIT_TIMEOUT)
      live.push_back(task.get());
  }
  std::sort(live.begin(), live.end(), [](const Task* a,const Task* b) {
    return a->activation > b->activation;
  });
  std::vector<video::Record*> records;
  for (auto* task : live) records.push_back(task->transfer.View());
  return records;
}

void RuntimeManager::ActivateMedia(const Task& task) {
  if (task.channel!=Channel::media || activeMedia_==task.snapshot.generation) return;
  activeMedia_=task.snapshot.generation;
  ++mediaEpoch_;
}

video::PlaybackReply RuntimeManager::VideoControl(const std::string& owner,video::PlaybackRequest request) {
  if (owner_!=owner) return {};
  Task* active=nullptr;
  for (const auto& task:tasks_) {
    if (task->channel!=Channel::media || task->snapshot.state=="closing" ||
        !task->process.value || WaitForSingleObject(task->process.value,0)!=WAIT_TIMEOUT) continue;
    if (!active || active->activation<task->activation) active=task.get();
  }
  if (!active || active->snapshot.state=="opening") return {};
  ActivateMedia(*active);
  request.epoch=mediaEpoch_;
  return active->transfer.Exchange(active->WindowHandle(true),request);
}

std::vector<Snapshot> RuntimeManager::Sessions() const {
  std::vector<Snapshot> result;
  for (const auto& task : tasks_) result.push_back(task->snapshot);
  return result;
}

const Snapshot* RuntimeManager::Open(const std::string& id, const std::string& selection, bool mediaApproved) {
  if (id.empty()) return nullptr;
  if (!selection.empty() && (selection.size() != 32 ||
      selection.find_first_not_of("0123456789abcdef") != std::string::npos)) return nullptr;
  const auto root = Root();
  for (const auto& app : catalog) {
    if (!selection.empty() && app.channel != Channel::session) continue;
    if (id != app.id || app.MediaConsent() != mediaApproved || !Present(app, root)) continue;
    auto old = std::find_if(tasks_.begin(), tasks_.end(),
                            [&](auto& task) { return task->snapshot.entry == id; });
    if (old != tasks_.end() && (*old)->process.value) {
      if (!selection.empty() || (*old)->snapshot.state == "closing") return nullptr;
      if ((*old)->Control(false)) {
        (*old)->activation = (*old)->snapshot.seq = ++sequence_;
        ActivateMedia(**old);
        if (onVisit && (*old)->snapshot.state == "ready") (*old)->visitHandle = onVisit(owner_, id, (*old)->progress);
      }
      return &(*old)->snapshot;
    }
    if (!selection.empty() && (!resumeGame || !resumeGame(owner_, packages::GameHandle(id,selection)))) return nullptr;
    std::string update;
    if (prepareCopy && !prepareCopy(owner_,id,update)) return nullptr;
    auto task = std::make_unique<Task>();
    auto& state = task->snapshot;
    state.entry = id;
    state.generation = ++generation_;
    state.session = id + "-" + std::to_string(state.generation);
    state.state = "opening";
    task->activation = state.seq = ++sequence_;
    if (!task->Start(app, root, owner_, selection, nullptr, update)) return nullptr;
    ActivateMedia(*task);
    if (old == tasks_.end()) tasks_.push_back(std::move(task));
    else {
      if ((*old)->agentOpen && onRigClose) onRigClose((*old)->snapshot.session);
      *old = std::move(task);
    }
    return &state;
  }
  return nullptr;
}

bool RuntimeManager::Control(const std::string& session, int64_t generation, bool close) {
  for (const auto& task : tasks_) {
    if (task->snapshot.session == session && task->snapshot.generation == generation) {
      if (!task->Control(close)) return false;
      if (close && task->agentOpen && onRigClose) {
        onRigClose(task->snapshot.session);
        task->agentOpen=false;
      }
      task->snapshot.seq = ++sequence_;
      if (!close) { task->activation = task->snapshot.seq; ActivateMedia(*task); }
      if (!close && onVisit && task->snapshot.state == "ready") task->visitHandle = onVisit(owner_, task->snapshot.entry, task->progress);
      return true;
    }
  }
  return false;
}

bool RuntimeManager::Poll() {
  // Account validation can replace both task lists. Dispatch after traversal.
  std::vector<std::function<void()>> requests;
  auto studio = [this, &requests](Task& task) {
    if (!task.process.value || WaitForSingleObject(task.process.value,0)!=WAIT_TIMEOUT || task.snapshot.state=="closing") {
      if (task.agentOpen && onRigClose) onRigClose(task.snapshot.session);
      task.agentOpen=false;
      return;
    }
    auto payload = task.studioSlot->Take();
    if (payload.empty()) return;
    DWORD pid = 0;
    GetWindowThreadProcessId(GetForegroundWindow(), &pid);
    if (payload.front()=='3') {
      auto split=payload.find(' ');
      if (split<2 || split>11 || payload.size()-split-1>65536) return;
      const auto prefix=payload.substr(1,split);
      std::weak_ptr<StudioSlot> slot=task.studioSlot;
      auto reply=[slot,prefix](std::string value) {
        if (value.size()>96000) value=R"({"ok":false,"error":"too_large"})";
        if (auto peer=slot.lock()) peer->Respond(prefix+value);
      };
      const bool foreground = pid && pid == GetProcessId(task.process.value);
      if (!onRig || (!foreground && !task.agentOpen)) return reply(R"({"ok":false,"error":"background"})");
      task.agentOpen=true;
      requests.emplace_back([this,slot,app=task.snapshot.entry,session=task.snapshot.session,
                             raw=payload.substr(split+1),foreground,reply=std::move(reply)] {
        if (!slot.expired() && onRig) onRig(app,session,raw,foreground,reply);
      });
    } else if (onStudio && pid && pid == GetProcessId(task.process.value)) onStudio(payload);
  };
  for (auto& task : imports_) studio(*task);
  bool changed = false;
  for (auto& task : tasks_) {
    studio(*task);
    const bool moved = task->Poll();
    if (moved && !task->process.value) {
      if (task->agentOpen && onRigClose) onRigClose(task->snapshot.session);
      task->agentOpen=false;
      task->studioSlot.reset();
    }
#ifdef PHUB_GODOT_PILOT
    if (task->sceneTasks && task->orbit.Ready() && !task->sceneTasks->incoming.empty()) {
      auto& queue=task->sceneTasks->incoming;
      auto item=std::move(queue.front());
      queue.pop_front();
      task->agentOpen=true;
      std::weak_ptr<GodotTasks> weak=task->sceneTasks;
      requests.emplace_back([this,weak,item=std::move(item),hwnd=task->WindowHandle(),pid=task->pid,
                             app=task->snapshot.entry,instance=task->snapshot.session] {
        using Consent=GodotTasks::Consent;
        auto page=weak.lock();
        if (!page) return;
        const auto foreground=[hwnd,pid] {
          DWORD current=0;
          return hwnd && GetWindowThreadProcessId(hwnd,&current) && current==pid &&
                 GetForegroundWindow()==hwnd && !IsIconic(hwnd) && IsWindowVisible(hwnd);
        };
        if (item.raw=="authorizeAgent") {
          if (!foreground()) return page->Respond(item.id,{{"ok",false},{"error","background"}});
          if (page->consent==Consent::none) {
            page->consent=Consent::asking;
            // MessageBox pumps window messages. Do not retain the task or
            // let a response authorize a replacement process.
            page.reset();
            int answer=MessageBoxW(hwnd,L"游戏可保存自己的 Skill 和文件，向模型发送任务、工具结果和所选素材，"
                L"接收回答和图片。可能调用游戏工具、已开启的搜索及生图服务并多次扣费。关闭游戏后授权失效。",
                L"允许此游戏在本次使用 AI 工具？",MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION);
            page=weak.lock();
            if (!page) return;
            page->consent=(answer==IDYES && foreground()) ? Consent::granted : Consent::denied;
          }
          return page->Respond(item.id,{{"ok",true},{"granted",page->consent==Consent::granted}});
        }
        if (page->consent!=Consent::granted || item.raw.compare(0,3,"v3:")!=0 || !onRig)
          return page->Respond(item.id,{{"ok",false},{"error","denied"}});
        onRig(app,instance,item.raw.substr(3),foreground(),[weak,id=item.id](std::string value) {
          if (auto target=weak.lock()) target->Respond(id,nlohmann::json::parse(value,nullptr,false));
        });
      });
    }
#endif
    if (onPet && task->snapshot.state == "ready") {
      if (HWND window = task->WindowHandle()) {
        const auto id = reinterpret_cast<UINT_PTR>(RemovePropW(window, pet::kRequest));
        if (pet::IsCommand(id)) onPet(static_cast<unsigned>(id));
      }
    }
    phub::RecentProgress value;
    bool received = task->progressSlot.Take(value);
#ifdef PHUB_GODOT_BRIDGE
    if (task->channel == Channel::scene) received = task->orbit.TakeProgress(value);
#endif
    if (received && task->progress != value.Text()) {
      task->progress = value.Text();
      if (onProgress && !task->visitHandle.empty() && !(moved && task->snapshot.state == "ready"))
        onProgress(owner_, task->visitHandle, task->progress);
    }
    if (moved) {
      if (task->channel==Channel::media && task->snapshot.state=="ready") {
        task->activation=sequence_+1;
        ActivateMedia(*task);
      }
      if (onVisit && task->snapshot.state == "ready") task->visitHandle = onVisit(owner_, task->snapshot.entry, task->progress);
      task->snapshot.seq = ++sequence_;
      changed = true;
    }
  }
  for (auto& request : requests) request();
  return changed;
}

bool RuntimeManager::Active() const {
  for (const auto& task : imports_) {
    if (task->process.value && WaitForSingleObject(task->process.value,0)==WAIT_TIMEOUT) return true;
  }
  return std::any_of(tasks_.begin(), tasks_.end(), [](const auto& t) { return t->process.value; });
}
}  // namespace phub
