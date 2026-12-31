#include <windows.h>
#include "../pet_menu.h"
#include "../image_studio_win.h"
#include "../recent_progress_win.h"
#include <dwmapi.h>
#include <shobjidl.h>
#include <shellapi.h>

#include <atomic>
#include <future>
#include <mutex>
#include <cstring>
#include <filesystem>
#include <memory>
#include <string>
#include <vector>

#include "lynx_env.h"
#include "lynx_view.h"
#ifdef USE_WEAK_SUFFIX_NAPI
#include "third_party/weak-node-api/headers/weak_napi_defines.h"
#endif
#include "lifecycle.h"
#include "../packages.h"
#ifdef PHUB_LYNX_PILOT
#include "pilot.h"
#include "../web_store.h"
#endif
#ifdef PHUB_LYNX_STORAGE
#include "template_storage.h"
#endif
#if defined(PHUB_LYNX_UPDATES)
#include "../lynx_approval_win.h"
#endif
#ifdef PHUB_WINDOWS_MEDIA
#include "video.h"
#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
#include <future>
#include <algorithm>
#include "../web_store.h"
#include "../media/package_grant.h"
#ifdef PHUB_IMPORTED
#include "installed.h"
#else
#include "package_manifest.h"
#endif
#include "covers.h"
#endif
#endif

#ifdef PHUB_SERVICE_DEMO
#include "../../../native/services/desktop_demo.h"
#endif

