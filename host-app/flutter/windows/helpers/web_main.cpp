#include "lan_win.h"
// Local-only WebView2 helper. No URL argument or exposed host object.
#include <windows.h>
#include "pet_menu.h"
#include <bcrypt.h>
#include "web_store.h"
#include "recent_progress_win.h"
#include "lynx_approval_win.h"
#include <shlobj.h>
#include <shlwapi.h>
#include <wrl/client.h>
#include <WebView2.h>

#include <atomic>
#include <cwchar>
#include <memory>
#include <cstring>
#include <string>
#include <utility>

namespace {
using Microsoft::WRL::ComPtr;
using phub::web::Session;
using phub::web::Result;
std::unique_ptr<Session> session;
std::unique_ptr<phub::WindowLan> lan;
const phub::packages::Game* package = nullptr;
std::wstring entry, bootstrap;
std::string document;
UINT64 navigation = 0;
bool active = false, loaded = false, ready = false, closing = false;
constexpr UINT kFinish = WM_APP + 41;
constexpr UINT_PTR kTimeout = 1;
constexpr UINT_PTR kLanPoll = 2;
constexpr wchar_t kHeaders[] =
    L"Content-Type: text/html; charset=utf-8\r\n"
    L"Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
    L"Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; "
    L"style-src 'unsafe-inline'; img-src data:; media-src data:; base-uri 'none'; form-action 'none'; "
    L"frame-ancestors 'none'; worker-src 'none'; frame-src 'none'; connect-src 'none'\r\n"
    L"Referrer-Policy: no-referrer\r\nX-DNS-Prefetch-Control: off\r\n";
HWND window;
ComPtr<ICoreWebView2Environment> environment;
ComPtr<ICoreWebView2Controller> controller;
ComPtr<ICoreWebView2> web;
int status = 1;

// Use the IID constants shipped by the SDK, including with MinGW.
template <class Interface, class First, class Second>
class Callback final : public Interface {
 public:
  using Function = HRESULT (*)(First, Second);
  Callback(REFIID iid, Function fn) : iid_(iid), fn_(fn) {}
  HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void** result) override {
    if (!result) return E_POINTER;
    *result = nullptr;
    if (iid != IID_IUnknown && iid != iid_) return E_NOINTERFACE;
    *result = static_cast<Interface*>(this);
    AddRef();
    return S_OK;
  }
  ULONG STDMETHODCALLTYPE AddRef() override { return ++references_; }
  ULONG STDMETHODCALLTYPE Release() override {
    ULONG count = --references_;
    if (!count) delete this;
    return count;
  }
  HRESULT STDMETHODCALLTYPE Invoke(First a, Second b) override { return fn_(a, b); }

 private:
  std::atomic<ULONG> references_{1};
  IID iid_;
  Function fn_;
};

template <class Interface, class A, class B>
ComPtr<Interface> Handler(REFIID iid, HRESULT (*fn)(A, B)) {
  ComPtr<Interface> handler;
  handler.Attach(new Callback<Interface, A, B>(iid, fn));
  return handler;
}
#define HANDLER(Type, Fn) Handler<ICoreWebView2##Type##Handler>(IID_ICoreWebView2##Type##Handler, Fn).Get()

std::string Nonce() {
  BYTE bytes[16]{};
  if (BCryptGenRandom(nullptr, bytes, sizeof(bytes), BCRYPT_USE_SYSTEM_PREFERRED_RNG) < 0) return {};
  static constexpr char hex[] = "0123456789abcdef";
  std::string value;
  for (auto b : bytes) {
    value += hex[b >> 4];
    value += hex[b & 15];
  }
  return value;
}

