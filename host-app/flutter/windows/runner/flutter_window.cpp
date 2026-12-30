#include "../helpers/packages.h"
#ifdef PHUB_MEDIA_PREVIEW
#include "package_manifest.h"
#include <nlohmann/json.hpp>
#endif
#include "flutter_window.h"

#include <flutter/standard_method_codec.h>
#include <flutter/event_stream_handler_functions.h>

#include <optional>
#include <dwmapi.h>

#include "flutter/generated_plugin_registrant.h"

namespace {
using Value = flutter::EncodableValue;
using Map = flutter::EncodableMap;
using List = flutter::EncodableList;
using Failure = std::unique_ptr<flutter::StreamHandlerError<Value>>;
constexpr UINT_PTR kSessionTimer = 0x5048;

List MediaValues(const std::string& id, const char* key) {
  List values;
#ifdef PHUB_MEDIA_PREVIEW
  const auto* selected = phub::packages::MediaData(id);
  if (!selected) return values;
  const auto manifest=nlohmann::json::parse(selected->manifest);
  const bool hosts=std::string(key)=="networkHosts";
  const auto& list=hosts || std::string(key)=="mediaDomains" ?
      manifest.at(key) : manifest.at("hostCapabilities").at(key);
  for (const auto& value:list)
    values.emplace_back((hosts ? "https://" : "")+value.get<std::string>());
#else
  (void)id;
  (void)key;
#endif
  return values;
}

Value Describe(const phub::Snapshot& s) {
  Map record{{Value("entryId"), Value(s.entry)}, {Value("sessionId"), Value(s.session)},
             {Value("generation"), Value(s.generation)}, {Value("seq"), Value(s.seq)},
             {Value("state"), Value(s.state)}};
  if (!s.error.empty()) record.emplace(Value("errorCode"), Value(s.error));
  return Value(record);
}

const Value* Arg(const Map& args, const char* key) {
  const auto it = args.find(Value(key));
  return it == args.end() ? nullptr : &it->second;
}

const std::string* StringArg(const Map& args, const char* key) {
  return std::get_if<std::string>(Arg(args, key));
}
}  // namespace

FlutterWindow::FlutterWindow(const flutter::DartProject& project, phub::RuntimeManager& runtimes)
    : project_(project), runtimes_(runtimes) {}

FlutterWindow::~FlutterWindow() {}