namespace {
using namespace phub::lynx_host;
using namespace lynx::pub;
constexpr UINT kSignal = WM_APP + 51;
constexpr UINT_PTR kStartup = 1;
constexpr wchar_t kClass[] = L"PHub.Lynx.View";
constexpr bool kGame = PHUB_LYNX_GAME != 0;

// One top-level window, view and module per helper process. Only the UI
// thread touches the view. The NAPI callback can run on Lynx's JS thread.
std::atomic<HWND> window{nullptr};
std::atomic<unsigned> pending{0};
bool minimized = false;
std::unique_ptr<LynxView> view;
#ifdef PHUB_MEDIA_PREVIEW
constexpr UINT_PTR kPageTool=0x5741;
#endif
#ifdef PHUB_SESSION_RELEASE
constexpr bool kSession = true;
#else
constexpr bool kSession = false;
#endif
#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
constexpr bool kMedia = true;
#ifdef PHUB_IMPORTED
InstalledPackage installed;
#else
std::string mediaOwner, mediaEpoch;
#endif
#else
constexpr bool kMedia = false;
#endif
#ifdef PHUB_SERVICE_DEMO
constexpr bool kDemo = true;
#else
constexpr bool kDemo = false;
#endif
namespace packages=phub::packages;
#ifndef PHUB_IMPORTED
WORD resourceId = 101;
#endif
auto app=kDemo ? packages::demo : kMedia ? packages::Template{} :
                   (kSession || kGame) ? packages::Template{} : packages::settings;
Lifecycle lifecycle(kGame, kSession || kMedia || kDemo);
#ifdef PHUB_LYNX_PILOT
Pilot pilot;
#endif
#ifdef PHUB_LYNX_STORAGE
TemplateStorage settings;
#endif
#ifdef PHUB_WINDOWS_MEDIA
// Each process owns a single window and its revocable network grant.
phub::lynx_host::Media media;
#endif
void Notify(Signal value) {
  pending.fetch_or(value);
  if (HWND target = window.load()) PostMessageW(target, kSignal, 0, 0);
}

struct Client final : LynxViewClient {
  void OnLoadSuccess() override { Notify(loaded); }
  void OnFirstScreen() override { Notify(painted); }
  void OnReceivedError(int, const char*) override { Notify(failed); }
};

constexpr char denied[] = R"({"ok":false,"error":{"code":"unavailable","message":"Unavailable in this offline window"}})";
struct Method {
  const char* name;
  size_t argc;
  const char* reply;
  Signal marker = static_cast<Signal>(0);
};
#ifdef PHUB_LYNX_PILOT
constexpr Method session{"agentSession", 3, denied};
constexpr Method play{"agentPlay", 2, denied};
constexpr Method companion{"agentCompanion", 3, denied};
#endif
phub::StudioSlot studioSlot;
std::atomic<int> rigConsent{0}, agentConsent{0};
std::future<void> agentWait;
std::mutex agentLock;
std::atomic<unsigned> agentSequence{0};
constexpr Method rigTask{"rig", 2, denied};
constexpr Method openStudio{"openImageStudio", 2, denied};
phub::ProgressSlot progressSlot;
constexpr Method recentProgress{"recentProgress", 2, denied};
constexpr Method gameIntro{"gameIntro", 2, "off", intro};
constexpr Method color{"setNavigationBarColor", 3, R"({"ok":true})", navigation};
constexpr Method read{"storageGet", 2, R"({"ok":true,"value":null})", storage};
constexpr Method page{"pageCapability", 3, R"({"ok":true,"active":false})"};
constexpr Method permission{"showPermissions", 1, denied};
#ifdef PHUB_LYNX_STORAGE
constexpr Method saveValue{"storageSet", 3, denied};
constexpr Method removeValue{"storageRemove", 2, denied};
constexpr Method clearValues{"storageClear", 1, denied};
constexpr Method listValues{"storageInfo", 1, denied};

std::string StorageCall(napi_env env, const Method& method, napi_value* args) {
  try {
    std::vector<std::string> values;
    for (size_t i = 0; i + 1 < method.argc; ++i) {
      size_t size = 0;
      if (napi_get_value_string_utf8(env, args[i], nullptr, 0, &size) != napi_ok)
        return TemplateStorage::Error(i ? "invalid_value" : "invalid_key");
      if (size > (i ? 65536u : 512u))
        return TemplateStorage::Error(i ? "value_too_large" : "invalid_key");
      std::vector<char> buffer(size + 1);
      size_t used = 0;
      if (napi_get_value_string_utf8(env, args[i], buffer.data(), buffer.size(), &used) != napi_ok || used != size)
        return TemplateStorage::Error("invalid_argument");
      values.emplace_back(buffer.data(), size);
    }
    return settings.Invoke(window.load(), method.name, values);
  } catch (...) { return TemplateStorage::Error("storage_error"); }
}
#endif
constexpr Method authorize{"authorizeService", 2, denied};
constexpr Method net{"getNetworkSupport", 1, R"({"ok":true,"capabilities":{}})"};
constexpr Method video{"getVideoSupport", 1, denied};
constexpr Method create{"createNetworkSession", 3, denied};
constexpr Method clear{"clearNetworkSession", 2, denied};
constexpr Method request{"request", 2, denied};
constexpr Method options{"requestWithOptions", 3, denied};
constexpr Method cancel{"cancelRequest", 2, denied};

void DeliverMedia(napi_env env, napi_value callback, void*, void* data) {
  std::unique_ptr<std::string> frame(static_cast<std::string*>(data));
  if (!env || !callback || !frame || !window.load()) return;
  napi_handle_scope scope{};
  if (napi_open_handle_scope(env,&scope)!=napi_ok) return;
  napi_value receiver{},arg{};
  if (napi_get_global(env,&receiver)==napi_ok &&
      napi_create_string_utf8(env,frame->data(),frame->size(),&arg)==napi_ok)
    napi_call_function(env,receiver,callback,1,&arg,nullptr);
  napi_close_handle_scope(env,scope);
}
// One outstanding IPC exchange per JS client. The ID discards replies
// arriving after a timeout. No window or JS thread blocks on the host.
bool SubmitRig(napi_env env,napi_value callback,const std::string& json) {
  std::lock_guard<std::mutex> guard(agentLock);
  if (agentWait.valid() && agentWait.wait_for(std::chrono::milliseconds(2))!=std::future_status::ready) return false;
  napi_threadsafe_function fn{};
  napi_value name{};
  if (napi_create_string_utf8(env,"PHubRig",NAPI_AUTO_LENGTH,&name)!=napi_ok ||
      napi_create_threadsafe_function(env,callback,nullptr,name,1,1,nullptr,nullptr,nullptr,DeliverMedia,&fn)!=napi_ok) return false;
  const auto prefix=std::to_string(++agentSequence)+" ";
  const auto packet="3"+prefix+json;
  if (!studioSlot.Send(packet.data(),packet.size())) {
    napi_release_threadsafe_function(fn,napi_tsfn_abort);
    return false;
  }
  try {
    agentWait=std::async(std::launch::async,[fn,prefix] {
      auto result=std::make_unique<std::string>(R"({"ok":false,"error":"timeout"})");
      const auto deadline=GetTickCount64()+14000;
      while (window.load() && GetTickCount64()<deadline) {
        auto frame=studioSlot.ReadReply();
        if (frame.compare(0,prefix.size(),prefix)==0) { *result=frame.substr(prefix.size()); break; }
        Sleep(5);
      }
      auto status=napi_call_threadsafe_function(fn,result.get(),napi_tsfn_nonblocking);
      if (status==napi_ok) result.release();
      if (status!=napi_closing) napi_release_threadsafe_function(fn,napi_tsfn_release);
    });
    return true;
  } catch (...) {
    napi_release_threadsafe_function(fn,napi_tsfn_abort);
    return false;
  }
}

#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
constexpr Method prepareCover{"prepareImage", 3, denied};
constexpr Method releaseCover{"releaseImage", 2, denied};
std::shared_ptr<CoverImages> covers;
// Each operation returns on the originating JS thread. Keep network I/O off
// the view and JS threads, and retain workers only until completion.
std::mutex requestLock;
std::vector<std::future<void>> requests;
bool MediaRequest(napi_env env, const Method& method, napi_value* args) {
  std::vector<std::string> values;
  for (size_t i=0;i+1<method.argc;++i) {
    size_t size=0,used=0;
    if (napi_get_value_string_utf8(env,args[i],nullptr,0,&size)!=napi_ok || size>(i ? 1048576u : 8192u)) return false;
    std::vector<char> bytes(size+1);
    if (napi_get_value_string_utf8(env,args[i],bytes.data(),bytes.size(),&used)!=napi_ok || used!=size) return false;
    values.emplace_back(bytes.data(),used);
  }
  std::lock_guard<std::mutex> guard(requestLock);
  requests.erase(std::remove_if(requests.begin(),requests.end(),[](auto& f){
    return f.wait_for(std::chrono::seconds(0))==std::future_status::ready;
  }),requests.end());
  if (!window.load() || requests.size()>=12) return false;
  napi_threadsafe_function fn{};
  napi_value name{};
  if (napi_create_string_utf8(env,"PHubMedia",NAPI_AUTO_LENGTH,&name)!=napi_ok ||
      napi_create_threadsafe_function(env,args[method.argc-1],nullptr,name,1,1,nullptr,nullptr,
                                      nullptr,DeliverMedia,&fn)!=napi_ok) return false;
  try {
    requests.emplace_back(std::async(std::launch::async,[bridge=media.bridge,op=method.name,values=std::move(values),fn]{
      const bool image=std::strcmp(op,"prepareImage")==0 || std::strcmp(op,"releaseImage")==0;
      auto result=std::make_unique<std::string>(image ? covers->Invoke(*bridge,op,values) : bridge->Invoke(op,values));
      const auto status=napi_call_threadsafe_function(fn,result.get(),napi_tsfn_nonblocking);
      if (status==napi_ok) result.release();
      if (status!=napi_closing) napi_release_threadsafe_function(fn,napi_tsfn_release);
    }));
  } catch (...) {
    napi_release_threadsafe_function(fn,napi_tsfn_abort);
    return false;
  }
  return true;
}
#endif

template<const Method& method>
napi_value Dispatch(napi_env env, napi_callback_info info) {
  napi_value args[method.argc + 1]{}, receiver{}, response{};
  size_t count = method.argc + 1;
  if (!window.load() ||
      napi_get_cb_info(env, info, &count, args, &receiver, nullptr) != napi_ok ||
      count != method.argc) return nullptr;
  std::string result = method.reply;
  if constexpr (&method == &openStudio || &method == &rigTask) {
    size_t size = 0, used = 0;
    const HWND target = window.load();
    if (target &&
        napi_get_value_string_utf8(env,args[0],nullptr,0,&size) == napi_ok && size && size <= 65539) {
      std::vector<char> bytes(size+1);
      if (napi_get_value_string_utf8(env,args[0],bytes.data(),bytes.size(),&used) == napi_ok &&
          used == size) {
        constexpr bool rig = &method == &rigTask;
        const std::string raw(bytes.data(),size);
        // The parent also verifies the foreground PID and permits only pending
        // task traffic while the child is in the background.
        if ((target != GetForegroundWindow() || IsIconic(target)) &&
            !(rig && raw.compare(0,3,"v3:")==0 && agentConsent==1)) {
          result=R"({"ok":false,"error":"background"})";
        } else if (rig && raw == "authorizeAgent") {
          int expected = 0;
          if (agentConsent.compare_exchange_strong(expected,-1)) {
            int choice=MessageBoxW(target,L"应用可保存自己的 Skill 和文件，向模型发送任务、工具结果和所选素材，接收回答和图片。可能调用应用工具、已开启的搜索及生图服务并多次扣费。关闭应用后授权失效。",
                L"允许此应用在本次使用 AI 工具？",MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION);
            agentConsent = choice == IDYES && window.load() == target && GetForegroundWindow()==target && !IsIconic(target) ? 1 : 2;
          }
          result=agentConsent==1 ? R"({"ok":true,"granted":true})" : R"({"ok":true,"granted":false})";
        } else if (rig && raw.compare(0,3,"v3:")==0) {
          if (agentConsent==1 && SubmitRig(env,args[1],raw.substr(3))) return nullptr;
        } else if (rig && raw == "authorize") {
          int expected = 0;
          if (rigConsent.compare_exchange_strong(expected,-1)) {
            const int accepted = MessageBoxW(target,L"主动运行时，任务、Skill 规则和所选照片会发送给模型，可能多次调用并扣费。照片和结果只在宿主展示。",L"允许本次使用 AI 助手？",MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION);
            rigConsent = accepted == IDYES && window.load() == target ? 1 : 2;
          }
          if (rigConsent == 1) result = R"({"ok":true,"granted":true})";
          if (rigConsent == 2) result = R"({"ok":true,"granted":false})";
        } else if (!rig || rigConsent == 1) {
          const auto frame = (rig ? "2" : "1") + raw;
          if (studioSlot.Send(frame.data(),frame.size())) result = R"({"ok":true,"opened":true})";
        }
      }
    }
  }
  if constexpr (&method == &recentProgress) {
    char bytes[23]{};
    size_t size = 0, used = 0;
    const HWND target = window.load();
    phub::RecentProgress value;
    if (target && target == GetForegroundWindow() && !IsIconic(target) &&
        napi_get_value_string_utf8(env, args[0], nullptr, 0, &size) == napi_ok && size < sizeof(bytes) &&
        napi_get_value_string_utf8(env, args[0], bytes, sizeof(bytes), &used) == napi_ok && used == size &&
        phub::RecentProgress::Read({bytes, size}, value) && progressSlot.Send(value))
      result = R"({"ok":true})";
  }
#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
  if constexpr (&method == &prepareCover || &method == &releaseCover || &method == &request || &method == &authorize || &method == &create || &method == &options || &method == &clear) {
    if (MediaRequest(env,method,args)) return nullptr;
  }
  if constexpr (&method == &cancel) {
    char id[101]{};
    size_t used=0;
    if (napi_get_value_string_utf8(env,args[0],nullptr,0,&used)==napi_ok && used<=100 &&
        napi_get_value_string_utf8(env,args[0],id,sizeof(id),&used)==napi_ok)
      result=media.bridge->Invoke("cancelRequest",{std::string(id,used)});
  }
#endif
#ifdef PHUB_LYNX_PILOT
  if constexpr (&method == &play || &method == &companion || &method == &session) {
    auto readText = [&](size_t index, size_t limit, std::string& text) {
      size_t size = 0, used = 0;
      if (napi_get_value_string_utf8(env, args[index], nullptr, 0, &size) != napi_ok || size > limit) return false;
      std::vector<char> bytes(size + 1);
      if (napi_get_value_string_utf8(env, args[index], bytes.data(), bytes.size(), &used) != napi_ok || used != size)
        return false;
      text.assign(bytes.data(), size);
      return true;
    };
    std::string op = "play", value;
    if ((count == 2 || (readText(0, 40, op) && op != "play")) && readText(count - 2, kSession ? 1048576 : 17000, value)) {
      if (pilot.Submit(env, args[count - 1], std::move(op), std::move(value))) return nullptr;
    }
  }
#endif
#ifdef PHUB_LYNX_STORAGE
  if constexpr (&method == &read || &method == &permission || &method == &saveValue ||
                &method == &removeValue || &method == &clearValues || &method == &listValues)
    result = StorageCall(env, method, args);
#endif
  if constexpr (&method == &color) {
    char hex[16]{};
    if (napi_get_value_string_utf8(env, args[0], hex, sizeof(hex), nullptr) != napi_ok) {
      result = denied;
    } else {
      // Match the offline template's dark and light title bar themes.
      BOOL dark = _stricmp(hex, "#0B1018") == 0;
      constexpr DWORD immersiveDarkMode = 20;
      if (FAILED(DwmSetWindowAttribute(window.load(), immersiveDarkMode, &dark, sizeof(dark)))) {
        result = denied;
      }
    }
  }
  if constexpr (&method == &page) {
#ifdef PHUB_MEDIA_PREVIEW
    result=denied;
    try {
      auto read=[&](size_t index,size_t maxBytes) {
        size_t size=0,used=0;
        if (napi_get_value_string_utf8(env,args[index],nullptr,0,&size)!=napi_ok || size>maxBytes) return std::string{};
        std::string text(size+1,'\0');
        if (napi_get_value_string_utf8(env,args[index],text.data(),text.size(),&used)!=napi_ok || used!=size) return std::string{};
        text.resize(size);
        return text;
      };
      if (media.downloads.Page(read(0,32),read(1,65536))) result=method.reply;
    } catch (...) {}
#else
    char op[24]{};
    if (napi_get_value_string_utf8(env, args[0], op, sizeof(op), nullptr) != napi_ok ||
        std::strcmp(op, "register") != 0) result = denied;
#endif
  }
#ifdef PHUB_WINDOWS_MEDIA
  if constexpr (&method == &net || &method == &video) {
    result = media.methods.at(method.name)({});
  }
#endif
  if (napi_create_string_utf8(env, result.data(), result.size(), &response) != napi_ok ||
      napi_call_function(env, receiver, args[count - 1], 1, &response, nullptr) != napi_ok) {
    Notify(failed);
  } else if (method.marker != 0) {
    Notify(method.marker);
  }
  return nullptr;
}

napi_value Module(napi_env env, napi_value exports, const char*, void*) {
  auto bind = [&](const Method& method, napi_callback callback) {
    napi_value fn{};
    return napi_create_function(env, method.name, NAPI_AUTO_LENGTH, callback, nullptr, &fn) == napi_ok &&
           napi_set_named_property(env, exports, method.name, fn) == napi_ok;
  };
#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
  if (!bind(prepareCover,Dispatch<prepareCover>) || !bind(releaseCover,Dispatch<releaseCover>)) {
    Notify(failed);
    return nullptr;
  }
#endif
#ifdef PHUB_LYNX_STORAGE
  if (!bind(saveValue, Dispatch<saveValue>) || !bind(removeValue, Dispatch<removeValue>) ||
      !bind(clearValues, Dispatch<clearValues>) || !bind(listValues, Dispatch<listValues>)) {
    Notify(failed);
    return nullptr;
  }
#endif
#ifdef PHUB_LYNX_PILOT
  if (kSession) {
    if (!bind(session, Dispatch<session>)) {
      Notify(failed);
      return nullptr;
    }
  } else if (!bind(play, Dispatch<play>) || !bind(companion, Dispatch<companion>)) {
    Notify(failed);
    return nullptr;
  }
#endif
  if (!bind(rigTask, Dispatch<rigTask>) || !bind(openStudio, Dispatch<openStudio>) || !bind(recentProgress, Dispatch<recentProgress>) ||
      !bind(gameIntro, Dispatch<gameIntro>) || !bind(color, Dispatch<color>) ||
      !bind(read, Dispatch<read>) || !bind(page, Dispatch<page>) ||
      !bind(permission, Dispatch<permission>) || !bind(authorize, Dispatch<authorize>) ||
      !bind(net, Dispatch<net>) || !bind(video, Dispatch<video>) ||
      !bind(create, Dispatch<create>) || !bind(request, Dispatch<request>) ||
      !bind(options, Dispatch<options>) || !bind(clear, Dispatch<clear>) ||
      !bind(cancel, Dispatch<cancel>)) {
    Notify(failed);
    return nullptr;
  }
#ifdef PHUB_SESSION_RELEASE
  if (!pilot.Attach(env,exports)) {
    Notify(failed);
    return nullptr;
  }
#endif
  return exports;
}

void Resize(HWND hwnd) {
  if (!view) return;
  RECT r{};
  if (!GetClientRect(hwnd, &r) || !r.right || !r.bottom) return;
  view->UpdateScreenMetrics(float(r.right), float(r.bottom), GetDpiForWindow(hwnd) / 96.f);
  view->SetFrame(0, 0, float(r.right), float(r.bottom));
}

LRESULT CALLBACK WindowProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
  if (phub::pet::Forward(hwnd, msg, wp)) return 0;
  switch (msg) {
#ifdef PHUB_LYNX_PILOT
    case WM_ACTIVATEAPP:
      if (!wp) pilot.Revoke();
      break;
#endif
    case WM_SIZE:
      if (wp == SIZE_MINIMIZED) {
#ifdef PHUB_LYNX_PILOT
        pilot.Revoke();
#endif
        if (view && !minimized) view->OnEnterBackground();
        minimized = true;
      } else {
        Resize(hwnd);
        if (view && minimized) view->OnEnterForeground();
        minimized = false;
      }
      return 0;
    case WM_DPICHANGED: {
      const auto r = reinterpret_cast<RECT*>(lp);
      SetWindowPos(hwnd, nullptr, r->left, r->top, r->right - r->left,
                   r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE);
      Resize(hwnd);
      return 0;
    }
#ifdef PHUB_MEDIA_PREVIEW
    case phub::video::kVideoControl:
      if (!view || !lifecycle.Running()) return 0;
      return media.downloads.Receive(wp,[](const auto& command){return media.authorized.Dispatch(command);}) ? 1 : 0;
#endif
    case kSignal: {
      // Window messages can be posted by other applications. Only consume
      // readiness events recorded by this process's Lynx callbacks.
      const auto events = pending.exchange(0);
      if (events & failed) {
        lifecycle.Close();
        DestroyWindow(hwnd);
      } else if (lifecycle.Receive(events)) {
        KillTimer(hwnd, kStartup);
        ShowWindow(hwnd, SW_SHOWNORMAL);
        UpdateWindow(hwnd);
      }
      return 0;
    }
    case WM_TIMER:
#ifdef PHUB_MEDIA_PREVIEW
      if (wp==kPageTool && view && lifecycle.Running()) {
        try {
          const auto packet=media.downloads.NextTool();
          if (!packet.empty()) view->SendGlobalEvent("phubPageToolV1",nlohmann::json::array({packet}).dump());
        } catch (...) {}
      }
#endif
#ifdef PHUB_LYNX_PILOT
      if (wp == Pilot::timer && lifecycle.Running()) pilot.Tick(hwnd);
#endif
      if (wp == kStartup && !lifecycle.Running()) DestroyWindow(hwnd);
      return 0;
    case WM_CLOSE:
      DestroyWindow(hwnd);
      return 0;
    case WM_DESTROY: {
      const bool ready = lifecycle.Running();
      lifecycle.Close();
      window.store(nullptr);
#ifdef PHUB_LYNX_PILOT
      KillTimer(hwnd, Pilot::timer);
      pilot.Close();
#endif
#ifdef PHUB_LYNX_STORAGE
      settings.Revoke();
#endif
      KillTimer(hwnd, kStartup);
#ifdef PHUB_WINDOWS_MEDIA
      if (media.bridge) media.bridge->Close();
#if defined(PHUB_MEDIA_PREVIEW) || defined(PHUB_IMPORTED)
#ifdef PHUB_MEDIA_PREVIEW
      media.downloads.Close();
#endif
      {
        std::lock_guard<std::mutex> guard(requestLock);
        requests.clear();
      }
#endif
#endif
      view.reset();
      PostQuitMessage(ready ? 0 : 3);
      return 0;
    }
  }
  return DefWindowProcW(hwnd, msg, wp, lp);
}