std::wstring Wide(const std::string& data) {
  const int n = static_cast<int>(data.size());
  int length = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, data.data(), n, nullptr, 0);
  std::wstring output(length, 0);
  if (!length || !MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, data.data(), n, output.data(), length)) return {};
  return output;
}
std::string Utf8(LPCWSTR data) {
  if (!data) return {};
  const size_t length = wcsnlen(data, phub::web::kMaxPacket + 1);
  if (!length || length > phub::web::kMaxPacket) return {};
  const int n = static_cast<int>(length);
  int count = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, data, n, nullptr, 0, nullptr, nullptr);
  if (count <= 0 || count > static_cast<int>(phub::web::kMaxPacket)) return {};
  std::string output(count, 0);
  if (!WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, data, n, output.data(), count, nullptr, nullptr)) return {};
  return output;
}
std::string ResourceBytes(WORD id) {
  auto info = FindResourceW(nullptr, MAKEINTRESOURCEW(id), RT_RCDATA);
  if (!info) return {};
  auto bytes = static_cast<const char*>(LockResource(LoadResource(nullptr, info)));
  return bytes ? std::string(bytes, SizeofResource(nullptr, info)) : std::string();
}
HRESULT Fail(int error = 1) {
  status = error;
  closing = true;
  session->Finish();
  if (window) PostMessageW(window, kFinish, 0, 0);
  return S_OK;
}

void Send() {
  for (const auto& packet : session->Drain()) {
    if (!web || FAILED(web->PostWebMessageAsString(Wide(packet).c_str()))) {
      Fail();
      break;
    }
  }
}
void Visibility() {
  if (!window || closing) return;
  const bool visible = active && !IsIconic(window);
  if (!visible) {
    KillTimer(window, kLanPoll);
    lan->channel.Suspend();
  } else if (lan->channel.Busy() && !SetTimer(window,kLanPoll,20,nullptr)) {
    Fail();
    return;
  }
  session->Visibility(visible);
  Send();
}
void ShowWhenReady() {
  if (closing || !ready || !loaded || !window) return;
  status = 0;
  ShowWindow(window, SW_SHOWNORMAL);
  Visibility();
}
HRESULT Resource(ICoreWebView2* sender, ICoreWebView2WebResourceRequestedEventArgs* args) {
  ComPtr<ICoreWebView2WebResourceRequest> req;
  LPWSTR url = nullptr, method = nullptr;
  COREWEBVIEW2_WEB_RESOURCE_CONTEXT kind{};
  const bool allowed = sender == web.Get() && SUCCEEDED(args->get_Request(&req)) && req &&
      SUCCEEDED(args->get_ResourceContext(&kind)) && SUCCEEDED(req->get_Uri(&url)) &&
      SUCCEEDED(req->get_Method(&method)) &&
      session->Serve(Utf8(url), Utf8(method), kind == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT);
  CoTaskMemFree(url);
  CoTaskMemFree(method);
  ComPtr<IStream> body;
  if (allowed) {
    body.Attach(SHCreateMemStream(reinterpret_cast<const BYTE*>(document.data()), static_cast<UINT>(document.size())));
    if (!body) return Fail();
  }
  ComPtr<ICoreWebView2WebResourceResponse> response;
  if (!environment || FAILED(environment->CreateWebResourceResponse(body.Get(), allowed ? 200 : 403,
              allowed ? L"OK" : L"Forbidden", allowed ? kHeaders : L"", &response)) ||
      FAILED(args->put_Response(response.Get()))) return Fail();
  return S_OK;
}