bool FlutterWindow::OnCreate() {
  if (!Win32Window::OnCreate()) {
    return false;
  }

  phub::pet::Install(GetHandle());
  runtimes_.onPet = [this](unsigned id) { pet_.Command(id); };
  pet_.Restore();
  RECT frame = GetClientArea();

  // The size here must match the window dimensions to avoid unnecessary surface
  // creation / destruction in the startup path.
  flutter_controller_ = std::make_unique<flutter::FlutterViewController>(
      frame.right - frame.left, frame.bottom - frame.top, project_);
  // Ensure that basic setup of the controller was successful.
  if (!flutter_controller_->engine() || !flutter_controller_->view()) {
    return false;
  }
  RegisterPlugins(flutter_controller_->engine());
  auto messenger = flutter_controller_->engine()->messenger();
  theme_ = std::make_unique<flutter::MethodChannel<Value>>(
      messenger, "phub/theme", &flutter::StandardMethodCodec::GetInstance());
  theme_->SetMethodCallHandler([](const auto& call, auto result) {
    if (call.method_name() != "read") return result->NotImplemented();
    DWORD color = 0;
    BOOL opaque = FALSE;
    if (FAILED(DwmGetColorizationColor(&color, &opaque))) return result->Success();
    const Value accent(static_cast<int64_t>(color | 0xff000000u));
    result->Success(Value(Map{{Value("light"), accent}, {Value("dark"), accent}}));
  });
  runtimes_.onStudio = [this, messenger](const std::string& payload) {
    if (!flutter_controller_) return;
    ShowWindow(GetHandle(), SW_RESTORE);
    SetForegroundWindow(GetHandle());
    flutter::MethodChannel<Value> studio(messenger, "phub/image-studio/v1", &flutter::StandardMethodCodec::GetInstance());
    studio.InvokeMethod("open", std::make_unique<Value>(payload));
  };
  business_ = std::make_unique<phub::WindowsBusiness>(messenger, GetHandle(), runtimes_);
  channel_ = std::make_unique<flutter::MethodChannel<Value>>(
      messenger, "phub/host/v1", &flutter::StandardMethodCodec::GetInstance());
  events_ = std::make_unique<flutter::EventChannel<Value>>(
      messenger, "phub/host/events/v1", &flutter::StandardMethodCodec::GetInstance());
  events_->SetStreamHandler(std::make_unique<flutter::StreamHandlerFunctions<Value>>(
      [this](const Value*, std::unique_ptr<flutter::EventSink<Value>>&& stream) -> Failure {
        sink_ = std::move(stream);
        return nullptr;
      },
      [this](const Value*) -> Failure {
        sink_.reset();
        return nullptr;
      }));
  channel_->SetMethodCallHandler([this](const flutter::MethodCall<Value>& call,
                                        std::unique_ptr<flutter::MethodResult<Value>> reply) {
    const auto& action = call.method_name();
    if (action != "back" && (!business_ || !business_->CheckAccount()))
      return reply->Error("account_changed");
    if (action == "catalog") {
      List entries;
      for (const auto& app : runtimes_.Catalog()) {
        Map entry{{Value("entryId"), Value(app.id)}, {Value("title"), Value(app.title)},
                  {Value("description"), Value(app.description)}, {Value("iconKey"), Value(app.id)},
                  {Value("runtime"), Value(app.runtime)}, {Value("available"), Value(app.reason.empty())}};
        if (app.mediaConsent) {
          entry.emplace(Value("mediaConsent"),Value(true));
          entry.emplace(Value("origins"),Value(MediaValues(app.id,"networkHosts")));
          entry.emplace(Value("mediaDomains"),Value(MediaValues(app.id,"mediaDomains")));
          entry.emplace(Value("capabilities"),Value(Map{{Value("mediaHeaders"),Value(1)}, {Value("backupSources"),Value(1)},
                                                       {Value("networkGroups"),Value(1)}, {Value("splitTracks"),Value(1)}}));
          for (const auto* key:{"required","optional"}) entry.emplace(Value(key),Value(MediaValues(app.id,key)));
        }
        if (!app.reason.empty()) entry.emplace(Value("reason"), Value(app.reason));
        entries.emplace_back(entry);
      }
      return reply->Success(Value(entries));
    }
    if (action == "grants" || action == "revoke") {
      List grants;
      const auto* args = std::get_if<Map>(call.arguments());
      const auto* handle = args && args->size() == 1 ? StringArg(*args,"grantId") : nullptr;
      for (const auto& task : runtimes_.Sessions()) {
        const auto* mediaApp = phub::packages::Media(task.entry);
        if (!mediaApp || (task.state != "ready" && task.state != "opening" && task.state != "background")) continue;
        if (action == "revoke" && handle && *handle == task.session) {
          const bool closed = runtimes_.Control(task.session,task.generation,true);
          Announce();
          return reply->Success(Value(closed));
        }
        grants.emplace_back(Map{{Value("grantId"),Value(task.session)}, {Value("appId"),Value(task.entry)},
          {Value("appName"),Value(mediaApp->title)},{Value("group"),Value("本次窗口 · 撤权时关闭")},
          {Value("preview"),Value(true)},{Value("persist"),Value(false)},
          {Value("origins"),Value(MediaValues(task.entry,"networkHosts"))},
          {Value("mediaDomains"),Value(MediaValues(task.entry,"mediaDomains"))}});
      }
      return reply->Success(action == "grants" ? Value(grants) : Value(false));
    }
    if (action == "snapshot") {
      List sessions;
      for (const auto& item : runtimes_.Sessions()) sessions.push_back(Describe(item));
      return reply->Success(Value(sessions));
    }
    if (action == "back") {
      PostMessageW(GetHandle(), WM_CLOSE, 0, 0);
      return reply->Success();
    }
    if (action != "openRecent" && action != "open" && action != "close" && action != "focus") return reply->NotImplemented();
    const auto* args = std::get_if<Map>(call.arguments());
    const bool media = args && action == "open" && StringArg(*args,"entryId") && phub::packages::Media(*StringArg(*args,"entryId"));
    if (!args || args->size() != (media ? 3u : 2u)) return reply->Error("invalid");
    if (media) {
      const auto* scope = StringArg(*args,"mediaScope");
      if (!scope || !business_->MediaScope(*scope)) return reply->Error("consent_required");
    }
    if (action == "openRecent") {
      const auto* handle = StringArg(*args, "handle");
      const auto* request = StringArg(*args, "requestId");
      const auto* table = handle ? phub::packages::TableForHandle(*handle) : nullptr;
      if (!request || request->empty() || request->size() > 128 || !table) return reply->Error("invalid");
      if (!runtimes_.Open(table->app.id, handle->substr(handle->size()-32))) return reply->Error("stale_entry");
      Announce();
      return reply->Success();
    }
    if (action == "open") {
      const auto* entry = StringArg(*args, "entryId");
      const auto* request = StringArg(*args, "requestId");
      if (!entry || !request || request->empty() || request->size() > 128) return reply->Error("invalid");
      const auto previous = runtimes_.Sessions();
      const auto* task = runtimes_.Open(*entry,{},media);
      if (!task) return reply->Error("unavailable");
      bool reused = false;
      for (const auto& item : previous) {
        if (item.session == task->session) reused = true;
      }
      Announce();
      return reply->Success(Value(Map{{Value("sessionId"), Value(task->session)},
                                      {Value("generation"), Value(task->generation)},
                                      {Value("reused"), Value(reused)}}));
    }
    const auto* session = StringArg(*args, "sessionId");
    const auto* gen = Arg(*args, "generation");
    if (!session || !(std::get_if<int32_t>(gen) || std::get_if<int64_t>(gen))) return reply->Error("invalid");
    const bool ok = runtimes_.Control(*session, gen->LongValue(), action == "close");
    Announce();
    reply->Success(Value(ok));
  });
  if (!SetTimer(GetHandle(), kSessionTimer, 250, nullptr)) return false;
  SetChildContent(flutter_controller_->view()->GetNativeWindow());

  flutter_controller_->engine()->SetNextFrameCallback([&]() {
    this->Show();
  });

  // Flutter can complete the first frame before the "show window" callback is
  // registered. The following call ensures a frame is pending to ensure the
  // window is shown. It is a no-op if the first frame hasn't completed yet.
  flutter_controller_->ForceRedraw();

  return true;
}