int Run(HINSTANCE instance) {
#ifdef PHUB_IMPORTED
  auto* data=installed.bundle.data();
  auto size=installed.bundle.size();
#else
  HRSRC resource = FindResourceW(instance, MAKEINTRESOURCEW(resourceId), RT_RCDATA);
  if (!resource) return 2;
  DWORD size = SizeofResource(instance, resource);
  auto* data = static_cast<const uint8_t*>(LockResource(LoadResource(instance, resource)));
  if (!data || size == 0 || size > 16 * 1024 * 1024) return 2;
#endif
#if defined(PHUB_LYNX_UPDATES)
  std::string update;
  if (!phub::approval::LoadUpdate(app.id,{reinterpret_cast<const char*>(data),size},update)) return 2;
  if (!update.empty()) {
    data=reinterpret_cast<const uint8_t*>(update.data());
    size=static_cast<DWORD>(update.size());
  }
#endif
#ifdef PHUB_SESSION_RELEASE
  std::wstring owner;
  std::string selection;
  const auto* profile=phub::packages::Table(app.id);
  if (!profile || !phub::web::ReadOwner(owner,&selection)) return 2;
  auto active=*profile;
  std::string digest;
  if (!update.empty()) {
    digest=phub::approval::Cng::Digest(update);
    if (digest.empty()) return 2;
    active.release=digest.c_str();
    active.previous="";  // The baseline migration grant belongs only to that script.
  }
  pilot.Init(owner == L"windows-guest-v1" ? std::string() : std::string(owner.begin(),owner.end()),
             std::move(selection),active);
#endif
#ifdef PHUB_SERVICE_DEMO
  wchar_t token[32]{};
  DWORD count=GetEnvironmentVariableW(L"PHUB_SERVICE",token,32);
  if (!count || count>=32) return 2;
  SetEnvironmentVariableW(L"PHUB_SERVICE",nullptr);
  wchar_t* end=nullptr;
  auto handle=reinterpret_cast<HANDLE>(_wcstoui64(token,&end,10));
  if (!handle || !end || *end) return 2;
  auto frame=static_cast<const uint8_t*>(MapViewOfFile(handle,FILE_MAP_READ,0,0,2098180));
  CloseHandle(handle);
  if (!frame) return 2;
  uint32_t payloadSize=0;
  std::memcpy(&payloadSize,frame,sizeof(payloadSize));
  bool bound=payloadSize<=2098176 && phub_demo::open(data,size,frame+sizeof(payloadSize),payloadSize);
  UnmapViewOfFile(frame);
  if (!bound) return 2;
#endif
  wchar_t exe[32768]{};
  DWORD length = GetModuleFileNameW(nullptr, exe, 32768);
  if (!length || length == 32768) return 2;
  auto icu = std::filesystem::path(exe).parent_path() / L"lynx-data" / L"icudtl.dat";
  if (!std::filesystem::is_regular_file(icu)) return 2;
  auto& env = LynxEnv::GetInstance();
  env.SetICUDataPath(icu.u8string().c_str());
  env.SetDevtoolEnabled(false);
  env.SetLogboxEnabled(false);
  WNDCLASSW wc{};
  wc.hInstance = instance;
  wc.lpfnWndProc = WindowProc;
  wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
  wc.lpszClassName = kClass;
  if (!RegisterClassW(&wc)) return 2;
  HWND hwnd = CreateWindowExW(WS_EX_APPWINDOW, kClass,
      app.caption, WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
      CW_USEDEFAULT, CW_USEDEFAULT, 460, 780, nullptr, nullptr, instance, nullptr);
  if (!hwnd) return 2;
  phub::pet::Install(hwnd);
  window.store(hwnd);
#ifdef PHUB_LYNX_PILOT
  if (!SetTimer(hwnd, Pilot::timer, 50, nullptr)) return 2;
#endif
  RECT rect{};
  if (!GetClientRect(hwnd, &rect)) return 2;
  LynxView::Builder builder;
#ifdef PHUB_WINDOWS_MEDIA
#ifdef PHUB_MEDIA_PREVIEW
  if (!SetTimer(hwnd,kPageTool,150,nullptr)) return 2;
  requests.reserve(12);
  covers=std::make_shared<CoverImages>();
  builder.SetGenericResourceFetcher(covers);
  const auto* selected = packages::MediaData(app.id);
  if (!selected) return 2;
  auto grant = phub::media::PackageGrant(selected->policy,mediaOwner,mediaEpoch,
      [hwnd]{ return window.load()==hwnd; });
  if (grant.app != app.id) return 2;
  media.Bind(hwnd,selected->manifest,std::move(grant));
#elif defined(PHUB_IMPORTED)
  covers=std::make_shared<CoverImages>();
  builder.SetGenericResourceFetcher(covers);
  auto grant=installed.Confirm(hwnd,[hwnd]{ return window.load()==hwnd; });
  media.Bind(hwnd,installed.manifest.dump(),std::move(grant));
#else
  media.Bind(hwnd);
#endif
  builder.RegisterNativeView<Video>("video", &media);
#endif
#ifdef PHUB_SERVICE_DEMO
  builder.RegisterNativeModule("MiniAppService", phub_demo::module, nullptr);
#else
  builder.RegisterNativeModule("MiniAppHost", Module, nullptr);
#endif
  if (!SetTimer(hwnd,kStartup,20000,nullptr)) return 2;
  view = builder.SetParent(hwnd)
      .SetScreenSize(float(rect.right), float(rect.bottom), GetDpiForWindow(hwnd) / 96.f)
      .SetFrame(0, 0, float(rect.right), float(rect.bottom))
      .SetEnableJSRuntime(true)
      .Build();
  if (!view) return 2;
  view->AddClient(std::make_shared<Client>());
  auto meta = std::make_shared<LynxLoadMeta>();
  const auto url=kDemo ? "phub-package://verified/main.lynx.bundle" :
                        std::string("file:///")+app.id+"/main.lynx.bundle";
  meta->SetUrl(url.c_str());
  meta->SetBinaryData(std::vector<uint8_t>(data, data + size));
  view->LoadTemplate(meta);
  MSG msg{};
  int status;
  while ((status = GetMessageW(&msg, nullptr, 0, 0)) > 0) {
    TranslateMessage(&msg);
    DispatchMessageW(&msg);
  }
  return status == 0 ? static_cast<int>(msg.wParam) : 4;
}
}  // namespace

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR args, int) {
  studioSlot.AttachInherited();
  progressSlot.AttachInherited();
#ifdef PHUB_IMPORTED
  if (args && *args) return 64;
  try { installed.Read(instance); } catch (...) { return 2; }
  app={installed.id.c_str(),"PHub",L"PHub",L"PHub.Lynx.Local"};
  settings.Bind({app,"","",{},{}});
#elif defined(PHUB_LYNX_STORAGE)
  const auto& profiles = kMedia ? packages::mediaProfiles : packages::storageProfiles;
  const auto index = packages::StorageIndex(profiles, args);
  if (index == profiles.size()) return 64;
  resourceId = static_cast<WORD>(101 + index);
  app = profiles[index].app;
  settings.Bind(profiles[index]);
#elif defined(PHUB_SESSION_RELEASE)
  const auto* selected = packages::SelectTable(args);
  if (!selected) return 64;
  app = selected->app;
  resourceId = static_cast<WORD>(101 + (selected - packages::tableProfiles.data()));
#elif PHUB_LYNX_GAME
  const auto* selected = packages::SelectCompanion(args);
  if (!selected) return 64;
  app = selected->app;
  resourceId = static_cast<WORD>(101 + (selected - packages::companionProfiles.data()));
#else
  if (args && *args) return 64;
#endif
  SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
  if (FAILED(CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED))) return 2;
  SetCurrentProcessExplicitAppUserModelID(app.model);
  int result = 2;
  try {
#ifdef PHUB_IMPORTED
    if (!installed.manifest.value("storage",false) ||
        settings.Init(std::wstring(installed.owner.begin(),installed.owner.end()))) result=Run(instance);
#elif defined(PHUB_MEDIA_PREVIEW)
    std::wstring owner;
    if (phub::web::ReadOwner(owner,&mediaEpoch) && mediaEpoch.size()==32 && settings.Init(owner) && media.downloads.Start(owner)) {
      mediaOwner.assign(owner.begin(),owner.end());
      result = Run(instance);
    }
#elif defined(PHUB_LYNX_STORAGE)
    if (settings.Init()) result = Run(instance);
#elif defined(PHUB_SESSION_RELEASE)
    result = Run(instance);
#elif defined(PHUB_LYNX_PILOT)
    std::wstring owner;
    if (phub::web::ReadOwner(owner)) {
      pilot.Init(owner == L"windows-guest-v1" ? std::string() : std::string(owner.begin(),owner.end()), *selected);
      result = Run(instance);
    }
#else
    result = Run(instance);
#endif
  } catch (...) { result = 2; }
  if (auto hwnd = window.load()) DestroyWindow(hwnd);
#ifdef PHUB_SERVICE_DEMO
  phub_demo::close();
#endif
#ifdef PHUB_WINDOWS_MEDIA
  media.Shutdown();
#endif
  CoUninitialize();
  return result;
}