HRESULT Navigate(ICoreWebView2* sender, ICoreWebView2NavigationStartingEventArgs* args) {
  LPWSTR uri = nullptr;
  UINT64 id = 0;
  const bool ok = sender == web.Get() && SUCCEEDED(args->get_NavigationId(&id)) &&
      SUCCEEDED(args->get_Uri(&uri)) && session->Navigate(Utf8(uri), true);
  if (ok) navigation = id;
  CoTaskMemFree(uri);
  return args->put_Cancel(!ok);
}
HRESULT BlockFrame(ICoreWebView2*, ICoreWebView2NavigationStartingEventArgs* args) {
  return args->put_Cancel(TRUE);
}
HRESULT BlockDownload(ICoreWebView2*, ICoreWebView2DownloadStartingEventArgs* args) {
  args->put_Handled(TRUE);
  return args->put_Cancel(TRUE);
}
HRESULT BlockLaunch(ICoreWebView2*, ICoreWebView2LaunchingExternalUriSchemeEventArgs* args) {
  return args->put_Cancel(TRUE);
}
HRESULT BlockPopup(ICoreWebView2*, ICoreWebView2NewWindowRequestedEventArgs* args) {
  return args->put_Handled(TRUE);
}
HRESULT Deny(ICoreWebView2*, ICoreWebView2PermissionRequestedEventArgs* args) {
  return args->put_State(COREWEBVIEW2_PERMISSION_STATE_DENY);
}
HRESULT Crashed(ICoreWebView2*, ICoreWebView2ProcessFailedEventArgs*) { return Fail(); }
HRESULT Loaded(ICoreWebView2* sender, ICoreWebView2NavigationCompletedEventArgs* args) {
  UINT64 id = 0;
  if (sender != web.Get() || FAILED(args->get_NavigationId(&id)) || id != navigation) return S_OK;
  BOOL success = FALSE;
  if (FAILED(args->get_IsSuccess(&success)) || !success || !window) return Fail();
  loaded = true;
  ShowWhenReady();
  return S_OK;
}

// Register only on the top-level WebView, never on an ICoreWebView2Frame.
// Both the sending and currently committed URLs must match this launch.
HRESULT Message(ICoreWebView2* sender, ICoreWebView2WebMessageReceivedEventArgs* args) {
  if (!window || sender != web.Get()) return S_OK;
  LPWSTR source = nullptr, current = nullptr, text = nullptr;
  Result outcome = Result::Rejected;
  if (SUCCEEDED(args->get_Source(&source)) && SUCCEEDED(sender->get_Source(&current)) &&
      current && current == entry && SUCCEEDED(args->TryGetWebMessageAsString(&text))) {
    outcome = session->Receive(Utf8(source), true, Utf8(text));
  }
  CoTaskMemFree(source);
  CoTaskMemFree(current);
  CoTaskMemFree(text);
  if (outcome == Result::Error) return Fail();
  if (outcome == Result::Ready) {
    ready = true;
    ShowWhenReady();
  }
  if (outcome == Result::Closed) {
    KillTimer(window, kTimeout);
    PostMessageW(window, kFinish, 0, 0);
  }
  Send();
  return S_OK;
}
HRESULT Installed(HRESULT hr, LPCWSTR id) {
  bootstrap.clear();
  if (FAILED(hr) || !id || !window || !web || FAILED(web->Navigate(entry.c_str()))) return Fail();
  return S_OK;
}
void Resize() {
  RECT bounds{};
  if (controller && GetClientRect(window, &bounds)) controller->put_Bounds(bounds);
}