void FlutterWindow::Announce() {
  if (!sink_) return;
  for (const auto& state : runtimes_.Sessions()) sink_->Success(Describe(state));
}

void FlutterWindow::Detach() {
  if (detached_) return;
  detached_ = true;
  business_.reset();
  sink_.reset();
  if (events_) events_->SetStreamHandler(nullptr);
  events_.reset();
  if (channel_) channel_->SetMethodCallHandler(nullptr);
  runtimes_.onStudio = nullptr;
  theme_.reset();
  channel_.reset();
  SetChildContent(nullptr);
  flutter_controller_.reset();
}

void FlutterWindow::OnDestroy() {
  if (GetHandle()) {
    runtimes_.onPet = nullptr;
    KillTimer(GetHandle(), kSessionTimer);
    Detach();
  }
  Win32Window::OnDestroy();
}

LRESULT
FlutterWindow::MessageHandler(HWND hwnd, UINT const message,
                              WPARAM const wparam,
                              LPARAM const lparam) noexcept {
  if (theme_ && (message == WM_DWMCOLORIZATIONCOLORCHANGED || message == WM_SYSCOLORCHANGE))
    theme_->InvokeMethod("changed", nullptr);
  if (message == WM_COMMAND && phub::pet::IsCommand(wparam)) {
    pet_.Command(static_cast<UINT>(wparam));
    return 0;
  }
  if (message == WM_ACTIVATE && LOWORD(wparam) != WA_INACTIVE && business_)
    business_->CheckAccount();
  if (message == WM_TIMER && wparam == kSessionTimer) {
    if (runtimes_.Poll()) Announce();
    if (detached_ && !runtimes_.Active()) DestroyWindow(hwnd);
    return 0;
  }
  if (message == WM_CLOSE && runtimes_.Active()) {
    // Leave only the message pump alive while a native game is running.
    ShowWindow(hwnd, SW_HIDE);
    Detach();
    return 0;
  }
  if (message == WM_DESTROY) Detach();
  // Give Flutter, including plugins, an opportunity to handle window messages.
  if (flutter_controller_) {
    std::optional<LRESULT> result =
        flutter_controller_->HandleTopLevelWindowProc(hwnd, message, wparam,
                                                      lparam);
    if (result) {
      return *result;
    }
  }

  switch (message) {
    case WM_FONTCHANGE:
      if (flutter_controller_) flutter_controller_->engine()->ReloadSystemFonts();
      break;
  }

  return Win32Window::MessageHandler(hwnd, message, wparam, lparam);
}