HRESULT Created(HRESULT hr, ICoreWebView2Controller* value) {
  if (FAILED(hr) || !value || !window) return Fail();
  controller = value;
  Resize();
  ComPtr<ICoreWebView2Settings> settings;
  ComPtr<ICoreWebView2_18> secure;
  EventRegistrationToken token{};
  if (FAILED(controller->get_CoreWebView2(&web)) || !web ||
      FAILED(web->QueryInterface(IID_ICoreWebView2_18, reinterpret_cast<void**>(secure.GetAddressOf()))))
    return Fail(65);
  if (FAILED(secure->add_DownloadStarting(HANDLER(DownloadStartingEvent, BlockDownload), &token)) ||
      FAILED(secure->add_LaunchingExternalUriScheme(HANDLER(LaunchingExternalUriSchemeEvent, BlockLaunch), &token)) ||
      FAILED(web->get_Settings(&settings)) || !settings ||
      FAILED(settings->put_AreDevToolsEnabled(FALSE)) ||
      FAILED(settings->put_AreDefaultContextMenusEnabled(FALSE)) ||
      FAILED(settings->put_AreDefaultScriptDialogsEnabled(FALSE)) ||
      FAILED(settings->put_IsWebMessageEnabled(TRUE)) ||
      FAILED(settings->put_AreHostObjectsAllowed(FALSE)) ||
      FAILED(web->AddWebResourceRequestedFilter(L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL)) ||
      FAILED(web->add_WebResourceRequested(HANDLER(WebResourceRequestedEvent, Resource), &token)) ||
      FAILED(web->add_NavigationStarting(HANDLER(NavigationStartingEvent, Navigate), &token)) ||
      FAILED(web->add_FrameNavigationStarting(HANDLER(NavigationStartingEvent, BlockFrame), &token)) ||
      FAILED(web->add_PermissionRequested(HANDLER(PermissionRequestedEvent, Deny), &token)) ||
      FAILED(web->add_NewWindowRequested(HANDLER(NewWindowRequestedEvent, BlockPopup), &token)) ||
      FAILED(web->add_ProcessFailed(HANDLER(ProcessFailedEvent, Crashed), &token)) ||
      FAILED(web->add_NavigationCompleted(HANDLER(NavigationCompletedEvent, Loaded), &token)) ||
      FAILED(web->add_WebMessageReceived(HANDLER(WebMessageReceivedEvent, Message), &token)) ||
      FAILED(web->AddScriptToExecuteOnDocumentCreated(bootstrap.c_str(),
          HANDLER(AddScriptToExecuteOnDocumentCreatedCompleted, Installed)))) return Fail();
  return S_OK;
}
HRESULT Ready(HRESULT hr, ICoreWebView2Environment* value) {
  if (FAILED(hr) || !value || !window) return Fail(65);
  environment = value;
  if (FAILED(environment->CreateCoreWebView2Controller(window,
         HANDLER(CreateCoreWebView2ControllerCompleted, Created)))) return Fail();
  return S_OK;
}
LRESULT CALLBACK Proc(HWND hwnd, UINT msg, WPARAM w, LPARAM l) {
  if (phub::pet::Forward(hwnd, msg, w)) return 0;
  switch (msg) {
    case phub::kLanPrompt:
      if (!closing) lan->Prompt(hwnd,package->caption);
      return 0;
    case WM_SIZE:
      Resize();
      if (controller) controller->put_IsVisible(w != SIZE_MINIMIZED);
      Visibility();
      break;
    case WM_ACTIVATE:
      active = LOWORD(w) != WA_INACTIVE;
      Visibility();
      break;
    case WM_CLOSE:
      if (closing) return 0;
      closing = true;
      KillTimer(hwnd,kLanPoll);
      lan->channel.Suspend();
      if (!session->Close()) DestroyWindow(hwnd);
      else if (!SetTimer(hwnd, kTimeout, 2000, nullptr)) Fail();
      else Send();
      return 0;
    case WM_TIMER:
      if (w == kTimeout) Fail();
      if (w == kLanPoll && active && !closing && !IsIconic(hwnd) && hwnd == GetForegroundWindow()) {
        lan->Tick(hwnd, [](const auto& event, const auto& value) {
          return session->LanEvent(event,value);
        });
        if (!lan->channel.Busy()) KillTimer(hwnd,kLanPoll);
        Send();
      }
      return 0;
    case kFinish:
      DestroyWindow(hwnd);
      return 0;
    case WM_SETFOCUS:
      if (controller) controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
      break;
    case WM_DESTROY:
      closing = true;
      KillTimer(hwnd,kLanPoll);
      lan->channel.Suspend();
      KillTimer(hwnd, kTimeout);
      session->Finish();
      window = nullptr;
      if (controller) controller->Close();
      web.Reset();
      controller.Reset();
      environment.Reset();
      PostQuitMessage(status);
      return 0;
  }
  return DefWindowProcW(hwnd, msg, w, l);
}
}  // namespace

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR args, int) {
  package = phub::packages::Select(phub::packages::webGames,args);
  if (!package) return 64;
  document = ResourceBytes(static_cast<WORD>(package->resource));
  if (document.empty() || !phub::approval::LoadUpdate(package->id,document,document)) return 1;
  SetCurrentProcessExplicitAppUserModelID(package->model);
  if (FAILED(CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED))) return 1;
  PWSTR local = nullptr;
  if (FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData, KF_FLAG_CREATE, nullptr, &local))) return 1;
  const std::wstring root = std::wstring(local) + L"\\PHub";
  CoTaskMemFree(local);
  std::wstring owner;
  if (!phub::web::ReadOwner(owner)) return 1;
  const std::string id = package->id;
  if (id.empty()) return 1;
  const std::wstring profile = root + L"\\Web\\game-" + std::wstring(id.begin(),id.end()) +
      (owner == L"windows-guest-v1" ? std::wstring() : L"-" + owner);
  if (!phub::web::Directory(root) || !phub::web::Directory(root + L"\\Web") ||
      !phub::web::Directory(profile)) return 1;
  // Serialize each account mirror even when two host processes are open.
  phub::web::Handle lock(CreateFileW((profile + L"\\storage.lock").c_str(), GENERIC_READ | GENERIC_WRITE,
                                    0, nullptr, OPEN_ALWAYS, FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
  if (lock.Get() == INVALID_HANDLE_VALUE) return 1;
  phub::web::Store store(root, owner, std::wstring(id.begin(),id.end()), phub::web::Store::Format::Web);
  std::string saved;
  auto nonce = Nonce(), token = Nonce();
  if (nonce.empty() || token.empty() || !store.Read(saved)) return 1;
  phub::ProgressSlot progress;
  progress.AttachInherited();
  lan = std::make_unique<phub::WindowLan>(*package);
  session = std::make_unique<Session>(nonce, token,
      [&store](const auto& bytes) { return store.Save(bytes); },
      [&progress](const auto& value) {
        return window && GetForegroundWindow() == window && !IsIconic(window) && progress.Send(value);
      },
      [](const auto& op, const auto& value) {
        if (!window || closing || !active || GetForegroundWindow() != window || IsIconic(window)) return false;
        const bool idle = !lan->channel.Busy();
        if (!lan->channel.Receive(op,value)) return false;
        if (idle && lan->channel.Busy() && !SetTimer(window,kLanPoll,20,nullptr)) {
          lan->channel.Suspend();
          return false;
        }
        return true;
      });
  entry = Wide(session->Entry());
  bootstrap = Wide(session->Bootstrap(ResourceBytes(102), saved));
  if (bootstrap.empty()) return 1;
  HMODULE loader = LoadLibraryExW(L"WebView2Loader.dll", nullptr, LOAD_LIBRARY_SEARCH_APPLICATION_DIR |
                                                                  LOAD_LIBRARY_SEARCH_SYSTEM32);
  if (!loader) return 65;
  FARPROC address = GetProcAddress(loader, "CreateCoreWebView2EnvironmentWithOptions");
  if (!address) return 65;
  decltype(&CreateCoreWebView2EnvironmentWithOptions) create;
  static_assert(sizeof(address) == sizeof(create));
  std::memcpy(&create, &address, sizeof(create));
  WNDCLASSW type{};
  type.hInstance = instance;
  type.lpszClassName = L"PHubWebGame";
  type.lpfnWndProc = Proc;
  type.hCursor = LoadCursorW(nullptr, IDC_ARROW);
  if (!RegisterClassW(&type)) return 1;
  window = CreateWindowW(type.lpszClassName, package->caption, WS_OVERLAPPEDWINDOW,
                         CW_USEDEFAULT, CW_USEDEFAULT, 800, 720, nullptr, nullptr, instance, nullptr);
  if (!window) return 1;
  phub::pet::Install(window);
  if (FAILED(create(nullptr, profile.c_str(), nullptr,
                    HANDLER(CreateCoreWebView2EnvironmentCompleted, Ready)))) Fail(65);
  MSG msg{};
  while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
    TranslateMessage(&msg);
    DispatchMessageW(&msg);
  }
  CoUninitialize();
  return status;
}
