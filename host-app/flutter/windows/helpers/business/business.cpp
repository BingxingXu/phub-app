#include <counter_config.h>
#include <nlohmann/json.hpp>
#include "../../../native/shared/recent_progress.h"
#include "../packages.h"
#include "business.h"
#include "account.h"
#include "market_icons.h"
#include "../../runner/runtime_manager.h"
#include "storage.h"
#ifdef PHUB_GAME_SESSION
#include "game_replays.h"
#endif
#ifdef PHUB_SCORE
#include "score_session.h"
#endif
#include "playback.h"
#include "../../../native/voice/speech.h"
#include <future>
#include "ble.h"
#ifdef PHUB_SCAN
#include "scan_camera.h"
#endif
#include <commctrl.h>
#include <mmsystem.h>
#include <sapi.h>
#include <flutter/method_channel.h>
#include <flutter/method_result_functions.h>
#include <map>
#include <flutter/standard_method_codec.h>
#if defined(_MSC_VER) && __has_include(<winrt/Windows.ApplicationModel.DataTransfer.h>) && __has_include(<shobjidl_core.h>)
#define PHUB_SYSTEM_SHARE 1
#include <shobjidl_core.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.ApplicationModel.DataTransfer.h>
#endif
#include <algorithm>
#include <chrono>
#include <deque>
#include <mutex>
#include <thread>
#include <unordered_set>

#ifdef PHUB_VIDEO_LIBRARY
#include "videos.h"
#endif
namespace phub {
namespace {
using Value = flutter::EncodableValue;
using Map = flutter::EncodableMap;
using List = flutter::EncodableList;
using Reply = std::unique_ptr<flutter::MethodResult<Value>>;
using local::Failure;

template<typename T>
const T& Argument(const Map& args, const char* key) {
  auto item = args.find(Value(key));
  if (item == args.end() || !std::holds_alternative<T>(item->second)) throw Failure{"invalid"};
  return std::get<T>(item->second);
}

const std::string& Text(const Map& args, const char* key) {
  return Argument<std::string>(args, key);
}

local::Target TargetFrom(const Map& args) {
  local::Target target{Text(args, "role"), {}};
  if (args.count(Value("thread"))) {
    target.thread = Text(args, "thread");
    if (target.thread.empty()) throw Failure{"invalid"};
  }
  return target;
}

// Worker never touches Flutter or owns its reply. A posted wakeup only asks
// the current window to drain its queue; no pointers travel through Win32.
enum class AuthOp { none, login, refresh, logout, mail, page, directory, service, ownerMarket };

struct Job {
  bool scoring = false;
  std::string engine = "local", cloudModel;
  local::CustomModel custom;
  std::atomic<bool> readRequested{false};
  std::atomic<int> score{-1};
  int scoreRevision = 0;
  local::ScoreRead Reader() {
    if (!scoring) return {};
    return [this]() -> std::pair<int, int> {
      readRequested = true;
      if (!PostMessageW(window, wake, 0, 0)) throw Failure{"failed"};
      const auto deadline = GetTickCount64() + 3000;
      while (!cancelled && GetTickCount64() < deadline) {
        int points = score.load();
        if (points >= 0) return {points, scoreRevision};
        Sleep(5);
      }
      throw Failure{"cancelled"};
    };
  }
  bool scanning = false;
#ifdef PHUB_SCAN
  std::shared_ptr<local::ScanCamera> camera;
  std::vector<uint8_t> preview;
  std::string scanCode;
  bool resumeScan = false;
#endif
  int weight = 0;
  std::shared_ptr<local::Photo> image;
  AuthOp auth = AuthOp::none;
  local::OwnerRequest ownerMarket;
  local::ServiceTransfer transfer;
  local::AccountPage page;
  local::Card card;
  std::string modelToken;
  std::vector<uint8_t> modelZip, pcm;
  bool IsPreview() const {
    return auth == AuthOp::directory && (page.action == "sample" || page.action == "recording");
  }
  local::Directory directory;
  bool enabled = false;
  local::Account account;
  std::string email, password;
  HWND window;
  UINT wake;
  std::string id;
  std::string prompt;
  local::Target target;
  std::vector<local::Message> history;
  std::string persona, scene, searchOwner;
  uint64_t revision = 0;
  uint64_t voice_generation = 0;
  bool externalSpeech = false;
  local::Path source;
  std::atomic<bool> cancelled{false};
  std::mutex mutex;
  std::string chunks;
  std::string answer;
  const char* failure = nullptr;
  bool finished = false;

  void Run() noexcept {
    try {
      if (scanning) {
#ifdef PHUB_SCAN
        if (scanCode.empty()) scanCode = local::ReadQR(camera.get(), image.get(), preview);
        if (!scanCode.empty() && !cancelled) answer = local::ResolveScan(scanCode, account);
#else
        throw Failure{"unavailable"};
#endif
      } else if (auth == AuthOp::ownerMarket) {
        ownerMarket.Run(account,cancelled);
      } else if (auth == AuthOp::service) {
        transfer.Run(account);
      } else if (auth == AuthOp::mail) {
        local::RequestMail(page.action, email, password);
      } else if (auth == AuthOp::directory) {
        if (page.action == "avatarPackage") {
          modelZip = local::RoleModelPackage(account,card);
        } else if (IsPreview() || page.action == "install") {
          pcm = local::RoleMedia(account, card, page.action == "install", page.action == "sample");
        } else directory.Fetch(account, page.action, id, enabled);
      } else if (auth == AuthOp::page) {
        page.Run(account);
      } else if (auth == AuthOp::logout) {
        local::Revoke(account);
      } else if (auth != AuthOp::none) {
        account = local::Authenticate(email, password, auth == AuthOp::refresh ? &account : nullptr);
      } else if (!source.empty()) {
        local::Install(source, cancelled, weight);
      } else {
        auto delta = [this](std::string text) {
          std::lock_guard<std::mutex> guard(mutex);
          bool notify = chunks.empty();
          chunks += text;
          if (notify) PostMessageW(window, wake, 0, 0);
        };
        // Keep the original question for history. Only the model input gets
        // a bounded, explicitly requested search result.
        auto question = prompt;
        if (!scoring && !PhPrivateCommand(prompt)) {
          const auto web = local::RigSearch{}.Lookup(searchOwner, "chat", prompt, cancelled);
          if (cancelled) throw Failure{"cancelled"};
          if (!web.empty()) {
            auto enriched = web + "\n" + prompt;
            if (std::count_if(enriched.begin(), enriched.end(),
                [](unsigned char c) { return (c & 0xc0) != 0x80; }) <= 2000)
              question = std::move(enriched);
          }
        }
        if (engine != "local") {
          const auto jpeg = image ? local::JpegURL(image->jpeg, true) : std::string();
          answer = local::RunHosted(question, cancelled, [&] {
            if (engine == "custom") {
              if (local::CustomModel::Load(account.owner).revision != custom.revision) throw Failure{"cancelled"};
              return custom.Send(persona, history, question, scene, cancelled, delta, jpeg);
            }
            return local::CloudChat(account, cloudModel, target.role, persona, history, question, scene, cancelled, delta, jpeg);
          }, jpeg);
        } else {
          answer = local::RunVerified(history, question, cancelled, delta, persona, scene, image.get(), Reader(), weight);
        }
        if (answer.find_first_not_of(" \t\r\n") == std::string::npos ||
            answer.find('\0') != std::string::npos) failure = "failed";
      }
    } catch (Failure error) {
      failure = error.code;
    } catch (...) {
      failure = "failed";
    }
    {
      std::lock_guard<std::mutex> guard(mutex);
      if (!password.empty()) SecureZeroMemory(password.data(), password.size());
      finished = true;
    }
    PostMessageW(window, wake, 0, 0);
  }
};

// Keep the buffer pinned until the audio driver has returned it. A stale
// MM_WOM_DONE after reset cannot finish a newer buffer still being rendered.
struct VoiceClip {
  HWAVEOUT output = nullptr;
  WAVEHDR header{};
  std::vector<uint8_t> buffer;
  Reply pending;
  bool speech = false;

  void Stop(bool finished = false) {
    if (output) {
      waveOutReset(output);
      if (header.dwFlags & WHDR_PREPARED) waveOutUnprepareHeader(output, &header, sizeof(header));
      waveOutClose(output);
      output = nullptr;
    }
    header = {};
    buffer.clear();
    auto reply = std::move(pending);
    const bool wasSpeech = std::exchange(speech,false);
    if (reply) reply->Success(wasSpeech ? Value(finished) : Value(Map{}));
  }

  void Play(HWND window, std::vector<uint8_t> bytes, Reply& reply, DWORD synthesized = 0) {
    Stop();
    if (bytes.empty() || bytes.size() % 2 || (synthesized ? bytes.size() > synthesized*240 :
        bytes.size() < 48000 || bytes.size() > 720000)) throw Failure{"invalid"};
    const DWORD rate = synthesized ? synthesized : 24000;
    WAVEFORMATEX format{WAVE_FORMAT_PCM, 1, rate, rate*2, 2, 16, 0};
    if (waveOutOpen(&output, WAVE_MAPPER, &format, reinterpret_cast<DWORD_PTR>(window),
                    0, CALLBACK_WINDOW) != MMSYSERR_NOERROR) {
      output = nullptr;
      throw Failure{"unavailable"};
    }
    buffer = std::move(bytes);
    header.lpData = reinterpret_cast<LPSTR>(buffer.data());
    header.dwBufferLength = static_cast<DWORD>(buffer.size());
    if (waveOutPrepareHeader(output, &header, sizeof(header)) != MMSYSERR_NOERROR ||
        waveOutWrite(output, &header, sizeof(header)) != MMSYSERR_NOERROR) {
      Stop();
      throw Failure{"unavailable"};
    }
    speech = synthesized != 0;
    pending = std::move(reply);
  }
};

struct Speaker {
  VoiceClip clip;
  HWND window = nullptr;
  struct Render {
    std::atomic<bool> cancelled{false}, ready{false};
    std::vector<uint8_t> bytes;
    Reply pending;
    DWORD rate = 16000;
    static int Output(void* context,const int16_t* pcm,int count,int rate) {
      auto& job = *static_cast<Render*>(context);
      if (job.cancelled) return 1;
      if (!count) return 0;
      if (!pcm || rate < 8000 || rate > 48000 || count < 0 || count > rate*120) return 1;
      job.rate = static_cast<DWORD>(rate);
      auto data = reinterpret_cast<const uint8_t*>(pcm);
      job.bytes.assign(data,data+count*2);
      return 0;
    }
    static int Emit(void* context, const int16_t* pcm, int count) {
      auto& job = *static_cast<Render*>(context);
      if (job.cancelled || !pcm || count != 200 || job.bytes.size() + 400 > 3840000) return 1;
      auto data = reinterpret_cast<const uint8_t*>(pcm);
      job.bytes.insert(job.bytes.end(),data,data+400);
      return 0;
    }
  };
  std::shared_ptr<Render> render;
  std::string owner;
  std::vector<std::future<void>> tasks;
  template<class F> void Run(F work) {
    tasks.erase(std::remove_if(tasks.begin(),tasks.end(),[](auto& task) {
      return task.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
    }),tasks.end());
    if (tasks.size() >= 8) throw Failure{"busy"};
    tasks.emplace_back(std::async(std::launch::async,std::move(work)));
  }
  std::string Mode() const { return currentVoice.substr(0,currentVoice.find(':')); }
  bool Native() const { return currentVoice == "LTVOX" || currentVoice == "MALE" ||
      currentVoice == "CHAT" || currentVoice == "TINY_FEMALE" || currentVoice == "TINY_MALE" || currentVoice.rfind("ZIP_",0) == 0; }
  void Download(const std::string& id,bool cancel) {
    auto root = local::VoiceDirectory();
    auto state = phub_voice_state(root.c_str(),id.c_str());
    if (!state.enabled) throw Failure{"invalid"};
    if (cancel) return phub_voice_cancel(id.c_str());
    if (state.installed || !phub_voice_start(id.c_str())) throw Failure{"busy"};
    try {
      Run([root,id] { phub_voice_install(root.c_str(),id.c_str(),local::FetchVoice); });
    } catch (...) {
      phub_voice_cancel(id.c_str());
      phub_voice_install(root.c_str(),id.c_str(),local::FetchVoice);
      throw;
    }
  }
  static std::string RoleChoice(const local::Guest& guest,const std::string& key,bool strict) {
    if (!guest.ValidNarration(key)) throw Failure{"invalid"};
    if (key.empty() || key == "LTVOX") return key;
    if (phub_voice_state(local::VoiceDirectory().c_str(),key.substr(0,key.find(':')).c_str()).installed) return key;
    if (strict) throw Failure{"unavailable"};
    return {};
  }
  void Synthesize(std::string text, Reply* reply, bool test, std::string choice = std::string()) {
    Stop();
    if (!window || !notify || text.empty() || text.size() > 12288) throw Failure{"unavailable"};
    auto job = std::make_shared<Render>();
    auto target = window;
    auto message = notify;
    if (choice.empty()) choice = currentVoice;
    Run([job,target,message,text=std::move(text),mode=choice.substr(0,choice.find(':')),selected=choice,user=owner] {
      try {
        std::wstring path(32768,L'\0');
        auto n = GetModuleFileNameW(nullptr,path.data(),static_cast<DWORD>(path.size()));
        if (n && n < path.size()) {
          path.resize(n);
          auto data = local::Path(path).parent_path() / L"data";
          if (mode == "LTVOX") {
            auto root = (data / L"models").u8string();
            if (!phub_ltvox(root.c_str(),text.data(),text.size(),Render::Emit,job.get())) job->bytes.clear();
          } else {
            std::string sample;
            size_t start = 0;
            if (selected != mode) {
              sample = local::ReadVoice(user,selected.substr(mode.size()+1));
              start = sample.find('\0');
              if (start == std::string::npos || ++start >= sample.size()) throw Failure{"invalid"};
            }
            auto assets = (data / L"tts").u8string();
            if (!phub_voice_render(local::VoiceDirectory().c_str(),assets.c_str(),mode.c_str(),text.c_str(),
                sample.c_str(),sample.empty() ? nullptr : reinterpret_cast<const uint8_t*>(sample.data()+start),
                sample.size()-start,Render::Output,job.get())) job->bytes.clear();
          }
        }
      } catch (...) { job->bytes.clear(); }
      job->ready = true;
      PostMessageW(target,message,0,0);
    });
    if (reply) job->pending = std::move(*reply);
    if (test) preview = MAXDWORD;
    render = std::move(job);
  }
  void FinishRender() {
    if (!render || !render->ready) return;
    auto job = std::move(render);
    try { clip.Play(window,std::move(job->bytes),job->pending,job->rate); }
    catch (...) {
      preview = 0;
      if (job->pending) job->pending->Error("unavailable");
    }
  }
  ISpVoice* voice = nullptr;
  const UINT notify = RegisterWindowMessageW(L"PHub.Business.v1.Voice");
  local::Playback<Reply> playback;
  bool replay = false;
  ULONG preview = 0;
  struct Option {
    std::string id, label;
    std::shared_ptr<ISpObjectToken> token;
  };
  std::vector<Option> voices;
  std::string currentVoice;

  static std::string TokenText(ISpObjectToken* token, bool key) {
    wchar_t* text = nullptr;
    const auto status = key ? token->GetId(&text) : token->GetStringValue(nullptr, &text);
    std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> free(text, CoTaskMemFree);
    if (FAILED(status) || !text || !*text) return {};
    const auto size = WideCharToMultiByte(CP_UTF8, 0, text, -1, nullptr, 0, nullptr, nullptr);
    if (size < 2 || size > 4096) return {};
    std::string utf8(size, '\0');
    if (!WideCharToMultiByte(CP_UTF8, 0, text, -1, utf8.data(), size, nullptr, nullptr)) return {};
    utf8.pop_back();
    return utf8;
  }

  void Enumerate() {
    if (voices.size() != 1) return;
    ISpObjectTokenCategory* category = nullptr;
    if (FAILED(CoCreateInstance(CLSID_SpObjectTokenCategory, nullptr, CLSCTX_INPROC_SERVER,
                                IID_ISpObjectTokenCategory, reinterpret_cast<void**>(&category)))) return;
    IEnumSpObjectTokens* tokens = nullptr;
    if (SUCCEEDED(category->SetId(SPCAT_VOICES, FALSE))) category->EnumTokens(nullptr, nullptr, &tokens);
    category->Release();
    if (!tokens) return;
    auto enumerator = std::shared_ptr<IEnumSpObjectTokens>(tokens, [](auto* p) { p->Release(); });
    while (voices.size() < 128) {
      ULONG fetched = 0;
      ISpObjectToken* raw = nullptr;
      if (enumerator->Next(1, &raw, &fetched) != S_OK || !raw) break;
      auto item = std::shared_ptr<ISpObjectToken>(raw, [](auto* p) { p->Release(); });
      const auto id = TokenText(raw, true);
      const auto name = TokenText(raw, false);
      if (!id.empty() && !name.empty()) voices.push_back({local::VoiceKey(id), name, item});
    }
  }

  void Choose(const std::string& id, bool required = false) {
    if (!required && currentVoice == id) return;
    auto mode = id.substr(0,id.find(':'));
    if (mode == "TINY_FEMALE" || mode == "TINY_MALE" || mode == "MALE" || mode == "CHAT" || mode == "ZIP_FAST" || mode == "ZIP_QUALITY") {
      auto state = phub_voice_state(local::VoiceDirectory().c_str(),mode.c_str());
      if (required && !state.installed) throw Failure{"unavailable"};
      Stop();
      currentVoice = state.installed ? id : "LTVOX";
      return;
    }
    if (id == "LTVOX" || !voice || voices.empty()) {
      if (required && id != "LTVOX") throw Failure{"unavailable"};
      Stop();
      currentVoice = "LTVOX";
      return;
    }
    if (!id.empty()) Enumerate();
    auto choice = std::find_if(voices.begin(), voices.end(), [&](const Option& option) { return option.id == id; });
    if (choice == voices.end()) {
      if (required) throw Failure{"invalid"};
      choice = voices.begin();
    }
    Stop();
    if (FAILED(voice->SetVoice(choice->token.get()))) {
      if (required) throw Failure{"unavailable"};
      return;
    }
    currentVoice = choice->id;
  }

  Value Settings(const local::Guest& guest) {
    Enumerate();
    List rows;
    std::string label = "LtVox · 内置中英双语";
    rows.emplace_back(Map{{Value("id"),Value("LTVOX")},{Value("title"),Value("LtVox")},
                          {Value("label"),Value("内置中英双语 · 16 kHz")},{Value("role"),Value(true)},{Value("installed"),Value(true)}});
    List samples;
    for (const auto& entry : guest.voiceSamples)
      samples.emplace_back(Map{{Value("id"),Value(entry.first)},{Value("name"),Value(entry.second)}});
    auto mode = Mode();
    struct Model { const char* id; const char* title; const char* label; bool sample; };
    const Model models[] = {{"TINY_FEMALE","Tiny Mix","中英双语女声",false},{"TINY_MALE","Tiny Mix","中英双语男声",false},
      {"MALE","AISHELL-3","中文男声",false},{"CHAT","MeloTTS","中英双语女声",false},
      {"ZIP_FAST","ZipVoice","快速 · 4 步",true},{"ZIP_QUALITY","ZipVoice","标准 · 8 步",true}};
    for (const auto& model : models) {
      auto state = phub_voice_state(local::VoiceDirectory().c_str(),model.id);
      if (!state.enabled) continue;
      if (mode == model.id) {
        auto custom = mode == currentVoice ? guest.voiceSamples.end() : guest.voiceSamples.find(currentVoice.substr(mode.size()+1));
        label = (custom == guest.voiceSamples.end() ? std::string(model.title) : custom->second) + " · " + model.label;
      }
      std::string status = state.downloading ? "下载与校验中 · " + std::to_string(state.percent) + "%" :
        state.failed ? "下载或验证失败，请重试" : "约 " + std::to_string(state.mib) + " MiB，建议使用无线网络";
      rows.emplace_back(Map{{Value("id"),Value(model.id)},{Value("title"),Value(model.title)},
        {Value("label"),Value(model.label)},{Value("sample"),Value(model.sample)},{Value("status"),Value(status)},
        {Value("role"),Value(true)},{Value("installed"),Value(state.installed!=0)},{Value("downloading"),Value(state.downloading!=0)}});
    }
    for (const auto& option : voices) {
      if (option.id == currentVoice) label = option.label;
      rows.emplace_back(Map{{Value("id"), Value(option.id.empty() ? "default" : option.id)},
                            {Value("title"), Value("系统")}, {Value("label"), Value(option.label)},
                            {Value("installed"), Value(true)}});
    }
    return Value(Map{{Value("mode"), Value(mode.empty() ? "default" : mode)},
                     {Value("sample"),mode == currentVoice ? Value() : Value(currentVoice.substr(mode.size()+1))},
                     {Value("samples"),Value(samples)},
                     {Value("voices"), Value(rows)}, {Value("label"), Value(label)},
                     {Value("systemOnly"), Value(true)}, {Value("online"), Value(false)},
                     {Value("playing"), Value(preview != 0)}});
  }

  void Init(HWND target) {
    window = target;
    replay = notify != 0;
    currentVoice = "LTVOX";
    if (FAILED(CoCreateInstance(CLSID_SpVoice, nullptr, CLSCTX_INPROC_SERVER,
                                IID_ISpVoice, reinterpret_cast<void**>(&voice)))) return;
    ISpObjectToken* token = nullptr;
    if (FAILED(voice->GetVoice(&token)) || !token) {
      voice->Release();
      voice = nullptr;
      return;
    }
    voices.push_back({"", "默认声音", std::shared_ptr<ISpObjectToken>(token, [](auto* p) { p->Release(); })});
    const auto end = SPFEI(SPEI_END_INPUT_STREAM);
    if (FAILED(voice->SetNotifyWindowMessage(window,notify,0,0)) || FAILED(voice->SetInterest(end,end))) {
      voices.clear();
      voice->Release();
      voice = nullptr;
    }
  }

  ~Speaker() {
    phub_weight_cancel();
    if (render) render->cancelled = true;
    for (auto id : {"TINY_FEMALE","MALE","CHAT","ZIP_FAST","VIDEO_AUDIO","VIDEO_ASR"}) phub_voice_cancel(id);
    tasks.clear();
    if (voice) voice->Release(); }

  void Stop() {
    auto job = std::move(render);
    if (job) {
      job->cancelled = true;
    }
    clip.Stop();
    preview = 0;
    auto old = playback.Stop();
    if (voice) voice->Speak(nullptr, SPF_ASYNC | SPF_PURGEBEFORESPEAK, nullptr);
    if (old) old->Success(Value(false));
    if (job && job->pending) job->pending->Success(Value(false));
  }

  bool Speak(const std::wstring& text, ULONG* stream) {
    // Speech content is plain text, never SAPI markup or a filename.
    return voice && SUCCEEDED(voice->Speak(text.c_str(), SPF_ASYNC | SPF_PURGEBEFORESPEAK |
                                           SPF_IS_NOT_XML, stream));
  }

  void Replay(const std::string& text, Reply& result, const std::string& choice = std::string()) {
    if (!choice.empty()) return Synthesize(text,&result,false,choice);
    if (Native()) return Synthesize(text,&result,false);
    const auto plain = local::Wide(text);
    Stop();
    ULONG stream = 0;
    if (!Speak(plain, &stream)) throw Failure{"unavailable"};
    playback.Begin(stream, std::move(result));
  }

  void Drain() {
    // Only end-of-stream notifications are subscribed, with no owned payload.
    SPEVENT event{};
    ULONG received = 0;
    for (;;) {
      const auto read = voice->GetEvents(1, &event, &received);
      if (FAILED(read)) {
        auto pending = playback.Stop();
        if (pending) pending->Error("unavailable");
        return;
      }
      if (!received) return;
      if (event.eEventId != SPEI_END_INPUT_STREAM) continue;
      if (preview == event.ulStreamNum) preview = 0;
      auto result = playback.End(event.ulStreamNum);
      if (!result) continue;
      SPVOICESTATUS status{};
      if (FAILED(voice->GetStatus(&status, nullptr)) || FAILED(status.hrLastResult))
        result->Error("unavailable");
      else
        result->Success(Value(true));
    }
  }
};
}  // namespace

#ifdef PHUB_SYSTEM_SHARE
// One registration per HWND. Revoke before replacing the request or closing the window.
class SystemShare {
  using Manager = winrt::Windows::ApplicationModel::DataTransfer::DataTransferManager;
  winrt::com_ptr<IDataTransferManagerInterop> interop_;
  Manager manager_{nullptr};
  Manager::DataRequested_revoker request_;

 public:
  void Init(HWND window) noexcept {
    try {
      interop_ = winrt::get_activation_factory<Manager, IDataTransferManagerInterop>();
      winrt::check_hresult(interop_->GetForWindow(window, winrt::guid_of<Manager>(), winrt::put_abi(manager_)));
    } catch (...) { manager_ = nullptr; }
  }

  bool Available() const { return static_cast<bool>(manager_); }

  void Reset() { request_.revoke(); }

  void Show(HWND window, const std::string& text) {
    if (!Available()) throw Failure{"unavailable"};
    request_.revoke();
    try {
      request_ = manager_.DataRequested(winrt::auto_revoke,
          [message = winrt::to_hstring(text)](const auto&, const auto& event) mutable {
            const auto data = event.Request().Data();
            data.Properties().Title(L"PHub");
            data.SetText(message);
            message = winrt::hstring{};
          });
      winrt::check_hresult(interop_->ShowShareUIForWindow(window));
    } catch (...) {
      request_.revoke();
      throw Failure{"unavailable"};
    }
  }
};
#endif

struct WindowsBusiness::Impl {
#ifdef PHUB_VIDEO_LIBRARY
  video::Library videos;
#endif
  HWND window;
  RuntimeManager& runtimes;
  const UINT portraitReady = RegisterWindowMessageW(L"PHub.Business.v1.Portrait");
  const UINT wake = RegisterWindowMessageW(L"PHub.Business.v1.Drain");
  std::string scope = local::Scope();
  local::Account account;
  std::vector<Entry> Companions() const {
    std::vector<Entry> apps;
#ifdef PHUB_GAME_COMPANION
    for (const auto& entry : runtimes.Catalog())
      if (entry.reason.empty() && packages::Companion(entry.id)) apps.push_back(entry);
#endif
    return apps;
  }
  bool picking = false;
#ifdef PHUB_SCAN
  std::shared_ptr<local::ScanCamera> camera;
  std::string pendingScan, scanOwner;
  ULONGLONG scanExpiry = 0;
  UINT_PTR ScanTimer() const { return reinterpret_cast<UINT_PTR>(&scanExpiry); }
  bool CanResumeScan() const {
    return !pendingScan.empty() && account.SignedIn() && scanOwner == account.owner && GetTickCount64() < scanExpiry;
  }
  void StopScan() {
    KillTimer(window, ScanTimer());
    pendingScan.clear();
    scanOwner.clear();
    scanExpiry = 0;
    if (job && job->scanning) job->cancelled = true;
    if (camera) camera->Stop();
    camera.reset();
  }
  bool CanScan(const std::string& id = std::string()) const {
    for (const auto& entry : runtimes.Catalog()) {
      if ((entry.runtime == "lynx" || packages::WebMarket(entry.id)) && entry.reason.empty() && (id.empty() || id == entry.id)) return true;
    }
    return false;
  }
#else
  void StopScan() {}
#endif
  std::shared_ptr<local::Photo> attachment;
  local::Target attachmentTarget;
  std::string attachmentToken, attachmentEngine;
  std::string photoId, photo, rolePhoto, rolePhotoId, rolePhotoTarget;
  std::string zipToken, zipTarget, zipDigest;
  std::vector<uint8_t> zipBytes;
  void DiscardModel() {
    zipToken.clear();
    zipTarget.clear();
    zipDigest.clear();
    std::vector<uint8_t>().swap(zipBytes);
  }
  bool restored = false;
  ULONGLONG retryAfter = 0;
  flutter::MethodChannel<Value> channel;
  flutter::MethodChannel<Value> agent;
  struct AgentCall {
    std::string task, instance, owner, op, query, mime;
    std::vector<uint8_t> body;
    std::atomic<bool> cancelled{false};
    std::mutex mutex;
    std::vector<std::string> chunks;
    bool done=false;
    Value answer;
    const char* failure=nullptr;
    Reply reply;
  };
  std::vector<std::shared_ptr<AgentCall>> agents;
  std::map<std::string,std::string> launches;
  void EndAgent(const std::string& session) {
    auto it=launches.find(session);
    if (it==launches.end()) return;
    for (auto& work:agents) if(work->instance==session) work->cancelled=true;
    Map args{{Value("owner"),Value(account.SignedIn()?account.owner:"windows-guest-v1")},
             {Value("app"),Value(it->second)},{Value("instance"),Value(session)}};
    launches.erase(it);
    DrainAgents();
    agent.InvokeMethod("close",std::make_unique<Value>(args));
  }
  void BindAgent() {
    runtimes.onRigClose=[this](const std::string& id){EndAgent(id);};
    runtimes.onRig=[this](std::string app,std::string session,std::string raw,bool foreground,RuntimeManager::RigReply reply){
      const auto failure=R"({"ok":false,"error":"runtime"})";
      if (app.empty() || session.empty() || !CheckAccount()) return reply(failure);
      if (!foreground) {
        const auto request = nlohmann::json::parse(raw, nullptr, false);
        if (!request.is_object() || !request.contains("op") ||
            (request["op"] != "poll" && request["op"] != "resolve" && request["op"] != "cancel"))
          return reply(R"({"ok":false,"error":"background"})");
      }
      launches[session]=app;
      Map args{{Value("owner"),Value(account.SignedIn()?account.owner:"windows-guest-v1")},
               {Value("instance"),Value(session)},{Value("app"),Value(app)},{Value("raw"),Value(raw)}};
      auto result=std::make_unique<flutter::MethodResultFunctions<Value>>(
        [reply,failure](const Value* value){
          auto answer=value?std::get_if<std::string>(value):nullptr;
          reply(answer?*answer:failure);
        },
        [reply,failure](const std::string&,const std::string&,const Value*){reply(failure);},
        [reply,failure](){reply(failure);});
      agent.InvokeMethod("request",std::make_unique<Value>(args),std::move(result));
    };
    agent.SetMethodCallHandler([this](const auto& call,Reply result){
      try {
        const auto& args=std::get<Map>(*call.arguments());
        const auto& id=Text(args,"task");
        const auto& session=Text(args,"instance");
        if(call.method_name()=="cancel"){
          for(auto& work:agents) if(work->task==id && work->instance==session) work->cancelled=true;
          DrainAgents();
          return result->Success();
        }
        if(!CheckAccount() || !launches.count(session) || !account.SignedIn() || Text(args,"owner")!=account.owner)
          return result->Error("unauthorized");
        if(agents.size()>=16) return result->Error("busy");
        auto work=std::make_shared<AgentCall>();
        work->instance=session; work->owner=account.owner; work->task=id;
        if(call.method_name()=="search") {
          work->op="search"; work->query=Text(args,"query");
        } else if(call.method_name()=="post") {
          work->op=Text(args,"op"); work->mime=Text(args,"mime");
          work->body=Argument<std::vector<uint8_t>>(args,"body");
        } else return result->NotImplemented();
        agents.push_back(work);
        work->reply=std::move(result);
        try {
          // The worker retains no Flutter/window owner. Only the platform
          // thread drains results; cancellation never blocks window shutdown.
          std::thread([work,credentials=account,hwnd=window,signal=wake] {
            Value answer;
            const char* error=nullptr;
            try {
              if(work->op=="search") answer=Value(local::RigSearch{}.Lookup(work->owner,"chat","/search "+work->query,work->cancelled));
              else answer=Value(local::RigPost(credentials,work->op,work->mime,std::move(work->body),work->cancelled,
                [&](std::string data) {
                  std::lock_guard<std::mutex> guard(work->mutex);
                  if(work->cancelled) throw Failure{"cancelled"};
                  work->chunks.emplace_back(std::move(data));
                  if(work->chunks.size()==1) PostMessageW(hwnd,signal,0,0);
                }));
            } catch(const Failure& e){error=e.code;} catch(...){error="model_failed";}
            std::lock_guard<std::mutex> guard(work->mutex);
            work->done=true; work->answer=std::move(answer); work->failure=error;
            if(!work->cancelled) PostMessageW(hwnd,signal,0,0);
          }).detach();
        } catch(...) {
          agents.pop_back();
          work->reply->Error("unavailable");
        }
      }catch(...){ if(result) result->Error("invalid_request"); }
      DrainAgents();
    });
  }
  void DrainAgents() {
    for(auto it=agents.begin();it!=agents.end();) {
      auto work=*it;
      std::vector<std::string> chunks;
      bool done;
      {
        std::lock_guard<std::mutex> guard(work->mutex);
        chunks.swap(work->chunks);
        done=work->done;
      }
      if(work->cancelled || work->owner!=account.owner || !launches.count(work->instance)){
        work->cancelled=true;
        work->reply->Error("cancelled");
        work->reply.reset();
        it=agents.erase(it);
        continue;
      }
      for(auto& chunk:chunks) {
        Map packet{{Value("task"),Value(work->task)},{Value("data"),Value(chunk)}};
        agent.InvokeMethod("chunk",std::make_unique<Value>(packet));
      }
      if(!done){++it;continue;}
      if(work->failure) work->reply->Error(work->failure);
      else work->reply->Success(work->answer);
      work->reply.reset();
      it=agents.erase(it);
    }
  }
  Speaker speaker;
#ifdef PHUB_BLE
  std::unique_ptr<local::BleSession> ble;
  void CloseDevices() {
    if (!ble) return;
    KillTimer(window, reinterpret_cast<UINT_PTR>(this));
    ble.reset();
  }

  Value Devices(const Map& args) {
    if (Text(args, "page") != "devices") throw Failure{"unavailable"};
    const auto& action = Text(args, "action");
    if (action == "close") {
      CloseDevices();
      return Value(Map{});
    }
    if (!Foreground()) {
      CloseDevices();
      if (action != "list" && action != "stop") throw Failure{"foreground_required"};
      return Value(Map{{Value("status"), Value("回到 PHub 后可重新扫描。")}});
    }
    if (!available || !local::BleSession::Available()) throw Failure{"unavailable"};
    if (action == "radioRecords" || action == "radioSave" || action == "radioForget") {
      const auto key = action == "radioRecords" ? std::string() : Text(args, "key");
      if (action != "radioRecords" &&
          (key.empty() || key.size() > 15 || key.find_first_not_of("0123456789") != key.npos))
        throw Failure{"invalid"};
      const auto name = action == "radioSave" ? Text(args, "name") : std::string();
      if (action == "radioSave" && (name.empty() || name.size() > 320)) throw Failure{"invalid"};
      local::SavedDevices links;
      auto records = local::DeviceBookmarks(account.owner, key, name,
          args.count(Value("binding")) ? Text(args, "binding") : std::string(), &links);
      List items;
      for (const auto& row : records)
        items.emplace_back(Map{{Value("id"),Value(row.first)}, {Value("title"),Value(row.second)},
                               {Value("installation"),Value(links[row.first])}});
      return Value(Map{{Value("items"),Value(items)}});
    }
    if (!ble) {
      auto next = std::make_unique<local::BleSession>();
      if (!SetTimer(window, reinterpret_cast<UINT_PTR>(this), 500, nullptr)) throw Failure{"unavailable"};
      ble = std::move(next);
    }
    if (action == "probe") {
      auto token = ble->Inspect(account.owner,Text(args,"id"));
      return Value(Map{{Value("probe"),Value(token)},{Value("probing"),Value(true)}});
    }
    if (action == "cancelProbe") {
      ble->CancelProbe(Text(args,"id"),Text(args,"probe"));
      return Value(Map{});
    }
    if (action == "bind") {
      ble->Bind(account.owner,Text(args,"id"),Text(args,"ticket"),Text(args,"name"),
                args.count(Value("binding")) ? Text(args,"binding") : std::string());
      return Value(Map{});
    }
    if (action == "probeStatus") {
      const auto& job = ble->ProbeStatus(Text(args,"id"),Text(args,"probe"));
      if (job.Active()) return Value(Map{{Value("probing"),Value(true)}});
      List services;
      for (const auto& service : job.services) {
        List rows;
        for (const auto& entry : service.characteristics)
          rows.emplace_back(Map{{Value("uuid"),Value(entry.first)}, {Value("properties"),Value(entry.second)}});
        services.emplace_back(Map{{Value("uuid"),Value(service.uuid)}, {Value("characteristics"),Value(std::move(rows))}});
      }
      return Value(Map{{Value("ticket"),Value(job.ticket)}, {Value("name"),Value(job.name)},
          {Value("modelBytes"),Value(job.modelBytes)},
          {Value("verified"),Value(false)}, {Value("recognition"),Value("已完成只读检测")},
          {Value("services"),Value(std::move(services))}});
    }
    const bool specific = action == "connect" || action == "disconnect";
    if (action == "remember" || action == "forget")
      ble->Bookmark(account.owner, Text(args, "id"), action == "remember");
    else ble->Act(action, specific ? Text(args, "id") : "", account.owner);
    List rows;
    ble->Rows(account.owner, [&](const auto& id, const auto& name, const auto& description, bool availableRow,
                  bool connected, bool pendingRow, bool remembered, bool reconnectable, const std::string& binding) {
      rows.emplace_back(Map{{Value("id"), Value(id)}, {Value("title"), Value(name)},
                            {Value("description"), Value(description)}, {Value("available"), Value(availableRow)},
                            {Value("connected"), Value(connected)}, {Value("pending"), Value(pendingRow)},
                            {Value("installation"), Value(binding)}, {Value("reconnectable"), Value(reconnectable)}, {Value("remembered"), Value(remembered)}});
    });
    return Value(Map{{Value("items"), Value(rows)}, {Value("scanning"), Value(ble->Scanning())},
                     {Value("status"), Value(ble->Status())}});
  }
#else
  void CloseDevices() {}
#endif
#ifdef PHUB_SYSTEM_SHARE
  SystemShare share;
#endif
  local::Target selected{local::kBuiltin, {}};
  local::Drafts drafts;
  local::Directory directory;
  std::map<std::string, local::Archive> archives;
  std::unique_ptr<Job> job;
  std::string selectedEngine = "local", customRevision;

  std::vector<std::pair<std::string, std::string>> models;

  bool CloudReady() const { return available && local::LoginConfigured() && account.SignedIn(); }

  Map NetworkSettings() const {
    const auto route = local::ProxySetting();
    const auto manual = route != "system" && route != "direct";
    return Map{{Value("enabled"), Value(route != "direct")}, {Value("available"), Value(true)},
               {Value("address"), Value(manual ? route : "")}, {Value("system"), Value("（由系统决定）")},
               {Value("httpOnly"), Value(true)}, {Value("canTest"), Value(available && local::CatalogConfigured())}};
  }

  std::atomic<bool> refreshCancelled{false};
  std::future<bool> catalogRefresh;
  bool refreshFailed = false;
  int lastWeight = -1;
  std::string speedId;
  std::atomic<bool> speedCancelled{false};
  std::future<ModelSpeed> measurement;
  ModelSpeed speed;
  bool speedFailed = false;

  void CancelBenchmark() {
    speedCancelled = true;
    speed = {};
    speedFailed = false;
  }

  bool Measuring() {
    if (!measurement.valid()) return false;
    if (measurement.wait_for(std::chrono::seconds(0)) != std::future_status::ready) return true;
    ModelSpeed result;
    try { result = measurement.get(); } catch (...) {}
    if (!speedCancelled) {
      speed = result;
      speedFailed = !result.count;
    }
    return false;
  }

  void StartBenchmark(const std::string& id) {
    if (!Foreground()) throw Failure{"foreground_required"};
    if (job || Measuring() || WeightBusy()) throw Failure{"busy"};
    const auto index = local::WeightIndex(id);
    if (!local::ModelPresent(index)) throw Failure{"invalid"};
    speedId = id;
    lastWeight = -1;
    refreshFailed = false;
    speedCancelled = false;
    speedFailed = false;
    speed = {};
    measurement = std::async(std::launch::async, local::BenchmarkVerified, std::cref(speedCancelled),index);
  }

  bool Refreshing() {
    if (!catalogRefresh.valid()) return false;
    if (catalogRefresh.wait_for(std::chrono::seconds(0)) != std::future_status::ready) return true;
    refreshFailed = !catalogRefresh.get() && !refreshCancelled;
    return false;
  }

  bool WeightBusy() {
    if (Refreshing()) return true;
    for (int i = 0; i < phub_weight_count(); ++i)
      if (phub_weight_state(i).downloading) return true;
    return false;
  }

  static int Vision(int index) {
#ifdef PHUB_VISION
    return index < 0 ? -1 : phub_weight_info(index).projector;
#else
    (void)index;
    return -1;
#endif
  }

  static int WeightTarget(const std::string& id, bool vision) {
    const int index = local::WeightIndex(id);
    if (index < 0 || (vision && (!local::ModelPresent(index) || Vision(index) < 0))) throw Failure{"invalid"};
    return vision ? Vision(index) : index;
  }

  void DownloadWeight(int index) {
    if (local::ModelPresent(index)) throw Failure{"invalid"};
    lastWeight = index;
    const auto root = local::ModelDirectory();
    const int extra = Vision(index);
    const bool bundle = extra >= 0 && !local::ModelPresent(extra);
    if (!(bundle ? phub_weight_start_bundle(index) : phub_weight_start(index))) throw Failure{"busy"};
    try {
      speaker.Run([root,index] { phub_weight_install(root.c_str(),index,local::FetchVoice); });
    } catch (...) {
      phub_weight_cancel();
      phub_weight_install(root.c_str(),index,local::FetchVoice);
      throw;
    }
  }

  Value ModelSettings() {
    const auto guest = local::LoadGuest(account.owner);
    List rows;
    for (const auto& model : models)
      rows.emplace_back(Map{{Value("id"), Value(model.first)}, {Value("label"), Value(model.second)}});
    Map result{{Value("engine"), Value(guest.engine)}, {Value("cloud"), Value(CloudReady())},
               {Value("cloudModels"), Value(rows)}};
    if (!guest.cloudModel.empty()) result.emplace(Value("selected"), Value(guest.cloudModel));
    const int selectedIndex = local::SelectedWeight(guest.localModel);
    if (guest.engine == "local" && selectedIndex >= 0)
      result.emplace(Value("local"),Value(phub_weight_info(selectedIndex).id));
    const bool measuring = Measuring();
    const bool refreshing = Refreshing();
    bool working = measuring || refreshing;
    List items;
    for (int i = 0; i < phub_weight_count(); ++i) {
      const auto item = phub_weight_info(i);
      if (!*item.title) continue;
      const int extra = Vision(i);
      Map row{{Value("name"),Value(item.id)}, {Value("title"),Value(item.title)},
              {Value("description"),Value(std::string(item.id) == "miniCPM" ? "MiniCPM5 1B · Q4_K_M" : "Qwen3.5 0.8B · Q4_K_M")},
              {Value("bytes"),Value(item.bytes)}, {Value("ready"),Value(local::ModelPresent(i))},
              {Value("removable"),Value(local::RemovableWeight(i))}};
      if (extra >= 0) {
        row.emplace(Value("vision"),Value(local::ModelPresent(extra)));
        row.emplace(Value("visionBytes"),Value(phub_weight_info(extra).bytes));
      }
      items.emplace_back(row);
      for (int part : {i, extra}) {
        if (part < 0) continue;
        const auto state = phub_weight_state(part);
        if (!state.downloading) continue;
        working = true;
        result.emplace(Value("operation"),Value("download"));
        result.emplace(Value("workingOn"),Value(item.id));
        result.emplace(Value("progress"),Value(state.percent));
      }
    }
    result.emplace(Value("models"),Value(items));
    result.emplace(Value("modelCatalog"),Value(true));
    result.emplace(Value("supported"),Value(true));
    result.emplace(Value("working"),Value(working));
    result.emplace(Value("failed"),Value(refreshFailed || (lastWeight >= 0 &&
        phub_weight_state(lastWeight).failed && (!local::ModelPresent(lastWeight) ||
        (Vision(lastWeight) >= 0 && !local::ModelPresent(Vision(lastWeight)))))));
    if (refreshing) result.emplace(Value("operation"),Value("refresh"));
    if (measuring || speed.count) result.emplace(Value("workingOn"),Value(speedId));
    if (measuring) result.emplace(Value("operation"), Value("benchmark"));
    if (speedFailed) result.emplace(Value("benchmarkFailed"), Value(true));
    if (speed.count) {
      result.emplace(Value("speed"), Value(Map{{Value("count"),Value(speed.count)},
          {Value("rate"),Value(speed.rate)},{Value("firstMs"),Value(speed.firstMs)}}));
    }
    return Value(result);
  }

  void SelectEngine(const std::string& name, const std::string& revision = std::string(), bool modelChanged = false) {
    if (!modelChanged && name == selectedEngine && (name != "custom" || revision == customRevision)) return;
    selectedEngine = name;
    customRevision = revision;
    if (job && !job->prompt.empty()) job->cancelled = true;
    attachment.reset();
    speaker.Stop();
#ifdef PHUB_SCORE
    if (service) {
      service->local = name == "local";
      service->Release("");
      ScoreChanged();
    }
#endif
  }
#ifdef PHUB_SCORE
  std::unique_ptr<local::ScoreSession> service;
  UINT_PTR ServiceTimer() const { return reinterpret_cast<UINT_PTR>(&service); }

  void ScoreChanged(bool finishing = false) {
    if (!finishing && job && job->scoring && (!service || !service->claimed || !service->Granted()))
      job->cancelled = true;
    if (service) channel.InvokeMethod("scoreChanged", std::make_unique<Value>(Map{
      {Value("scope"), Value(scope)}, {Value("value"), service->Snapshot()}}));
  }
  void CloseService() noexcept {
    KillTimer(window, ServiceTimer());
    if (job && job->scoring) job->cancelled = true;
    service.reset();
  }
  void CheckService(bool suspend = false) noexcept {
    if (!service) return;
    try {
      if (suspend || !CheckAccount()) {
        if (service) service->Suspend();
      } else if (!service->Check(Foreground())) return;
      ScoreChanged();
    } catch (...) {
      try {
        if (service) {
          service->Suspend();
          ScoreChanged();
        }
      } catch (...) { CloseService(); }
    }
  }
  Value Services(const Map& args) {
    if (!available) throw Failure{"unavailable"};
    const auto& action = Text(args, "action");
    CheckService();
    if (scope != Text(args, "scope")) throw Failure{"account_changed"};
    if (action == "open") {
      if (!Foreground()) throw Failure{"foreground_required"};
      const PhCounter* selected = nullptr;
      if (args.count(Value("serviceId"))) {
        const auto& id = Text(args, "serviceId");
        for (const auto& row : phCounters) if (id == row.id) selected = &row;
      } else if (phCounters.size() == 1) selected = &phCounters.front();
      if (!selected) throw Failure{"invalid"};
      if (service && &service->Profile() != selected) throw Failure{"busy"};
      if (!service) {
        service = std::make_unique<local::ScoreSession>(account.owner, *selected);
        service->local = selectedEngine == "local";
        if (!SetTimer(window, ServiceTimer(), 1000, nullptr)) {
          CloseService();
          throw Failure{"unavailable"};
        }
      }
      return service->Snapshot();
    }
    if (!service || Text(args, "session") != service->id) throw Failure{"invalid"};
    if (action == "close") {
      CloseService();
      return Value(Map{});
    }
    if (!Foreground()) throw Failure{"foreground_required"};
    try { service->Perform(action, Argument<int32_t>(args, "sequence")); }
    catch (...) { ScoreChanged(); throw; }
    ScoreChanged();
    return service->Snapshot();
  }
#else
  void CloseService() noexcept {}
  void CheckService(bool = false) noexcept {}
#endif
  std::thread worker;
  struct ImageRequest {
    std::string id, hash, scope;
    bool offline;
    Reply reply;
  };
  std::deque<ImageRequest> images;
  std::map<std::string, std::vector<uint8_t>> imageCache;
  uint64_t cacheGeneration = 0;
  uint64_t loadingGeneration = 0;
  std::thread imageWorker;
  std::vector<uint8_t> pixels;
  std::atomic<bool> imageDone{false};
  Reply pending;
  Reply stopping;
  Reply scanStopping;
  std::unordered_set<std::string> seen;
  bool available = false;

  struct MarketTask {
    std::string owner, identity, method, query;
    std::set<std::string> supported;
    bool refreshIcons = false;
    local::MarketOffer offer;
    std::vector<local::MarketOffer> offers;
    std::vector<local::MarketCopy> copies;
    local::StagedPackage stage;
    List rows;
    Reply reply;
    std::atomic<bool> cancelled{false}, done{false};
    const char* failure = nullptr;

    void Run(HWND window, UINT wake) noexcept {
      try {
        if (method == "market") offers = local::BrowseMarket(owner, query, supported, cancelled);
        else if (method == "installedIcons") {
          copies = local::MarketCopies(owner);
          if (refreshIcons && !copies.empty()) offers = local::BrowseMarket(owner, "", supported, cancelled);
        } else if (method == "downloads") copies = local::MarketCopies(owner);
        else {
          const auto data = local::ObtainMarket(offer, cancelled);
          if (!cancelled) stage.Prepare(owner, offer.target, data);
        }
      } catch (Failure error) { failure = error.code; }
      catch (...) { failure = "failed"; }
      done = true;
      PostMessageW(window, wake, 0, 0);
    }
  };
  std::unique_ptr<MarketTask> listing, queuedListing;
  std::thread listingWorker;
  std::map<std::string,local::MarketOffer> privateOffers;
  local::InstalledIcons icons;
  std::map<std::string, local::MarketOffer> offers;
  std::map<std::string, local::MarketCopy> downloads;

  void CancelMarket() {
    privateOffers.clear();
    offers.clear();
    downloads.clear();
    if (listing) listing->cancelled = true;
    if (queuedListing) {
      auto old = std::move(queuedListing);
      old->reply->Error("cancelled");
    }
  }

  bool Running(const std::string& id) const {
    for (const auto& item : runtimes.Sessions())
      if (item.entry == id && item.state != "closed" && item.state != "failed") return true;
    return false;
  }

  void StartMarket(std::unique_ptr<MarketTask> task) {
    try { listingWorker = std::thread(&MarketTask::Run, task.get(), window, wake); }
    catch (...) { return task->reply->Error("failed"); }
    listing = std::move(task);
  }

  void Market(const std::string& method, const Map& args, Reply& reply) {
    auto task = std::make_unique<MarketTask>();
    task->method = method;
    task->owner = account.owner;
    task->identity = scope;
    if (listing && local::MarketBusy(listing->method, queuedListing ? queuedListing->method : "", method))
      throw Failure{"busy"};
    if (method == "remove") {
      const auto it = downloads.find(Text(args, "id"));
      if (it == downloads.end()) throw Failure{"invalid"};
      if (Running(it->second.target)) throw Failure{"busy"};
      if (listing) listing->cancelled = true;
      local::RemovePackage(task->owner, it->second.target, it->second.revision);
      downloads.clear();
      offers.clear();
      return reply->Success(Value(true));
    }
    if (method == "installedIcons") {
      task->refreshIcons = Argument<bool>(args, "refresh");
      for (const auto& entry : runtimes.Catalog())
        if (entry.reason.empty() && (entry.runtime == "lynx" || packages::WebMarket(entry.id))) task->supported.insert(entry.id);
    } else if (method == "market") {
      offers.clear();
      const auto fold = [](std::string value) {
        for (auto& c : value) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c + ('a' - 'A'));
        return value;
      };
      task->query = Text(args, "query");
      if (local::Wide(task->query).size() > 256) throw Failure{"invalid"};
      const auto filter = fold(task->query);
      for (const auto& entry : runtimes.Catalog()) {
        if (entry.reason.empty() && (entry.runtime == "lynx" || packages::WebMarket(entry.id))) task->supported.insert(entry.id);
        if (fold(entry.title + " " + entry.id + " " + entry.description + " " + entry.runtime).find(filter) ==
            std::string::npos) continue;
        const bool ready = entry.reason.empty();
        Map row{{Value("id"), Value(entry.id)}, {Value("title"), Value(entry.title)},
                {Value("description"), Value(entry.description)}, {Value("available"), Value(ready)},
                {Value("installed"), Value(ready)}};
        if (!ready) row.emplace(Value("reason"), Value(entry.reason));
        task->rows.emplace_back(row);
      }
      if (!available || !local::CatalogConfigured()) return reply->Success(Value(task->rows));
    } else if (method == "downloads") {
      downloads.clear();
    } else {
      const auto found = offers.find(Text(args, "id"));
      if (found == offers.end()) throw Failure{"invalid"};
      task->offer = found->second;
      if (Running(task->offer.target)) throw Failure{"busy"};
    }
    if (!available) throw Failure{"unavailable"};
    task->reply = std::move(reply);
    if (!listing) return StartMarket(std::move(task));
    listing->cancelled = true;
    auto old = std::move(queuedListing);
    queuedListing = std::move(task);
    if (old) old->reply->Error("cancelled");
  }

  void FinishMarket() {
    if (!listing || !listing->done) return;
    listingWorker.join();
    auto task = std::move(listing);
    auto result = std::move(task->reply);
    if (queuedListing) StartMarket(std::move(queuedListing));
    if (task->cancelled) return result->Error("cancelled");
    if (!CheckAccount() || task->identity != scope) return result->Error("account_changed");
    if (task->failure) return result->Error(task->failure);
    try {
      if (task->method == "installedIcons") {
        if (task->refreshIcons) icons.Update(scope, task->offers);
        Map urls;
        for (const auto& [key,url] : icons.For(scope,task->copies)) urls.emplace(Value(key), Value(url));
        return result->Success(Value(urls));
      }
      if (task->method == "download") {
        if (Running(task->offer.target)) return result->Error("busy");
        task->stage.Commit(task->offer.revision);
        offers.clear();
        downloads.clear();
        return result->Success(Value(true));
      }
      for (const auto& item : task->offers) {
        const bool ready = !item.target.empty();
        Map row{{Value("id"), Value(item.key)}, {Value("title"), Value(item.title)},
                {Value("description"), Value("线上市场 · " + item.description)},
                {Value("installed"), Value(item.installed)}, {Value("available"), Value(ready)},
                {Value("remote"), Value(true)}};
        if (ready) {
          offers.emplace(item.key, item);
          if (!item.icon.empty()) row.emplace(Value("iconUrl"), Value(item.icon));
          row.emplace(Value("target"), Value(item.target));
        } else if (!item.packageUrl.empty()) {
          row.emplace(Value("packageUrl"),Value(item.packageUrl));
          row.emplace(Value("packageRelease"),Value(item.release));
          row.emplace(Value("packageBuild"),Value(item.build));
        } else row.emplace(Value("reason"),Value("应用清单地址无效"));
        task->rows.emplace_back(std::move(row));
      }
      for (const auto& copy : task->copies) {
        const auto handle = local::Scope();
        downloads.emplace(handle, copy);
        Map row{{Value("id"), Value(handle)}, {Value("target"), Value(copy.target)},
                {Value("title"), Value(packages::MarketTitle(copy.target))},
                {Value("installed"), Value(copy.valid)}, {Value("bytes"), Value(copy.size)},
                {Value("available"), Value(copy.valid)}};
        if (!copy.valid) row.emplace(Value("reason"), Value("离线副本已失效，请移除或重新下载"));
        task->rows.emplace_back(std::move(row));
      }
      result->Success(Value(task->rows));
    } catch (Failure error) { result->Error(error.code); }
    catch (...) { result->Error("failed"); }
  }

  Impl(flutter::BinaryMessenger* messenger, HWND hwnd, RuntimeManager& manager)
      : window(hwnd), runtimes(manager), channel(messenger, "phub/business/v1", &flutter::StandardMethodCodec::GetInstance()),
        agent(messenger,"phub/rig/v1",&flutter::StandardMethodCodec::GetInstance()) {
    BindAgent();
    auto self = reinterpret_cast<UINT_PTR>(this);
    available = wake && SetWindowSubclass(window, WindowProc, self, 0);
    runtimes.onVisit = [this](const std::string& owner, const std::string& id, const std::string& frame) {
      CheckService(true);
      return local::RecordVisit(owner, id, frame);
    };
    runtimes.onProgress = [](const std::string& owner, const std::string& handle, const std::string& frame) {
      try { local::Visits(owner, "progress", handle, frame); } catch (...) { /* Hidden or expired visit. */ }
    };
    runtimes.prepareCopy = local::PrepareMarketLaunch;
#ifdef PHUB_GAME_SESSION
    runtimes.resumeGame = [this](const std::string& owner, const std::string& handle) {
      if (owner != account.owner || !Foreground()) return false;
      try { local::GameReplays::Page(owner,true,"resume",handle,0); return true; }
      catch (...) { return false; }
    };
#endif
    if (available) speaker.Init(window);
#ifdef PHUB_SYSTEM_SHARE
    share.Init(window);
#endif
    channel.SetMethodCallHandler([this](const auto& call, Reply result) {
      try {
        auto args = call.arguments() ? std::get_if<Map>(call.arguments()) : nullptr;
        if (!args) throw Failure{"invalid"};
        Handle(call.method_name(), *args, result);
#ifdef PHUB_VIDEO_LIBRARY
      } catch (media::Denied denied) {
        result->Error(denied.code);
#endif
      } catch (Failure error) {
        if (call.method_name() == "replayVoice" && std::string(error.code) == "failed")
          result->Error("unavailable");
        else
          result->Error(error.code);
      } catch (...) {
        result->Error(call.method_name() == "replayVoice" ? "unavailable" : "failed");
      }
    });
  }

  ~Impl() {
    runtimes.onRig=nullptr;
    runtimes.onRigClose=nullptr;
    agent.SetMethodCallHandler(nullptr);
    for(auto& work:agents) { work->cancelled=true; work->reply->Error("cancelled"); work->reply.reset(); }
    CancelBenchmark();
    refreshCancelled = true;
    if (catalogRefresh.valid()) catalogRefresh.wait();
    if (measurement.valid()) measurement.wait();
    CloseService();
    StopScan();
    runtimes.onVisit = nullptr;
    runtimes.onProgress = nullptr;
    runtimes.prepareCopy = nullptr;
    runtimes.resumeGame = nullptr;
    CancelMarket();
    if (listingWorker.joinable()) listingWorker.join();
    if (listing) listing->reply->Error("cancelled");
    CloseDevices();
    speaker.Stop();
    channel.SetMethodCallHandler(nullptr);
    if (available) RemoveWindowSubclass(window, WindowProc, reinterpret_cast<UINT_PTR>(this));
    if (job) job->cancelled = true;
    if (worker.joinable()) worker.join();
    if (imageWorker.joinable()) imageWorker.join();
    for (auto& image : images) image.reply->Error("cancelled");
    if (pending) pending->Error("cancelled");
    if (stopping) stopping->Success(Value(true));
    if (scanStopping) scanStopping->Success(Value(Map{}));
  }

  static LRESULT CALLBACK WindowProc(HWND hwnd, UINT msg, WPARAM wparam, LPARAM lparam,
                                     UINT_PTR id, DWORD_PTR) {
    auto self = reinterpret_cast<Impl*>(id);
#ifdef PHUB_SCORE
    if (msg == WM_TIMER && wparam == self->ServiceTimer()) {
      self->CheckService();
      return 0;
    }
    if ((msg == WM_POWERBROADCAST && wparam == PBT_APMSUSPEND) || (msg == WM_SHOWWINDOW && !wparam))
      self->CheckService(true);
#endif
#ifdef PHUB_VIDEO_LIBRARY
    if ((msg == WM_POWERBROADCAST && wparam == PBT_APMSUSPEND) || (msg == WM_SHOWWINDOW && !wparam) ||
        (msg == WM_ACTIVATE && LOWORD(wparam) == WA_INACTIVE) || (msg == WM_SIZE && wparam == SIZE_MINIMIZED))
      self->videos.CancelPreparation();
#endif
    if (msg == MM_WOM_DONE) {
      auto& clip = self->speaker.clip;
      if (clip.output && reinterpret_cast<HWAVEOUT>(wparam) == clip.output &&
          reinterpret_cast<WAVEHDR*>(lparam) == &clip.header && (clip.header.dwFlags & WHDR_DONE)) {
        if (clip.speech) self->speaker.preview = 0;
        clip.Stop(true);
        return 0;
      }
    }
#ifdef PHUB_SCAN
    if (msg == WM_TIMER && wparam == self->ScanTimer()) {
      if (self->scanExpiry && self->scanExpiry <= GetTickCount64()) self->StopScan();
      return 0;
    }
#endif
    if (msg == self->portraitReady && msg) {
      self->FinishPortrait();
      return 0;
    }
    if (msg == self->wake) {
      self->DrainAgents();
      self->FinishMarket();
      self->Drain();
      return 0;
    }
    if (self->speaker.replay && msg == self->speaker.notify) {
      if (self->speaker.render && self->speaker.render->ready) {
        if (!self->Foreground() || !self->CheckAccount()) self->speaker.Stop();
        else self->speaker.FinishRender();
      }
      if (self->speaker.voice) self->speaker.Drain();
      return 0;
    }
#ifdef PHUB_BLE
    if (msg == WM_TIMER && wparam == id && self->ble) {
      try {
        if (self->Foreground()) self->ble->Tick();
        else self->CloseDevices();
      } catch (...) { self->CloseDevices(); }
      return 0;
    }
#endif
    if ((msg == WM_ACTIVATE && LOWORD(wparam) == WA_INACTIVE) ||
        (msg == WM_SIZE && wparam == SIZE_MINIMIZED)) {
      self->CheckService(true);
      self->CloseDevices();
      self->StopScan();
      if (self->job && self->job->IsPreview()) self->job->cancelled = true;
      self->speaker.Stop();
    }
    return DefSubclassProc(hwnd, msg, wparam, lparam);
  }

  bool Foreground() const {
    return GetForegroundWindow() == window && IsWindowVisible(window) && !IsIconic(window);
  }

  void Start(std::unique_ptr<Job> next, Reply& reply) {
    if (!available) throw Failure{"unavailable"};
    if (job) throw Failure{"busy"};
    next->window = window;
    next->wake = wake;
    std::thread task(&Job::Run, next.get());
    job = std::move(next);
    worker = std::move(task);
    pending = std::move(reply);
  }

  void Switch(local::Account next) {
    if (next.owner != account.owner) {
      CancelBenchmark();
      CloseService();
      selectedEngine = "local";
      customRevision.clear();
      models.clear();
      StopScan();
      CancelMarket();
      auto nextScope = local::Scope();
      directory = {};
      ++cacheGeneration;
      imageCache.clear();
      archives.clear();
      speaker.Stop();
#ifdef PHUB_SYSTEM_SHARE
      share.Reset();
#endif
      CloseDevices();
#ifdef PHUB_VIDEO_LIBRARY
      videos.Close();
#endif
      while(!launches.empty()) EndAgent(std::string(launches.begin()->first));
      runtimes.ChangeOwner(next.owner);
      attachment.reset();
      scope = std::move(nextScope);
      selected = {local::kBuiltin, {}};
      rolePhoto.clear();
      rolePhotoId.clear();
      rolePhotoTarget.clear();
      DiscardModel();
      photoId.clear();
      photo.clear();
      drafts = {};
      seen.clear();
    }
    account = std::move(next);
    restored = true;
    retryAfter = 0;
  }

  // Another host process can sign out while this window or model is active.
  // Read the persisted owner before using a scope or committing a late answer.
  bool CheckAccount() noexcept {
    if (!local::LoginConfigured()) return true;
    try {
      auto saved = local::RestoreAccount();
      const bool changed = saved.owner != account.owner;
      if (!restored || changed || saved.refresh != account.refresh) {
        if (changed && job) job->cancelled = true;
        Switch(std::move(saved));
      }
      if (changed) channel.InvokeMethod("stateChanged", nullptr);
      return !changed;
    } catch (...) {
      if (job) job->cancelled = true;
      return false;
    }
  }

  void FinishAccount(Job& completed, Reply& result) {
    try {
      if (completed.auth == AuthOp::logout) return result->Success(Value(true));
      if (completed.auth == AuthOp::mail || completed.auth == AuthOp::page || completed.auth == AuthOp::directory ||
          completed.auth == AuthOp::service || completed.auth == AuthOp::ownerMarket) {
        if (!CheckAccount()) return result->Error("account_changed");
        if (completed.failure) {
          if (completed.auth != AuthOp::mail && std::string(completed.failure) == "auth_rejected") {
            local::SaveAccount({}, account);
            Switch({});
            channel.InvokeMethod("stateChanged", nullptr);
            return result->Error("unauthorized");
          }
          return result->Error(completed.failure);
        }
        if (completed.auth == AuthOp::mail) return result->Success(Value(Map{}));
        if (completed.auth == AuthOp::ownerMarket) {
          auto& request = completed.ownerMarket;
          if (request.scope != scope || !account.SignedIn()) return result->Error("account_changed");
          if (!Foreground()) return result->Error("foreground_required");
          std::set<std::string> supported;
          for (const auto& entry : runtimes.Catalog())
            if (entry.reason.empty() && entry.runtime == "lynx") supported.insert(entry.id);
          if (request.opening) {
            if (!supported.count(request.target) || request.target != request.selected.target)
              return result->Error("unavailable");
            if (Running(request.target)) return result->Error("busy");
            return result->Success(Value(request.target));
          }
          List rows;
          for (const auto& item : request.rows) {
            if (!supported.count(item.target)) continue;
            auto handle = local::Scope();
            privateOffers.emplace(handle,item);
            rows.emplace_back(Map{{Value("id"),Value(handle)}, {Value("target"),Value(item.target)},
              {Value("title"),Value(item.title)}, {Value("description"),Value(item.description)},
              {Value("remote"),Value(true)}, {Value("private"),Value(true)}, {Value("available"),Value(true)}});
          }
          return result->Success(Value(rows));
        }
        if (completed.auth == AuthOp::service) {
          auto& t = completed.transfer;
          return result->Success(Value(Map{{Value("origin"),Value(t.origin)}, {Value("grant"),Value(t.grant)},
            {Value("stamp"),Value(t.stamp)}, {Value("content"),t.action == "read" ?
              Value(std::move(t.content)) : Value(std::move(t.bytes))}}));
        }
        if (completed.auth == AuthOp::directory) {
          if (completed.IsPreview()) {
            if (!Foreground()) return result->Error("foreground_required");
            return speaker.clip.Play(window, std::move(completed.pcm), result);
          }
          if (completed.page.action == "avatarPackage") {
            zipBytes = std::move(completed.modelZip);
            zipDigest = completed.card.model_hash;
            zipTarget = completed.card.id;
            zipToken = local::Scope();
            return result->Success(Value(Map{{Value("zip"),Value(zipBytes)}, {Value("digest"),Value(zipDigest)},
                                             {Value("token"),Value(zipToken)}}));
          }
          if (completed.page.action == "install") {
            bool staged = false;
            try {
              local::UpdateGuest(account.owner, [&](local::Guest& guest) {
                const auto& card = completed.card;
                bool retained = guest.Retained(card.id);
                for (const auto& role : guest.Roles()) if (role.id == card.id) return;
                guest.InstallCard(card);
                if (!retained && !completed.modelToken.empty()) {
                  if (zipToken != completed.modelToken || zipTarget != card.id || zipDigest.empty() ||
                      zipDigest != card.model_hash) throw Failure{"cancelled"};
                  guest.models[card.id] = {zipToken,card.scale,card.motion,true,{card.x,card.y,card.scale,1}};
                  local::WriteModelZip(account.owner,zipToken,zipBytes);
                  staged = true;
                }
              });
            } catch (...) {
              if (staged) local::WriteModelZip(account.owner,zipToken,{});
              throw;
            }
            if (staged) DiscardModel();
            archives.clear();
            return result->Success(Value(Map{}));
          }
          directory = std::move(completed.directory);
          return result->Success(CatalogRows(completed.id));
        }
        const auto& page = completed.page;
        if (page.page == "profile.network") {
          auto state = NetworkSettings();
          state.emplace(Value("tested"), Value(page.tested));
          return result->Success(Value(state));
        }
        if (page.page == "profile.model") {
          models = page.models;
          return result->Success(ModelSettings());
        }
        if (page.page == "profile.profile") {
          photoId.clear();
          photo.clear();
          Map row{{Value("name"), Value(page.name)}, {Value("bio"), Value(page.bio)},
                  {Value("version"), Value(page.version)}, {Value("hasPhoto"), Value(page.has_photo)}};
          auto preview = local::AvatarPreview(page.avatar);
          if (!preview.empty()) row.emplace(Value("preview"), Value(preview));
          return result->Success(Value(row));
        }
        Map row{{Value("redeemed"), Value(page.redeemed)}, {Value("stale"), Value(page.balance.empty())}};
        if (!page.balance.empty()) row.emplace(Value("balance"), Value(page.balance));
        return result->Success(Value(row));
      }
      const bool refresh = completed.auth == AuthOp::refresh;
      if (completed.failure) {
        if (!refresh) return result->Error(completed.failure);
        if (std::string(completed.failure) == "auth_rejected") {
          local::SaveAccount({}, account);
          Switch({});
        } else {
          // Network failures do not erase local conversations or force a sign-out.
          retryAfter = GetTickCount64() + 60000;
        }
      } else {
        local::SaveAccount(completed.account, account);
#ifdef PHUB_SCAN
        const auto continuation = !refresh && completed.resumeScan && !account.SignedIn() &&
            scanExpiry > GetTickCount64() ? pendingScan : std::string();
        const auto expiry = scanExpiry;
#endif
        Switch(std::move(completed.account));
#ifdef PHUB_SCAN
        if (!continuation.empty()) {
          pendingScan = continuation;
          scanOwner = account.owner;
          scanExpiry = expiry;
          SetTimer(window, ScanTimer(), 1000, nullptr);
        }
#endif
      }
      if (refresh) return result->Success(State());
      result->Success(Value(Map{}));
      channel.InvokeMethod("stateChanged", nullptr);
    } catch (Failure error) {
      result->Error(error.code);
      if (std::string(error.code) == "account_changed") channel.InvokeMethod("stateChanged", nullptr);
    } catch (...) { result->Error("failed"); }
  }

  void Drain() {
    if (!job) return;
    bool done;
    std::string text;
    {
      std::lock_guard<std::mutex> guard(job->mutex);
      text.swap(job->chunks);
      done = job->finished;
    }
#ifdef PHUB_SCORE
    if (job->scoring) {
      CheckService();
      if (!service || !service->claimed || !service->Granted()) job->cancelled = true;
      if (!job->cancelled && job->readRequested.exchange(false)) {
        try {
          auto state = service->Read();
          job->scoreRevision = state.second;
          job->score = state.first;
        } catch (...) {
          job->cancelled = true;
          CheckService(true);
        }
      }
      if (done && service && service->claimed) {
        service->Release("finished");
        try { ScoreChanged(true); }
        catch (...) { CloseService(); }
      }
    }
#endif
    if ((done || (job->engine != "local" && !text.empty())) && job->auth == AuthOp::none && !CheckAccount()) job->cancelled = true;
    if (!text.empty() && !job->cancelled) {
      channel.InvokeMethod("delta", std::make_unique<Value>(Map{
        {Value("scope"), Value(scope)}, {Value("requestId"), Value(job->id)}, {Value("text"), Value(text)}}));
    }
    if (!done) return;
    worker.join();
    auto completed = std::move(job);
    auto result = std::move(pending);
    if (completed->cancelled) {
      auto scanAck = std::move(scanStopping);
      auto ack = std::move(stopping);
      result->Error("cancelled");
      if (ack) ack->Success(Value(true));
      if (scanAck) scanAck->Success(Value(Map{}));
      return;
    }
#ifdef PHUB_SCAN
    if (completed->scanning) {
      if (completed->failure || !Foreground() || completed->preview.empty()) StopScan();
      if (completed->failure) return result->Error(completed->failure);
      if (!Foreground()) return result->Error("foreground_required");
      if (!completed->preview.empty())
        return result->Success(Value(Map{{Value("state"), Value("preview")}, {Value("bytes"), Value(completed->preview)}}));
      if (completed->answer.empty()) {
        pendingScan = std::move(completed->scanCode);
        scanExpiry = GetTickCount64() + 120000;
        SetTimer(window, ScanTimer(), 1000, nullptr);
        return result->Success(Value(Map{{Value("state"), Value("login")}}));
      }
      if (!CanScan(completed->answer)) return result->Error("unsupported_package");
      return result->Success(Value(Map{{Value("state"), Value("verified")}, {Value("id"), Value(completed->answer)}}));
    }
#endif
    if (completed->auth != AuthOp::none) return FinishAccount(*completed, result);
    if (completed->failure) return result->Error(completed->failure);
    if (completed->scoring) {
      if (completed->score < 0 || completed->answer != std::to_string(completed->score.load()))
        return result->Error("failed");
      const auto* profile = PhCounterCommand(completed->prompt);
      if (!profile) return result->Error("failed");
      std::string text = profile->reply;
      text.replace(text.find("{0}"),3,completed->answer);
      return result->Success(Value(Map{{Value("text"), Value(text)},
                                       {Value("temporary"), Value(true)}}));
    }
    if (!completed->source.empty()) {
#ifdef PHUB_SCORE
      if (service) { ++service->sequence; ScoreChanged(); }
#endif
      return result->Success(Value(true));
    }
    bool voice = false;
    try {
      if (completed->engine == "custom" &&
          local::CustomModel::Load(account.owner).revision != completed->custom.revision) throw Failure{"cancelled"};
      local::UpdateGuest(account.owner, [&](local::Guest& guest) {
        if (guest.engine != completed->engine || (guest.engine == "cloud" && guest.cloudModel != completed->cloudModel)) throw Failure{"cancelled"};
        const auto now = std::chrono::system_clock::now().time_since_epoch();
        guest.Append(completed->target, drafts, completed->revision,
                     completed->prompt, completed->answer,
                     std::chrono::duration_cast<std::chrono::milliseconds>(now).count(),
                     completed->image ? local::Scope() : std::string());
        voice = guest.Get(completed->target.role).voice;
      }, completed->image.get());
      if (completed->image == attachment) attachment.reset();
      drafts.Forget(completed->target);
    } catch (Failure error) {
      return result->Error(error.code);
    } catch (...) {
      return result->Error("failed");
    }
    result->Success(Value(Map{{Value("text"), Value(completed->answer)}}));
    if (voice && !completed->externalSpeech && selected == completed->target && Foreground() &&
        completed->voice_generation == speaker.playback.Generation()) {
      // Speech failure must not turn a committed chat into a failed request.
      try {
        const auto settings = local::LoadGuest(account.owner);
        auto choice = Speaker::RoleChoice(settings,settings.Narration(selected.role),false);
        if (!choice.empty() || speaker.Native()) speaker.Synthesize(completed->answer,nullptr,false,choice);
        else speaker.Speak(local::Wide(completed->answer), nullptr);
      } catch (...) {}
    }
  }

  Value State() {
    List capabilities;
    capabilities.emplace_back("accountPages");
    capabilities.emplace_back("profile.account");
    if (available && local::LoginConfigured()) {
      if (account.SignedIn()) {
        capabilities.emplace_back("profile.profile");
        capabilities.emplace_back("profile.redeem");
      } else {
        capabilities.emplace_back("login");
      }
    }
#ifdef PHUB_BLE
    if (available && local::BleSession::Available()) {
      capabilities.emplace_back("devices");
      capabilities.emplace_back("sharedBle");
      capabilities.emplace_back("bleSession");
      capabilities.emplace_back("deviceList");
      capabilities.emplace_back("bleProbe");
    }
#endif
    if (available) {
      if (local::LoginConfigured()) capabilities.emplace_back("serviceCatalog");
#ifdef PHUB_SCORE
      capabilities.emplace_back("scoreSession");
#endif
      capabilities.emplace_back("services");
      capabilities.emplace_back("serviceList");
      capabilities.emplace_back("builtInServices");
      if (runtimes.DemoAvailable()) capabilities.emplace_back("serviceDemo");
    }
    for (const auto& item : runtimes.Catalog()) {
      if (item.mediaConsent && item.reason.empty()) {
        capabilities.emplace_back("permissions");
        capabilities.emplace_back("mediaConsent");
#ifdef PHUB_VIDEO_LIBRARY
        capabilities.emplace_back("profile.videos");
        if (phub_video_prep_enabled()) capabilities.emplace_back("videoPreparation");
#endif
      }
    }
    capabilities.emplace_back("market");
    capabilities.emplace_back("bundledMarket");
    if (available && account.SignedIn() && local::CatalogConfigured() &&
        std::any_of(packages::marketBindings.begin(),packages::marketBindings.end(),
                    [](const auto& binding) { return *binding.project != 0 && !packages::WebMarket(binding.id); }))
      capabilities.emplace_back("privateMarket");
    if (available && local::CatalogConfigured()) {
      capabilities.emplace_back("downloads");
      capabilities.emplace_back("installedIcons");
      capabilities.emplace_back("entryIcons");
    }
    capabilities.emplace_back("hostPreferences");
    if (available) capabilities.emplace_back("profile.model");
    if (available) capabilities.emplace_back("profile.lexicon");
    capabilities.emplace_back("profile.appearance");
    capabilities.emplace_back("profile.language");
    capabilities.emplace_back("profile.network");
    capabilities.emplace_back("roles");
    capabilities.emplace_back("localRoles");
    capabilities.emplace_back("rolePortrait");
    capabilities.emplace_back("rolePhotoEdit");
    if (available && local::CatalogConfigured()) {
      capabilities.emplace_back("role.directory");
      capabilities.emplace_back("profile.storage");
    }
    capabilities.emplace_back("role.create");
    capabilities.emplace_back("role.edit");
    capabilities.emplace_back("apps.home");
#ifdef PHUB_SCAN
    if (available && local::CatalogConfigured() && CanScan()) {
      capabilities.emplace_back("apps.scan");
      capabilities.emplace_back("scanFrames");
      if (CanResumeScan()) capabilities.emplace_back("scanResume");
    }
#endif
    capabilities.emplace_back("storedVisits");
#ifdef PHUB_GAME_COMPANION
    if (available && !Companions().empty()) capabilities.emplace_back("gameCompanion");
#endif
#ifdef PHUB_GAME_SESSION
    capabilities.emplace_back("apps.replays");
    capabilities.emplace_back("publicReplays");
    capabilities.emplace_back("seatRoles");
#endif
    capabilities.emplace_back("conversations");
    capabilities.emplace_back("allConversations");
    capabilities.emplace_back("chatScene");
    capabilities.emplace_back("threads");
    capabilities.emplace_back("newThread");
    if (available) capabilities.emplace_back("modelInstall");
    if (speaker.replay) capabilities.emplace_back("voice");
#ifdef PHUB_SYSTEM_SHARE
    if (share.Available()) capabilities.emplace_back("shareText");
#endif
    if (speaker.replay) {
      capabilities.emplace_back("replayVoice");
      capabilities.emplace_back("profile.voice");
      capabilities.emplace_back("roleVoice");
    }
    const auto guest = local::LoadGuest(account.owner);
    local::CustomModel custom;
    if (available) {
      capabilities.emplace_back("profile.api");
      try { custom = local::CustomModel::Load(account.owner); } catch (...) {}
    }
    SelectEngine(guest.engine, custom.revision);
    speaker.owner = account.owner;
    speaker.Choose(guest.systemVoice);
    const int selectedIndex = available ? local::SelectedWeight(guest.localModel) : -1;
    const bool ready = selectedIndex >= 0;
    const std::string localName = selectedIndex > 0 ? phub_weight_info(selectedIndex).title : "Qwen3.5 0.8B";
#ifdef PHUB_VISION
    if (Vision(selectedIndex) >= 0 && !local::ModelPresent(Vision(selectedIndex))) capabilities.emplace_back("visionInstall");
#endif
    if (available) capabilities.emplace_back("pickChatImage");
    drafts.Prune(guest);
    List roles;
    bool found = false;
    for (const auto& role : guest.Roles()) {
      if (role.id == selected.role) found = true;
      std::string tone = role.id == local::kBuiltin ? "活泼" : "";
      for (auto word : {"高冷", "冷静", "寡言", "简洁", "少言", "活泼", "元气", "搞笑", "调皮", "幽默"}) {
        if (role.persona.find(word) != std::string::npos) {
          tone = word;
          break;
        }
      }
      std::string avatar;
      if (role.id == local::kBuiltin) avatar = "builtin";
      else if (auto it = guest.models.find(role.id); it != guest.models.end() && it->second.live) {
        avatar = it->second.key + ":" + std::to_string(it->second.scale) + ":" + std::to_string(it->second.motion);
      }
      roles.emplace_back(Map{{Value("avatarRevision"), Value(avatar)}, {Value("id"), Value(role.id)}, {Value("name"), Value(role.name)},
                             {Value("description"), Value(role.Description())},
                             {Value("lexiconTone"), Value(tone)},
                             {Value("editable"), Value(role.id != local::kBuiltin)}});
    }
    if (!found) {
      speaker.Stop();
      if (job && job->target == selected) job->cancelled = true;
      selected = {local::kBuiltin, {}};
    }
    bool voice = speaker.replay && guest.Get(selected.role).voice;
    return Value(Map{
      {Value("scope"), Value(scope)}, {Value("storageKey"), Value(account.SignedIn() ? account.owner : "windows-guest-v1")},
      {Value("name"), Value(account.SignedIn() ? account.name : "访客")}, {Value("signedIn"), Value(account.SignedIn())},
      {Value("roles"), Value(roles)}, {Value("engine"), Value(selectedEngine)},
      {Value("model"), Value(selectedEngine == "custom" ? (custom.model.empty() ? "自定义 API" : custom.model)
                                               : selectedEngine == "cloud" ? (guest.cloudModel.empty() ? "PHub 云端" : guest.cloudModel) : ready ? localName : "未安装本地模型")},
      {Value("localReady"), Value(ready)}, {Value("customReady"), Value(!custom.model.empty())}, {Value("cloudReady"), Value(CloudReady())},
#ifdef PHUB_VERSION
      {Value("appVersion"), Value(PHUB_VERSION)},
#endif
      {Value("appearance"), Value(local::Preference("profile.appearance"))},
      {Value("language"), Value(local::Preference("profile.language"))},
      {Value("voice"), Value(voice)}, {Value("capabilities"), Value(capabilities)}});
  }

  // Independent of the inference worker. Flutter can request several
  // visible portraits without cancelling a turn or blocking the window.
  void StartPortrait() {
    while (!images.empty() && !imageWorker.joinable()) {
      auto& item = images.front();
      if (item.scope != scope) {
        item.reply->Error("account_changed");
        images.pop_front();
        continue;
      }
      auto found = imageCache.find(item.hash);
      if (found != imageCache.end()) {
        item.reply->Success(Value(Map{{Value("photo"), Value(found->second)}}));
        images.pop_front();
        continue;
      }
      try {
        loadingGeneration = cacheGeneration;
        imageDone = false;
        imageWorker = std::thread([this, id = item.id, hash = item.hash, owner = account.owner, offline = item.offline] {
          try { pixels = local::Portrait(id, hash, owner, offline); } catch (...) { pixels.clear(); }
          imageDone = true;
          PostMessageW(window, portraitReady, 0, 0);
        });
      } catch (...) {
        item.reply->Error("failed");
        images.pop_front();
      }
    }
  }

  void FinishPortrait() {
    if (!imageDone || !imageWorker.joinable()) return;
    imageWorker.join();
    auto item = std::move(images.front());
    images.pop_front();
    if (!CheckAccount() || item.scope != scope) item.reply->Error("account_changed");
    else if (pixels.empty()) item.reply->Success(Value(Map{}));
    else {
      if (!item.offline && loadingGeneration == cacheGeneration) {
        if (imageCache.size() >= 32) imageCache.erase(imageCache.begin());
        imageCache[item.hash] = pixels;
      }
      item.reply->Success(Value(Map{{Value("photo"), Value(std::move(pixels))}}));
    }
    StartPortrait();
  }

  void Portrait(const Map& args, Reply& reply) {
    const auto& id = Text(args, "id");
    if (Text(args, "page") == "roles" && id != local::kBuiltin) {
      const auto guest = local::LoadGuest(account.owner);
      const auto& role = guest.Get(id);
      if (!role.photo.empty())
        return reply->Success(Value(Map{{Value("photo"), Value(local::AvatarPreview(role.photo))}}));
    }
    if (!available || !portraitReady || !local::CatalogConfigured() || !local::CardId(id))
      return reply->Success(Value(Map{}));
    std::string hash;
    if (Text(args, "page") == "role.directory") {
      for (const auto& card : directory.cards) if (card.id == id) hash = card.portrait;
    } else if (Text(args, "page") == "roles") {
      hash = local::LoadGuest(account.owner).Get(id).portrait;
    }
    if (hash.empty() || images.size() >= 40) return reply->Success(Value(Map{}));
    images.push_back({id, hash, scope, Text(args, "page") == "roles", std::move(reply)});
    StartPortrait();
  }

  static Value Tags(const std::vector<std::string>& entries) {
    List tags;
    for (const auto& entry : entries) tags.emplace_back(entry);
    return Value(std::move(tags));
  }

  Value CatalogRows(const std::string& changed) {
    auto guest = local::LoadGuest(account.owner);
    List rows;
    for (const auto& card : directory.cards) {
      Map row{{Value("liked"), Value(card.liked)}, {Value("favorite"), Value(card.favorite)},
              {Value("likes"), Value(card.likes)}};
      if (card.id == changed) return Value(row);
      row.emplace(Value("id"), Value(card.id));
      row.emplace(Value("name"), Value(card.name));
      row.emplace(Value("description"), Value(card.description));
      row.emplace(Value("prompt"), Value(card.persona));
      row.emplace(Value("greeting"), Value(card.greeting));
      row.emplace(Value("model"),Value(!card.model_hash.empty()));
      row.emplace(Value("recording"), Value(account.SignedIn() && !card.voice_hash.empty()));
      row.emplace(Value("tags"), Tags(card.tags));

      const auto& roles = guest.Roles();
      const auto it = std::find_if(roles.begin(), roles.end(), [&](const auto& role) { return role.id == card.id; });
      row.emplace(Value("local"), Value(it != roles.end()));
      row.emplace(Value("editable"), Value(it != roles.end()));
      if (it != roles.end()) {
        row.emplace(Value("revision"), Value(std::to_string(it->revision)));
        row[Value("name")] = Value(it->name);
        row[Value("greeting")] = Value(it->greeting);
      }
      rows.emplace_back(std::move(row));
    }
    return Value(Map{{Value("rows"), Value(rows)}, {Value("more"), Value(!directory.cursor.empty())},
                     {Value("partial"), Value(directory.partial)}});
  }

  void Catalog(const Map& args, Reply& reply) {
    if (!available || !local::CatalogConfigured()) throw Failure{"unavailable"};
    const auto& action = Text(args, "action");
    auto next = std::make_unique<Job>();
    next->auth = AuthOp::directory;
    next->account = account;
    next->page.action = action;
    if (action == "install" || action == "recording" || action == "sample" || action == "avatarPackage") {
      if (!account.SignedIn()) throw Failure{"unauthorized"};
      const auto& id = Text(args, "id");
      if (action == "sample") {
        if (Text(args, "page") != "role.edit") throw Failure{"invalid"};
        next->card.id = id;
        next->card.voice_hash = local::LoadGuest(account.owner).Get(id).voice_hash;
      } else {
        auto it = std::find_if(directory.cards.begin(), directory.cards.end(), [&](const auto& c) { return c.id == id; });
        if (it == directory.cards.end()) throw Failure{"invalid"};
        if (action == "install") {
          const auto guest = local::LoadGuest(account.owner);
          for (const auto& role : guest.Roles()) if (role.id == id) return reply->Success(Value(Map{}));
        }
        if (action == "install" && args.count(Value("modelToken")))
          next->modelToken = Text(args,"modelToken");
        next->card = *it;
      }
    } else if (action == "list") {
      if (Argument<bool>(args, "more")) {
        if (directory.cursor.empty()) throw Failure{"invalid"};
        next->directory = directory;
      }
    } else if (action == "like" || action == "favorite") {
      next->directory = directory;
      next->id = Text(args, "id");
      next->enabled = Argument<bool>(args, "enabled");
    } else throw Failure{"invalid"};
    return Start(std::move(next), reply);
  }

  std::vector<uint8_t> ChooseFile(bool lexicon, local::Photo* image = nullptr, bool hook = false) {
    if (picking) throw Failure{"busy"};
    const auto expected = scope;
    picking = true;
    std::vector<uint8_t> bytes;
    try { bytes = lexicon ? local::PickLexicon(window,hook) : local::PickAvatar(window, image); }
    catch (...) { picking = false; throw; }
    picking = false;
    if (!CheckAccount() || scope != expected) throw Failure{"account_changed"};
    return bytes;
  }

  Value Avatar(const Map& args) {
    const auto& action = Text(args,"action");
    if (action == "discard") {
      if (Text(args,"token") == zipToken) DiscardModel();
      return Value(Map{});
    }
    const auto id = args.count(Value("id")) ? Text(args,"id") : std::string();
    if (action == "pick") {
      if (!Foreground() || job || picking) throw Failure{"busy"};
      const auto expected = scope;
      picking = true;
      std::vector<uint8_t> bytes;
      try { bytes = local::PickModelZip(window); }
      catch (...) { picking = false; throw; }
      picking = false;
      if (!CheckAccount() || scope != expected || !Foreground()) throw Failure{"account_changed"};
      zipToken = local::Scope();
      zipTarget = id;
      zipDigest.clear();
      zipBytes = std::move(bytes);
      return Value(Map{{Value("token"),Value(zipToken)},{Value("zip"),Value(zipBytes)}});
    }
    auto guest = local::LoadGuest(account.owner);
    guest.Get(id);
    if (id == local::kBuiltin && !guest.models.count(id)) {
      guest.models[id] = {"builtin",1,.65,true,{}};
    }
    if (!guest.models.count(id)) return Value(Map{});
    const auto& model = guest.models.at(id);
    if (action == "position") {
      const auto& items = Argument<List>(args,"position");
      if (items.size()!=4 || Text(args,"key") != model.key) throw Failure{"invalid"};
      std::vector<double> pose;
      for (const auto& item : items) {
        if (!std::holds_alternative<double>(item)) throw Failure{"invalid"};
        pose.push_back(std::get<double>(item));
      }
      if (!(pose[0]>=0 && pose[0]<=1 && pose[1]>=0 && pose[1]<=1 && pose[2]>=.55 &&
            pose[2]<=1.65 && (pose[3]==0 || pose[3]==1))) throw Failure{"invalid"};
      local::UpdateGuest(account.owner,[&](local::Guest& latest) {
        if (id == local::kBuiltin && !latest.models.count(id)) latest.models[id] = model;
        if (!latest.models.count(id) || latest.models.at(id).key != model.key) throw Failure{"cancelled"};
        latest.models[id].position = pose;
      });
      return Value(Map{});
    }
    if (action != "read") throw Failure{"invalid"};
    List pose;
    for (double value : model.position) pose.emplace_back(value);
    return Value(Map{{Value("key"),Value(model.key)}, {Value("motion"),Value(model.motion)},
                     {Value("scale"),Value(model.scale)}, {Value("live"),Value(model.live)},
                     {Value("position"),Value(pose)}, {Value("zip"),Value(local::ReadModelZip(account.owner,model.key))}});
  }

  Value LocalRoles(const Map& args) {
    const auto& page = Text(args, "page");
    const auto& action = Text(args, "action");
    if (page == "roles" && action == "list") {
      const auto guest = local::LoadGuest(account.owner);
      List rows;
      for (const auto& role : guest.Roles()) {
        rows.emplace_back(Map{{Value("id"), Value(role.id)}, {Value("name"), Value(role.name)},
                              {Value("description"), Value(role.Description())}, {Value("tags"), Tags(role.tags)},
                              {Value("greeting"), Value(role.greeting)},
                              {Value("editable"), Value(role.id != local::kBuiltin)},
                              {Value("local"), Value(true)}, {Value("builtin"), Value(role.id == local::kBuiltin)},
                              {Value("revision"), Value(std::to_string(role.revision))}});
      }
      return Value(Map{{Value("rows"), Value(rows)}});
    }
    const bool create = page == "role.create";
    const bool edit = page == "role.edit";
    if (edit && (action == "memories" || action == "deleteMemory" || action == "approveMemory" ||
                 action == "revokeMemory")) {
      const auto role = Text(args,"id");
      if (role == local::kBuiltin) throw Failure{"invalid"};
      List rows;
      auto collect = [&](const local::Guest& guest) {
        guest.Get(role);
        for (const auto& item : guest.experiences) if (item.role == role) {
          rows.emplace_back(Map{{Value("id"),Value(item.id)},{Value("text"),Value(item.text)},
                                {Value("approved"),Value(item.approved)}});
        }
      };
      if (action == "memories") collect(local::LoadGuest(account.owner));
      else local::UpdateGuest(account.owner,[&](local::Guest& guest) {
        auto& all = guest.experiences;
        const auto& id = Text(args,"memory");
        auto it = std::find_if(all.begin(),all.end(),[&](const auto& item){return item.id == id && item.role == role;});
        if (it == all.end()) throw Failure{"invalid"};
        auto entry = *it;
        all.erase(it);
        if (action != "deleteMemory") {
          entry.approved = action == "approveMemory";
          if (entry.approved) entry.text = Text(args,"text");
          guest.AddExperience(std::move(entry));
        }
        collect(guest);
      });
      return Value(Map{{Value("rows"),Value(rows)}});
    }
    if (create && args.count(Value("id"))) throw Failure{"invalid"};
    if ((edit || create) && action == "pickPhoto") {
      const auto target = edit ? Text(args, "id") : std::string();
      if (edit) {
        const auto guest = local::LoadGuest(account.owner);
        const auto& role = guest.Get(target);
        if (target == local::kBuiltin || Text(args, "revision") != std::to_string(role.revision))
          throw Failure{"invalid"};
      }
      auto bytes = ChooseFile(false);
      rolePhoto = local::JpegURL(bytes);
      rolePhotoId = local::Scope();
      rolePhotoTarget = target;
      return Value(Map{{Value("photo"), Value(bytes)}, {Value("selection"), Value(rolePhotoId)}});
    }
    auto addSeats = [](Map& detail,const local::Guest* guest=nullptr,const std::string& role={}) {
#ifdef PHUB_GAME_SESSION
      List apps;
      for (const auto& table : packages::tableProfiles) {
        List seats;
        for (const auto& id : table.seats) seats.emplace_back(id);
        Map labels;
        for (const auto& [id,label] : table.labels) labels.emplace(Value(id),Value(label));
        std::string current;
        if (guest) {
          const auto& bindings=guest->RolesFor(table.app.id).seats;
          if (bindings.count(role)) current=bindings.at(role).first;
        }
        Map choices{{Value("seatLabels"),Value(labels)},{Value("seatIds"),Value(seats)},
                    {Value("seatTitle"),Value(table.app.title)},{Value("seatId"),Value(current)}};
        if (packages::tableProfiles.size()==1) detail.insert(choices.begin(),choices.end());
        else {
          choices.emplace(Value("entryId"),Value(table.app.id));
          apps.emplace_back(std::move(choices));
        }
      }
      if (!apps.empty()) detail.emplace(Value("seatApps"),Value(std::move(apps)));
#else
      (void)detail; (void)guest; (void)role;
#endif
    };
    if (action == "begin" && create) {
      Map detail{{Value("name"), Value("")}, {Value("prompt"), Value("")}};
      addSeats(detail);
      return Value(detail);
    }
    if (action == "begin" && edit) {
      const auto guest = local::LoadGuest(account.owner);
      const auto& role = guest.Get(Text(args, "id"));
      if (role.id == local::kBuiltin) throw Failure{"invalid"};
      Map result{{Value("name"), Value(role.name)}, {Value("prompt"), Value(role.persona)},
                 {Value("greeting"), Value(role.greeting)}, {Value("original"), Value(role.original)},
                 {Value("revision"), Value(std::to_string(role.revision))}};
      addSeats(result,&guest,role.id);
      result.emplace(Value("recording"), Value(!role.voice_hash.empty()));
      result.emplace(Value("voice"),Value(guest.Narration(role.id)));
      if (!role.photo.empty()) result.emplace(Value("photo"), Value(local::AvatarPreview(role.photo)));
      return Value(result);
    }
    const bool remove = page == "roles" && action == "remove";
    if (!remove && (!(create || edit) || action != "save")) throw Failure{"unavailable"};
    std::string prior, staged;
    try {
      local::UpdateGuest(account.owner, [&](local::Guest& guest) {
        const auto id = create ? "local:" + local::Scope() : Text(args, "id");
        bool changed = create;
        if (create) {
          guest.Create(id, Text(args, "name"), Text(args, "prompt"), Text(args, "greeting"));
        } else {
          const auto revision = guest.Get(id).revision;
          if (Text(args, "revision") != std::to_string(revision)) throw Failure{"busy"};
          if (guest.models.count(id)) prior = guest.models.at(id).key;
          if (remove) {
            guest.ArchiveRole(id,revision,!args.count(Value("reset")) || Argument<bool>(args,"reset"));
            if (guest.models.count(id)) prior.clear();
            return;
          }
          changed = guest.Get(id).name != Text(args,"name") || guest.Get(id).persona != Text(args,"prompt");
          guest.Edit(id, revision, Text(args, "name"), Text(args, "prompt"), Text(args, "greeting"));
        }
        // Editing a persona invalidates every outstanding binding to that role.
        if (changed) for (auto& [app,prefs] : guest.appRoles)
          if (prefs.seats.count(id)) prefs.seats.at(id).second = local::Scope();
        if (args.count(Value("seatId")) || args.count(Value("seatSelections"))) {
#ifdef PHUB_GAME_SESSION
          auto select = [&](const packages::TableProfile& table,const std::string& seat) {
            auto& bindings = guest.RolesFor(table.app.id).seats;
            if (seat.empty()) { bindings.erase(id); return; }
            if (!local::Guest::ValidSeat(seat) ||
                std::find(table.seats.begin(),table.seats.end(),seat) == table.seats.end())
              throw Failure{"invalid"};
            for (const auto& entry : bindings)
              if (entry.first != id && entry.second.first == seat) throw Failure{"seat_taken"};
            if (!bindings.count(id) || bindings.at(id).first != seat)
              bindings[id] = {seat,local::Scope()};
          };
          if (args.count(Value("seatId"))) {
            if (args.count(Value("seatSelections")) || packages::tableProfiles.size()!=1) throw Failure{"invalid"};
            select(packages::tableProfiles.front(),Text(args,"seatId"));
          } else {
            for (const auto& [key,value] : Argument<Map>(args,"seatSelections")) {
              const auto* app = std::get_if<std::string>(&key);
              const auto* seat = std::get_if<std::string>(&value);
              const auto* table = app ? packages::Table(*app) : nullptr;
              if (!seat || !table) throw Failure{"invalid"};
              select(*table,*seat);
            }
          }
#else
          throw Failure{"unavailable"};
#endif
        }
        if (args.count(Value("voice"))) {
          auto key = Speaker::RoleChoice(guest,Text(args,"voice"),true);
          if (key.empty()) guest.roleVoices.erase(id);
          else guest.roleVoices[id] = key;
        }
        if (args.count(Value("avatar"))) {
          const auto& change = Text(args,"avatar");
          if (change == "remove") guest.models.erase(id);
          else {
            auto& model = guest.models[id];
            if (change == "replace") {
              if (zipToken.empty() || !zipDigest.empty() || zipToken == model.key || zipToken != Text(args,"token") ||
                  zipTarget != (create ? "" : id) || zipBytes.empty()) throw Failure{"invalid"};
              model.key = zipToken;
              model.position.clear();
              staged = zipToken;
            } else if (change != "keep" || model.key.empty()) throw Failure{"invalid"};
            double scale = Argument<double>(args,"scale");
            if (scale != model.scale) model.position.clear();
            model.scale = scale;
            model.motion = Argument<double>(args,"motion");
            model.live = Argument<bool>(args,"live");
            if (!(model.scale>=.55 && model.scale<=1.65 && model.motion>=.25 && model.motion<=1)) throw Failure{"invalid"};
            if (change == "keep") prior.clear();
          }
        } else prior.clear();
        const auto mode = args.count(Value("photo")) ? Text(args, "photo") : "keep";
        if (mode == "set") {
          if (rolePhotoId.empty() || rolePhotoId != Text(args, "selection") ||
              rolePhotoTarget != (create ? "" : id)) throw Failure{"invalid"};
          guest.SetPhoto(id, rolePhoto);
        } else if (mode == "reset") guest.SetPhoto(id, "");
        else if (mode != "keep") throw Failure{"invalid"};
        if (!staged.empty()) local::WriteModelZip(account.owner,staged,zipBytes);
      });
    } catch (...) {
      if (!staged.empty()) local::WriteModelZip(account.owner,staged,{});
      throw;
    }
#ifdef PHUB_VIDEO_LIBRARY
    if (!create) videos.RevokeRole(Text(args,"id"));
#endif
    if (!prior.empty()) local::WriteModelZip(account.owner,prior,{});
    DiscardModel();
    rolePhotoId.clear();
    rolePhoto.clear();
    return Value(Map{});
  }

  void Handle(const std::string& method, const Map& args, Reply& reply) {
    if (method == "state") {
      if (job && !CheckAccount()) throw Failure{"account_changed"};
      if (!job && local::LoginConfigured()) {
        auto saved = local::RestoreAccount();
        if (!restored || saved.owner != account.owner || saved.refresh != account.refresh)
          Switch(std::move(saved));
        if (available && account.Expired() && GetTickCount64() >= retryAfter) {
          auto next = std::make_unique<Job>();
          next->auth = AuthOp::refresh;
          next->account = account;
          return Start(std::move(next), reply);
        }
      }
      return reply->Success(State());
    }
    if (!CheckAccount() || Text(args, "scope") != scope)
      throw Failure{method == "replayVoice" ? "unauthorized" : "account_changed"};
    if (method == "localApps.open") {
      const auto& data = Argument<std::vector<uint8_t>>(args,"bundle");
      const auto& declaration = Text(args,"manifest");
      if (declaration.size() > (256u<<10) || data.size()<12 || data.size()>(128u<<20))
        throw Failure{"invalid"};
      auto header = nlohmann::json{{"owner",account.SignedIn() ? account.owner : "windows-guest-v1"},{"id",Text(args,"id")},
                                   {"project",args.count(Value("project")) ? Text(args,"project") : ""},
                                   {"manifest",declaration}}.dump() + "\n";
      std::vector<uint8_t> frame(header.begin(),header.end());
      frame.insert(frame.end(),data.begin(),data.end());
      const auto project=args.count(Value("project"))?Text(args,"project"):std::string();
      const auto app=project.empty()?Text(args,"id"):"market-"+project;
      if (!Foreground() || !runtimes.OpenLocal(frame,app)) throw Failure{"unavailable"};
      return reply->Success(Value(true));
    }
    if (method == "serviceDemo") {
      std::vector<uint8_t> binding;
      if (args.count(Value("binding"))) {
        if (!account.SignedIn()) throw Failure{"unauthorized"};
        binding=Argument<std::vector<uint8_t>>(args,"binding");
        if (binding.empty() || binding.size()>2098176) throw Failure{"invalid"};
      }
      if (!Foreground() || !runtimes.OpenDemo(binding)) throw Failure{"unavailable"};
      return reply->Success(Value(true));
    }
    if (method == "privateMarket" || method == "openPrivate") {
      if (!available || !account.SignedIn() || !local::CatalogConfigured()) throw Failure{"unauthorized"};
      if (!Foreground()) throw Failure{"foreground_required"};
      if (job) throw Failure{"busy"};
      auto next = std::make_unique<Job>();
      next->auth = AuthOp::ownerMarket;
      next->account = account;
      auto& request = next->ownerMarket;
      request.scope = scope;
      request.opening = method == "openPrivate";
      if (request.opening) {
        auto item = privateOffers.find(Text(args,"id"));
        if (item == privateOffers.end()) throw Failure{"invalid"};
        request.selected = item->second;
      } else {
        privateOffers.clear();
        request.query = Text(args,"query");
        if (local::Wide(request.query).size() > 256) throw Failure{"invalid"};
      }
      return Start(std::move(next),reply);
    }
    if (method == "serviceTransfer") {
      if (!available || !account.SignedIn()) throw Failure{"unauthorized"};
      auto next = std::make_unique<Job>();
      next->auth = AuthOp::service;
      next->account = account;
      auto& t = next->transfer;
      t.action = Text(args,"action");
      if (t.action != "read" && !Foreground()) throw Failure{"foreground_required"};
      t.key = Text(args,"key");
      if (args.count(Value("grant"))) t.grant = Text(args,"grant");
      if (t.action == "save") {
        t.content = Text(args,"content");
        runtimes.CloseDemo();
      }
      return Start(std::move(next),reply);
    }
    if (method == "services") {
#ifdef PHUB_SCORE
      CheckService();
      if (scope != Text(args, "scope")) throw Failure{"account_changed"};
      return reply->Success(local::ServiceList(account.owner, service.get()));
#else
      return reply->Success(Value(List{}));
#endif
    }
#ifdef PHUB_SCORE
    if (method == "hostManagement" && Text(args, "page") == "services")
      return reply->Success(Services(args));
#endif
#ifdef PHUB_BLE
    if (method == "devices") {
      List rows;
      local::SavedDevices links;
      for (const auto& entry : local::DeviceBookmarks(account.owner, {}, {}, {}, &links))
        rows.emplace_back(Map{{Value("title"), Value(entry.second)}, {Value("installation"),Value(links[entry.first])}, {Value("connected"), Value(false)},
                              {Value("description"), Value("未连接")}});
      return reply->Success(Value(rows));
    }
    if (method == "hostManagement" && Text(args,"page") == "devices") return reply->Success(Devices(args));
#endif
#ifdef PHUB_GAME_SESSION
    if (method == "hostManagement" && Text(args,"page") == "apps.replays") {
      const auto& action = Text(args,"action");
      if (!Foreground()) throw Failure{"unavailable"};
      const auto id = action == "list" ? std::string() : Text(args,"id");
      if (action == "read" || action == "saveMemory") {
        const auto* table = packages::TableForHandle(id);
        if (!table) throw Failure{"stale_entry"};
        nlohmann::json game;
        Value result = local::GameReplays::Page(account.owner,false,"read",id,Argument<int32_t>(args,"step"),
                                                nullptr,nullptr,&game);
        const auto bindings = game.value("bindings",nlohmann::json::object());
        List offers;
        auto collect = [&](const local::Guest& guest) {
          for (const auto& [role,binding] : guest.RolesFor(table->app.id).seats) {
            const auto& seat = binding.first;
            if (!bindings.contains(seat) || bindings.at(seat) != binding.second) continue;
            std::string line;
            for (const auto& event : game.at("steps")) {
              if (event.contains("seat") && event.at("seat") == seat && event.contains("line") && event.at("line").is_string())
                line = event.at("line").get<std::string>();
            }
            offers.emplace_back(Map{{Value("seat"),Value(seat)},{Value("name"),Value(guest.Get(role).name)},
              {Value("text"),Value(std::string("在《")+table->app.title+"》中，我扮演了 " + seat + " 席。" + line)}});
          }
        };
        if (action == "saveMemory") {
          local::UpdateGuest(account.owner,[&](local::Guest& guest) {
            const auto& seat = Text(args,"seat");
            for (const auto& [role,binding] : guest.RolesFor(table->app.id).seats) {
              if (binding.first == seat && bindings.contains(seat) && bindings.at(seat) == binding.second) {
                guest.AddExperience({local::Scope(),id,role,Text(args,"text"),true});
                collect(guest);
                return;
              }
            }
            throw Failure{"invalid"};
          });
          std::get<Map>(result).emplace(Value("message"),Value("已保存角色经历"));
        } else collect(local::LoadGuest(account.owner));
        std::get<Map>(result).emplace(Value("offers"),Value(offers));
        return reply->Success(result);
      }
      if (action == "delete" && Argument<bool>(args,"also")) {
        local::GameReplays::Page(account.owner,false,"read",id,0);
        local::UpdateGuest(account.owner,[&](local::Guest& guest) {
          auto& items = guest.experiences;
          items.erase(std::remove_if(items.begin(),items.end(),[&](const auto& e){return e.game == id;}),items.end());
        });
      }
      if (action != "list" && action != "delete") throw Failure{"invalid"};
      const auto guest = local::LoadGuest(account.owner);
      return reply->Success(local::GameReplays::Page(account.owner,false,action,id,0,nullptr,nullptr,nullptr,&guest));
    }
#endif
    if (method == "visits") {
      const auto& action = Text(args, "action");
#ifdef PHUB_GAME_SESSION
      if ((action == "hide" || action == "replay") && Text(args,"handle").rfind("game:",0) == 0)
        return reply->Success(local::GameReplays::Page(account.owner,true,action,Text(args,"handle"),0));
#endif
      if (action != "list" && action != "hide" && action != "resolve") throw Failure{"invalid"};
      const auto rows = local::Visits(account.owner, action, action == "list" ? "" : Text(args, "handle"));
      if (action == "resolve") return reply->Success(Value(Map{{Value("entryId"), Value(rows.front().id)}}));
      List items;
      std::set<std::string> played;
#ifdef PHUB_GAME_SESSION
      if (action == "list") local::GameReplays::Page(account.owner,true,"list","",0,&items,&played);
#endif
      for (const auto& row : rows) {
        if (played.count(row.id)) continue;
        Map item{{Value("entryId"), Value(row.id)}, {Value("time"), Value(row.time)},
                 {Value("handle"), Value(row.handle)}, {Value("steps"), Value(0)},
                 {Value("finished"), Value(false)}};
        phub::RecentProgress value;
        if (phub::RecentProgress::Read(row.progress, value) && value.current >= 0) {
          Map progress{{Value(value.total ? "current" : "percent"), Value(value.current)}};
          if (value.total) progress.emplace(Value("total"), Value(value.total));
          item.emplace(Value("progress"), Value(progress));
        }
        items.emplace_back(item);
      }
      if (!played.empty()) {
        std::stable_sort(items.begin(),items.end(),[](const Value& a, const Value& b) {
          return Argument<int64_t>(std::get<Map>(a),"time") > Argument<int64_t>(std::get<Map>(b),"time");
        });
      }
      return reply->Success(Value(Map{{Value("items"), Value(items)}}));
    }
    if (method == "hostAccount") {
      const auto& page = Text(args, "page");
      const auto& action = Text(args, "action");
      if (picking) throw Failure{"busy"};
      if (page == "profile.account" && action == "read") {
        return reply->Success(Value(Map{{Value("configured"), Value(available && local::LoginConfigured())},
          {Value("signedIn"), Value(account.SignedIn())}, {Value("email"), Value(account.email)}}));
      }
      if (!available || !local::LoginConfigured()) throw Failure{"unavailable"};
      if (page == "login" && action == "read" && !account.SignedIn())
        return reply->Success(Value(Map{{Value("google"), Value(false)}}));
      if (!Foreground()) throw Failure{"foreground_required"};
      auto next = std::make_unique<Job>();
      next->page.page = page;
      next->page.action = action;
      if (page == "login") {
        if (account.SignedIn() || (action != "password" && action != "signup" && action != "recover"))
          throw Failure{"invalid"};
        next->email = Text(args, "email");
        if (next->email.find('@') == std::string::npos || local::Wide(next->email).size() > 320)
          throw Failure{"invalid"};
        if (action != "recover") {
          next->password = Text(args, "password");
          if (next->password.empty() || local::Wide(next->password).size() > 4096) throw Failure{"invalid"};
        }
        next->auth = action == "password" ? AuthOp::login : AuthOp::mail;
#ifdef PHUB_SCAN
        next->resumeScan = action == "password" && args.count(Value("resumeScan")) &&
            Argument<bool>(args, "resumeScan");
#endif
      } else {
        if (!account.SignedIn()) throw Failure{"unauthorized"};
        next->auth = AuthOp::page;
        next->account = account;
        if (page == "profile.profile" && action == "pick") {
          if (job) throw Failure{"busy"};
          auto bytes = ChooseFile(false);
          auto encoded = local::JpegURL(bytes);
          photoId = local::Scope();
          photo = std::move(encoded);
          return reply->Success(Value(Map{{Value("preview"), Value(bytes)}, {Value("selection"), Value(photoId)}}));
        }
        if (page == "profile.profile" && action == "save") {
          if (args.count(Value("selection"))) {
            if (photoId.empty() || photoId != Text(args, "selection")) throw Failure{"invalid"};
            next->page.avatar = photo;
          }
          next->page.name = Text(args, "name");
          next->page.bio = Text(args, "bio");
          next->page.version = Text(args, "version");
          next->page.remove = args.count(Value("remove")) && Argument<bool>(args, "remove");
        } else if (page == "profile.redeem" && action == "redeem") {
          next->page.code = Text(args, "code");
        } else if (action != "read") throw Failure{"invalid"};
      }
      return Start(std::move(next), reply);
    }
    if (method == "logout") {
      if (!account.SignedIn()) throw Failure{"unauthorized"};
      if (job) throw Failure{"busy"};
      auto next = std::make_unique<Job>();
      next->auth = AuthOp::logout;
      next->account = account;
      local::SaveAccount({}, account);
      Switch({});
      channel.InvokeMethod("stateChanged", nullptr);
      if (!available) return reply->Success(Value(true));
      return Start(std::move(next), reply);
    }
#ifdef PHUB_SCAN
    if (method == "verifyLaunch") {
      const auto& id = Text(args, "id");
      return reply->Success(Value(!id.empty() && CanScan(id) && local::VerifyMarketCopy(account.owner, id)));
    }
    if (method == "hostScanner") {
      const auto& action = Text(args, "action");
      if (action == "stop") {
        StopScan();
        if (job && job->scanning && !scanStopping) {
          scanStopping = std::move(reply);
          return;
        }
        return reply->Success(Value(Map{}));
      }
      if (job || picking) throw Failure{"busy"};
      if (!Foreground() || !CanScan()) throw Failure{"foreground_required"};
      auto next = std::make_unique<Job>();
      next->scanning = true;
      if (action == "resume") {
        if (!CanResumeScan()) throw Failure{"cancelled"};
        next->scanCode = std::move(pendingScan);
        StopScan();
      } else if (action == "album") {
        StopScan();
        next->image = std::make_shared<local::Photo>();
        ChooseFile(false, next->image.get());
      } else {
        if (action == "camera") {
          StopScan();
          camera = std::make_shared<local::ScanCamera>();
        } else if (action != "frame" || !camera) throw Failure{"invalid"};
        next->camera = camera;
      }
      next->account = account;
      return Start(std::move(next), reply);
    }
#endif
    if (method == "installedIcons" || method == "market" || method == "downloads" || method == "download" || method == "remove")
      return Market(method, args, reply);
    if (method == "hostSettings") {
      const auto& action = Text(args, "action");
#ifdef PHUB_VIDEO_LIBRARY
      if (Text(args, "page") == "profile.videos") {
        auto exchange=[this](video::PlaybackRequest request){return runtimes.VideoControl(account.owner,request);};
        const bool attach=action=="open" && args.count(Value("authorizedSourceId"));
        if (attach || action=="command" || action=="events" || action=="watch" || action=="close") {
          if (action!="events" && action!="close" && !Foreground() && (attach || !videos.Foreground()))
            throw Failure{"foreground_required"};
          return reply->Success(videos.PlayerAction(account.owner,action,args,exchange));
        }
        if (action!="read" && action!="cancel" && !Foreground()) throw Failure{"foreground_required"};
        // Account and scope are already checked. A matched poll needs no
        // runtime IPC, voice directory, extension registry or library scan.
        if (action=="read") {
          if (auto progress=videos.Progress(account.owner,args)) return reply->Success(*progress);
        }
        bool frames=false,sound=false;
        std::set<std::string> external;
        if (action == "redo") {
          const auto& plugins = Argument<List>(args, "plugins");
          sound = Argument<bool>(args, "sound");
          for (const auto& plugin : plugins) {
            if (!std::holds_alternative<std::string>(plugin)) throw Failure{"invalid"};
            const auto& id=std::get<std::string>(plugin);
            if (id==video::brightnessId && !frames) frames=true;
            else if (id==video::brightnessId || !external.insert(id).second) throw Failure{"invalid"};
          }
        }
        bool changed=false;
#ifdef PHUB_VIDEO_HOOKS
        if (action=="import") {
          auto data=ChooseFile(true,nullptr,true);
          videos.Install(account.owner,std::string(data.begin(),data.end()));
          changed=true;
        } else if (action=="uninstall") {
          videos.Uninstall(account.owner,Text(args,"id"));
          changed=true;
        }
#endif
        const bool speech = action == "speechInstall" || action == "speechCancel";
        const bool model = speech || action == "audioInstall" || action == "audioCancel";
        if (model) speaker.Download(speech ? "VIDEO_ASR" : "VIDEO_AUDIO",action == "audioCancel" || action == "speechCancel");
        auto id = model || changed || action == "read" ? std::string{} : Text(args, "id");
        const bool restricted=action=="download" && args.count(Value("wifi")) && Argument<bool>(args,"wifi");
        const auto operation=(model || changed) ? "read" : restricted ? "downloadUnmetered" : action;
        auto response=videos.Handle(window, account.owner, runtimes.VideoStatus(), operation,
                                            id, local::VoiceDirectory(), frames, sound, external,
                                            action=="redo" && args.count(Value("continueAnalysis")) &&
                                                Argument<bool>(args,"continueAnalysis"),args);
        if (action=="read") video::wire::Online::Inspect(exchange({}),std::get<Map>(response));
        return reply->Success(response);
      }
#endif
      if (Text(args, "page") == "profile.voice") {
        if (!speaker.replay) throw Failure{"unavailable"};
        auto guest = local::LoadGuest(account.owner);
        speaker.owner = account.owner;
        speaker.Choose(guest.systemVoice);
        if (action == "download" || action == "cancel") {
          if (Text(args,"id") == "VIDEO_AUDIO" || Text(args,"id") == "VIDEO_ASR") throw Failure{"invalid"};
          speaker.Download(Text(args,"id"),action == "cancel");
        } else if (action == "import") {
          if (!Foreground() || job || picking) throw Failure{"busy"};
          const auto mode = speaker.Mode();
          if (mode != "ZIP_FAST" && mode != "ZIP_QUALITY") throw Failure{"invalid"};
          const auto name = Text(args,"name"), transcript = Text(args,"transcript");
          auto wideText = local::Wide(transcript);
          auto wideName = local::Wide(name);
          const auto length = wideText.size();
          if (name.empty() || wideName.size() > 24 || !length || length > 300 ||
              name.find_first_not_of(" \t\r\n") == std::string::npos) throw Failure{"invalid"};
          std::vector<WORD> kinds(length);
          if (!GetStringTypeW(CT_CTYPE1,wideText.data(),static_cast<int>(length),kinds.data()) ||
              std::none_of(kinds.begin(),kinds.end(),[](WORD kind) { return kind & (C1_ALPHA | C1_DIGIT); }))
            throw Failure{"invalid"};
          speaker.Stop();
          const auto expected = scope;
          picking = true;
          std::vector<uint8_t> bytes;
          try { bytes = local::PickVoice(window); }
          catch (...) { picking = false; throw; }
          picking = false;
          if (!CheckAccount() || scope != expected || !Foreground()) throw Failure{"account_changed"};
          auto key = local::Scope();
          local::WriteVoice(account.owner,key,transcript + '\0' + std::string(bytes.begin(),bytes.end()));
          try {
            local::UpdateGuest(account.owner,[&](local::Guest& state) {
              if (state.systemVoice != guest.systemVoice) throw Failure{"cancelled"};
              for (const auto& entry : state.voiceSamples)
                if (CompareStringOrdinal(local::Wide(entry.second).c_str(),-1,wideName.c_str(),-1,TRUE) == CSTR_EQUAL)
                  throw Failure{"invalid"};
              state.voiceSamples[key] = name;
              state.systemVoice = mode + ":" + key;
            });
          } catch (...) { local::WriteVoice(account.owner,key,{}); throw; }
        } else if (action == "delete") {
          const auto key = Text(args,"id");
          speaker.Stop();
          local::UpdateGuest(account.owner,[&](local::Guest& state) {
            if (!state.voiceSamples.erase(key)) throw Failure{"invalid"};
            for (auto it = state.roleVoices.begin(); it != state.roleVoices.end();) {
              if (it->second == "ZIP_FAST:" + key || it->second == "ZIP_QUALITY:" + key)
                it = state.roleVoices.erase(it);
              else ++it;
            }
            auto colon = state.systemVoice.find(':');
            if (colon != std::string::npos && state.systemVoice.substr(colon+1) == key)
              state.systemVoice.resize(colon);
          });
          local::WriteVoice(account.owner,key,{});
        } else if (action == "select") {
          auto id = Text(args,"id");
          if (id.empty() || id.find(':') != std::string::npos) throw Failure{"invalid"};
          if (id == "default") id.clear();
          auto ref = args.find(Value("sample"));
          if (ref != args.end() && ref->second.index() != 0) {
            if (id != "ZIP_FAST" && id != "ZIP_QUALITY") throw Failure{"invalid"};
            auto key = Text(args,"sample");
            if (!guest.voiceSamples.count(key)) throw Failure{"invalid"};
            id += ":" + key;
          }
          const auto previous = speaker.currentVoice;
          speaker.Choose(id, true);
          try { local::UpdateGuest(account.owner, [&](local::Guest& state) {
            auto colon = id.find(':');
            if (colon != std::string::npos && !state.voiceSamples.count(id.substr(colon+1))) throw Failure{"invalid"};
            state.systemVoice = id;
          }); }
          catch (...) { speaker.Choose(previous); throw; }
        } else if (action == "preview") {
          if (!Foreground()) throw Failure{"foreground_required"};
          if (job) throw Failure{"busy"};
          if (speaker.Native()) speaker.Synthesize("你好，我是你的陪玩助手。今天想玩什么？",nullptr,true);
          else {
            speaker.Stop();
            if (!speaker.Speak(L"你好，我是你的陪玩助手。今天想玩什么？", &speaker.preview))
              throw Failure{"unavailable"};
          }
        } else if (action == "stop") {
          if (speaker.preview) speaker.Stop();
        } else if (action != "read") throw Failure{"invalid"};
        guest = local::LoadGuest(account.owner);
        speaker.Choose(guest.systemVoice);
        return reply->Success(speaker.Settings(guest));
      }
      if (Text(args, "page") == "profile.network") {
        if (action == "test") {
          if (!available || !local::CatalogConfigured()) throw Failure{"unavailable"};
          auto next = std::make_unique<Job>();
          next->auth = AuthOp::page;
          next->account = account;
          next->page.page = "profile.network";
          next->page.name = Text(args, "address");
          return Start(std::move(next), reply);
        }
        if (action == "save") {
          auto route = Argument<bool>(args, "enabled") ? local::ProxyAddress(Text(args, "address")) : "direct";
          local::ProxySetting(&route);
        } else if (action != "read") throw Failure{"invalid"};
        return reply->Success(Value(NetworkSettings()));
      }
      if (Text(args, "page") == "profile.model") {
        if (!available) throw Failure{"unavailable"};
        if (action == "read" || action == "download" || action == "cancel" || action == "benchmark" ||
            action == "refresh" || action == "select" || action == "delete") {
          if (action == "cancel") {
            refreshCancelled = true;
            phub_weight_cancel();
            CancelBenchmark();
          } else if (action == "benchmark") {
            StartBenchmark(Text(args,"id"));
          } else if (action != "read") {
            if (!Foreground()) throw Failure{"foreground_required"};
            if (job || Measuring() || WeightBusy()) throw Failure{"busy"};
            CancelBenchmark();
            lastWeight = -1;
            refreshFailed = false;
            if (action == "download") {
              DownloadWeight(WeightTarget(Text(args,"id"),args.count(Value("vision")) && Argument<bool>(args,"vision")));
            } else if (action == "refresh") {
              refreshCancelled = false;
              catalogRefresh = std::async(std::launch::async,local::RefreshWeights,std::cref(refreshCancelled));
            } else {
              const auto id = Text(args,"id");
              const auto index = local::WeightIndex(id);
              if (!local::ModelPresent(index)) throw Failure{"invalid"};
              if (action == "delete") {
                const auto guest = local::LoadGuest(account.owner);
                if (guest.engine == "local" && local::SelectedWeight(guest.localModel) == index) throw Failure{"busy"};
                local::RemoveWeight(index);
              } else {
                local::UpdateGuest(account.owner, [&](local::Guest& guest) {
                  guest.engine = "local";
                  guest.localModel = id;
                });
                SelectEngine("local",{},true);
              }
            }
          }
          return reply->Success(ModelSettings());
        }
        if (!CloudReady()) throw Failure{"unauthorized"};
        if (action == "cloudList") {
          auto next = std::make_unique<Job>();
          next->auth = AuthOp::page;
          next->account = account;
          next->page.page = "profile.model";
          return Start(std::move(next), reply);
        }
        if (action == "cloud") {
          const auto& id = Text(args, "id");
          if (!id.empty() && std::none_of(models.begin(), models.end(),
              [&](const auto& entry) { return entry.first == id; })) throw Failure{"invalid"};
          if (job) throw Failure{"busy"};
          local::UpdateGuest(account.owner, [&](local::Guest& guest) {
            guest.engine = "cloud";
            guest.cloudModel = id;
          });
          SelectEngine("cloud");
        } else if (action != "read") throw Failure{"invalid"};
        return reply->Success(ModelSettings());
      }
      if (Text(args, "page") == "profile.api") {
        if (!available) throw Failure{"unavailable"};
        local::CustomModel config;
        if (action != "clear") config = local::CustomModel::Load(account.owner);
        auto name = local::LoadGuest(account.owner).engine;
        if (action == "save" || action == "clear") {
#ifdef PHUB_VIDEO_LIBRARY
          videos.RevokeModel();
#endif
          if (action == "save") {
            config.Save(account.owner, Text(args, "address"), Text(args, "model"), Text(args, "secret"));
            name = "custom";
          } else {
            const std::string empty;
            local::CustomSettings(account.owner, &empty);
            if (name == "custom") name = "local";
          }
          SelectEngine(name, config.revision);
          local::UpdateGuest(account.owner, [&](local::Guest& guest) { guest.engine = name; });
        } else if (action != "read" && action != "search") throw Failure{"invalid"};
        Map value{{Value("enabled"), Value(name == "custom" && !config.model.empty())}};
        auto search = local::SearchConfig::Load(account.owner);
        if (action == "search") {
          if (!Foreground()) throw Failure{"foreground_required"};
          if (!search.Save(account.owner, Text(args,"searchAddress"), Argument<bool>(args,"searchEnabled")))
            value.emplace(Value("error"), Value("请填写 SearXNG 的 HTTPS 地址，不含凭据、查询参数或片段"));
        }
        value.emplace(Value("searchAvailable"), Value(true));
        value.emplace(Value("searchAddress"), Value(search.address));
        value.emplace(Value("searchEnabled"), Value(search.enabled));
        if (!config.model.empty()) {
          value.emplace(Value("model"), Value(config.model));
          value.emplace(Value("address"), Value(config.address));
        }
        return reply->Success(Value(value));
      }
      if (Text(args, "page") == "profile.lexicon") {
        if (!available) throw Failure{"unavailable"};
        if (action == "import") {
          if (!Foreground()) throw Failure{"foreground_required"};
          return reply->Success(Value(Map{{Value("csv"), Value(ChooseFile(true))}}));
        }
        const auto apps = Companions();
        if (action == "selectCompanion") {
          const auto id = Text(args,"id");
          const auto app = args.count(Value("entryId")) ? Text(args,"entryId") :
                           apps.size()==1 ? apps.front().id : std::string();
          if (std::none_of(apps.begin(),apps.end(),[&](const Entry& entry){ return entry.id==app; }))
            throw Failure{"invalid"};
          local::UpdateGuest(account.owner,[&](local::Guest& guest){ guest.RolesFor(app).companion = guest.Get(id).id; });
          return reply->Success(Value(Map{{Value("companionRole"),Value(id)},{Value("entryId"),Value(app)}}));
        }
        auto state = local::LexiconSettings(account.owner, action,
            action == "set" && Argument<bool>(args, "enabled"),
            action == "install" ? Argument<std::vector<uint8_t>>(args, "csv") : std::vector<uint8_t>{});
        Map result{{Value("enabled"), Value(state.enabled)}};
        if (!apps.empty()) {
          const auto guest = local::LoadGuest(account.owner);
          List choices;
          for (const auto& app : apps) {
            const auto& role = guest.RolesFor(app.id).companion;
            choices.emplace_back(Map{{Value("entryId"),Value(app.id)},{Value("title"),Value(app.title)},
                                     {Value("roleId"),Value(role)}});
            if (apps.size()==1) result.emplace(Value("companionRole"),Value(role));
          }
          result.emplace(Value("companionApps"),Value(std::move(choices)));
        }
        if (!state.csv.empty()) result.emplace(Value("csv"), Value(std::move(state.csv)));
        return reply->Success(Value(result));
      }
      if (Text(args, "page") == "profile.storage") {
        if (!available || !local::CatalogConfigured()) throw Failure{"unavailable"};
        if (action == "clear" && Text(args, "id") == "IMAGES") {
          ++cacheGeneration;
          imageCache.clear();
        } else if (action != "read") {
          throw Failure{"invalid"};
        }
        int64_t total = 0;
        for (const auto& entry : imageCache) total += static_cast<int64_t>(entry.second.size());
        return reply->Success(Value(Map{{Value("previewOnly"), Value(true)}, {Value("IMAGES"), Value(total)}}));
      }
      if (action != "read" && action != "set") throw Failure{"invalid"};
      const auto value = local::Preference(Text(args, "page"), action == "set" ? &Text(args, "value") : nullptr);
      return reply->Success(Value(Map{{Value("value"), Value(value)}}));
    }
    if (method == "hostAvatar") return reply->Success(Avatar(args));
    if (method == "hostRoles") {
      if (Text(args, "action") == "portrait") return Portrait(args, reply);
      if (Text(args, "action") == "stop") {
        if (job && job->IsPreview()) job->cancelled = true;
        speaker.Stop();
        return reply->Success(Value(Map{}));
      }
      if (job) throw Failure{"busy"};
      if (!Foreground()) throw Failure{"foreground_required"};
      speaker.Stop();
      if (Text(args, "page") == "role.directory" ||
          (Text(args, "page") == "role.edit" && Text(args, "action") == "sample")) return Catalog(args, reply);
      if (Text(args,"action") == "speak") {
        const auto guest = local::LoadGuest(account.owner);
        auto key = Speaker::RoleChoice(guest,Text(args,"voice"),true);
        return speaker.Replay("你好，我是你的陪玩助手。今天想玩什么？",reply,key);
      }
      return reply->Success(LocalRoles(args));
    }
    if (method == "allConversations") {
      List values;
      archives.clear();
      for (const auto& [source, row] : local::LoadGuest(account.owner).Archives()) {
        auto key = local::Scope();
        archives.emplace(key, source);
        Map item{{Value("archive"), Value(key)}, {Value("name"), Value(source.name)},
                 {Value("text"), Value(row.text)}, {Value("updatedAt"), Value(row.updated_at)}};
        if (!source.removed) {
          item.emplace(Value("role"), Value(row.target.role));
          if (!row.target.thread.empty()) item.emplace(Value("thread"), Value(row.target.thread));
        }
        values.emplace_back(std::move(item));
      }
      return reply->Success(Value(values));
    }
    if (method == "restoreConversation" || method == "discardConversation") {
      if (job) throw Failure{"busy"};
      auto it = archives.find(Text(args, "archive"));
      if (it == archives.end()) throw Failure{"invalid"};
      local::Target destination;
      if (method == "restoreConversation") destination = {Text(args, "role"), local::Scope()};
      speaker.Stop();
      local::UpdateGuest(account.owner, [&](local::Guest& guest) {
        guest.ChangeArchive(it->second, destination);
      });
      archives.erase(it);
      return reply->Success(Value(destination.thread));
    }
    if (method == "conversations") {
      List values;
      for (const auto& row : local::LoadGuest(account.owner).Conversations()) {
        Map item{{Value("role"), Value(row.target.role)}, {Value("text"), Value(row.text)},
                 {Value("updatedAt"), Value(row.updated_at)}};
        if (!row.target.thread.empty()) item.emplace(Value("thread"), Value(row.target.thread));
        values.emplace_back(std::move(item));
      }
      return reply->Success(Value(values));
    }
    if (method == "newThread") {
      if (args.count(Value("thread"))) throw Failure{"invalid"};
      if (job) throw Failure{"busy"};
      const auto guest = local::LoadGuest(account.owner);
      return reply->Success(Value(drafts.NewThread(guest, Text(args, "role"), local::Scope())));
    }
    if (method == "discardChatImage") {
      if (Text(args, "token") == attachmentToken) attachment.reset();
      return reply->Success(Value(true));
    }
    if (method == "chatImage")
      return reply->Success(Value(local::ChatImage(account.owner, TargetFrom(args), Text(args, "image"))));
    if (method == "pickChatImage") {
      const auto target = TargetFrom(args);
      if (job || !(selected == target) || !Foreground()) throw Failure{"unavailable"};
      const auto engine = selectedEngine;
      auto image = std::make_shared<local::Photo>();
      try { image->jpeg = ChooseFile(false, image.get()); }
      catch (Failure error) {
        if (std::string(error.code) == "cancelled") return reply->Success(Value(Map{}));
        throw;
      }
      if (engine != selectedEngine || job || !(selected == target)) throw Failure{"cancelled"};
      local::LoadGuest(account.owner).History(target, drafts);
      attachmentEngine = engine;
      attachmentToken = local::Scope();
      attachmentTarget = target;
      attachment = image;
      return reply->Success(Value(Map{{Value("token"), Value(attachmentToken)}, {Value("bytes"), Value(image->jpeg)}}));
    }
    if (method == "history") {
      auto limit = Argument<int32_t>(args, "limit");
      if (limit < 1 || limit > 200) throw Failure{"invalid"};
      const auto guest = local::LoadGuest(account.owner);
      const auto target = TargetFrom(args);
      List values;
      for (const auto& line : guest.History(target, drafts).Recent(static_cast<size_t>(limit))) {
        Map row{{Value("role"), Value(line.role)}, {Value("text"), Value(line.text)}};
        if (!line.image.empty()) row.emplace(Value("image"), Value(line.image));
        values.emplace_back(std::move(row));
      }
      const bool changed_role = selected.role != target.role;
      if (!(selected == target)) {
        attachment.reset();
        speaker.Stop();
        if (job && job->target == selected) job->cancelled = true;
        selected = target;
      }
      reply->Success(Value(values));
      // Voice settings belong to the role, not to individual conversations.
      if (changed_role) channel.InvokeMethod("stateChanged", nullptr);
      return;
    }
#ifdef PHUB_SYSTEM_SHARE
    if (method == "shareText") {
      if (job) throw Failure{"busy"};
      if (!Foreground()) throw Failure{"foreground_required"};
      const auto target = TargetFrom(args);
      if (!(target == selected)) throw Failure{"invalid"};
      const auto guest = local::LoadGuest(account.owner);
      share.Show(window, guest.History(target, drafts).StoredMessage(Text(args, "author"), Text(args, "text")));
      return reply->Success(Value(true));
    }
#endif
    if (method == "replayVoice") {
      if (job) throw Failure{"busy"};
      if (!speaker.replay) throw Failure{"unavailable"};
      const auto target = TargetFrom(args);
      if (!(target == selected)) throw Failure{"invalid"};
      const auto guest = local::LoadGuest(account.owner);
      const auto& message = guest.History(target, drafts).Replay(Text(args, "text"));
      if (!Foreground()) throw Failure{"foreground_required"};
      return speaker.Replay(message, reply, Speaker::RoleChoice(guest,guest.Narration(target.role),false));
    }
    if (method == "send") {
      if (job || Measuring()) throw Failure{"busy"};
      auto next = std::make_unique<Job>();
      next->target = TargetFrom(args);
      if (!(next->target == selected)) throw Failure{"invalid"};
      next->id = Text(args, "requestId");
      next->prompt = Text(args, "text");
      const auto start = next->prompt.find_first_not_of(" \t\n\r");
      if (start != std::string::npos) {
        auto trimmed = next->prompt.substr(start, next->prompt.find_last_not_of(" \t\n\r") - start + 1);
        if (PhPrivateCommand(trimmed)) next->prompt = trimmed;
      }
      const auto* counter = PhCounterCommand(next->prompt);
      const bool counterRead = counter != nullptr;
      if (!counterRead && PhPrivateCommand(next->prompt)) throw Failure{"unavailable"};
      if (counterRead && selectedEngine != "local") throw Failure{"score_local_only"};
#ifndef PHUB_SCORE
      if (counterRead) throw Failure{"score_grant_required"};
#endif
      const auto guest = local::LoadGuest(account.owner);
      if (selectedEngine != guest.engine) throw Failure{"cancelled"};
      if (selectedEngine == "local") next->weight = local::SelectedWeight(guest.localModel);
      if (args.count(Value("attachment"))) {
        if (selectedEngine != attachmentEngine || !attachment || attachmentToken != Text(args, "attachment") ||
            !(attachmentTarget == next->target) || counterRead) throw Failure{"invalid"};
        if (selectedEngine == "local" && (Vision(next->weight) < 0 || !local::ModelPresent(Vision(next->weight))))
          throw Failure{"vision_missing"};
        next->image = attachment;
      }
      if (next->id.empty() || next->id.size() > 128 || next->prompt.empty() ||
          next->prompt.size() > 8000 || local::Wide(next->prompt).size() > 2000 ||
          next->prompt.find_first_not_of(" \n\r\t") == std::string::npos ||
          !seen.insert(next->id).second) throw Failure{"invalid"};
#ifdef PHUB_SCORE
      if (counterRead) {
        if (next->target.role != local::kBuiltin) throw Failure{"score_local_only"};
        CheckService();
        if (!service || &service->Profile() != counter || !Foreground()) throw Failure{"score_grant_required"};
        service->Claim();
        speaker.Stop();
        next->scoring = true;
        try {
          ScoreChanged();
          return Start(std::move(next), reply);
        } catch (...) {
          service->Release("");
          ScoreChanged();
          throw;
        }
      }
#endif
      // Capture both context and revision at acceptance. Another window can
      // clear the chat before the worker starts, or while it is generating.
      const auto& card = guest.Get(next->target.role);
      next->revision = card.revision;
      next->history = guest.History(next->target, drafts).Recent(18);
      if (args.count(Value("scene"))) {
        next->scene = Text(args, "scene");
        if (next->scene.size() > 8000) throw Failure{"invalid"};
        local::Wide(next->scene);
        size_t count = 0;
        for (unsigned char c : next->scene) if ((c & 0xc0) != 0x80) ++count;
        if (count > 2000) throw Failure{"invalid"};
      }
      if (!counterRead && (selectedEngine == "local" || !account.owner.empty()))
        next->scene = guest.ChatScene(card.id,next->scene);
      next->engine = selectedEngine;
      next->searchOwner = account.owner;
      if (selectedEngine == "custom") {
        next->custom = local::CustomModel::Load(account.owner);
        if (next->custom.model.empty() || customRevision != next->custom.revision) throw Failure{"cancelled"};
        next->account.owner = account.owner;
        next->persona = card.persona;
      } else if (selectedEngine == "cloud") {
        if (!CloudReady() || (card.id != local::kBuiltin && !local::CardId(card.id))) throw Failure{"unauthorized"};
        next->account = account;
        next->cloudModel = guest.cloudModel;
        next->persona = card.persona;
      }
      if (card.id != local::kBuiltin) {
        next->persona = "你是" + card.name + "。\n" + card.persona;
        if (!card.greeting.empty() && next->history.empty()) next->persona += "\n开场白：" + card.greeting;
      }
      speaker.Stop();
      next->voice_generation = speaker.playback.Generation();
      next->externalSpeech = args.count(Value("externalSpeech")) && Argument<bool>(args,"externalSpeech");
      return Start(std::move(next), reply);
    }
    if (method == "installModel" || method == "installVision") {
      if (job || Measuring() || WeightBusy()) throw Failure{"busy"};
      auto next = std::make_unique<Job>();
      if (method == "installVision" && !args.count(Value("id"))) {
        next->weight = Vision(local::SelectedWeight(local::LoadGuest(account.owner).localModel));
        if (next->weight < 0) throw Failure{"invalid"};
      } else {
        next->weight = WeightTarget(args.count(Value("id")) ? Text(args,"id") : "qwen",method == "installVision");
      }
      const auto expected = scope;
      next->source = local::ChooseModel(window, next->weight);
      if (!CheckAccount() || scope != expected) throw Failure{"account_changed"};
      if (job || Measuring() || WeightBusy()) throw Failure{"busy"};
      return Start(std::move(next), reply);
    }
    if (method == "cancel") {
      const auto& id = Text(args, "requestId");
      if (job && !id.empty() && job->id == id && !stopping) {
        // A successful cancel acknowledges that the worker has stopped and
        // releases the caller to immediately start another turn.
        job->cancelled = true;
        stopping = std::move(reply);
        return;
      }
    } else if (method == "clear") {
      const auto target = TargetFrom(args);
      if (drafts.Contains(target)) {
        local::LoadGuest(account.owner).Get(target.role);
        drafts.Forget(target);
      } else {
        local::UpdateGuest(account.owner, [&](local::Guest& guest) { guest.Clear(target); });
      }
      if (attachmentTarget == target) attachment.reset();
      if (job && job->target == target) job->cancelled = true;
      if (selected == target) {
        speaker.Stop();
        selected.thread.clear();
      }
    } else if (method == "stopVoice") {
      if (job && job->IsPreview()) job->cancelled = true;
      speaker.Stop();
    } else if (method == "settings") {
      for (const auto& entry : args) {
        auto key = std::get_if<std::string>(&entry.first);
        if (!key || (*key != "scope" && *key != "role" && *key != "engine" && *key != "voice"))
          throw Failure{"invalid"};
      }
      if (!args.count(Value("engine")) && !args.count(Value("voice"))) throw Failure{"invalid"};
      if (args.count(Value("role")) && Text(args, "role") != selected.role) throw Failure{"invalid"};
      const bool setEngine = args.count(Value("engine")) != 0;
      const bool setVoice = args.count(Value("voice")) != 0;
      auto name = selectedEngine;
      std::string revision;
      if (setEngine) {
        const auto& engine = Text(args, "engine");
        if (engine != "cloud" && engine != "local" && engine != "custom") throw Failure{"invalid"};
        if (engine == "cloud" && !CloudReady()) throw Failure{"unauthorized"};
        if (engine == "custom") {
          revision = local::CustomModel::Load(account.owner).revision;
          if (!available || revision.empty()) throw Failure{"unavailable"};
        }
        name = engine;
      }
      if (setVoice && !speaker.replay) throw Failure{"unavailable"};
      const bool enabled = setVoice && Argument<bool>(args, "voice");
      local::UpdateGuest(account.owner, [&](local::Guest& guest) {
        if (setVoice) guest.SetVoice(selected.role, enabled);
        if (setEngine) guest.engine = name;
      });
      if (setEngine) SelectEngine(name, revision);
      if (setVoice && !enabled) speaker.Stop();
    } else {
      throw Failure{"unavailable"};
    }
    reply->Success(Value(true));
  }
};

WindowsBusiness::WindowsBusiness(flutter::BinaryMessenger* messenger, HWND window, RuntimeManager& runtimes)
    : impl_(std::make_unique<Impl>(messenger, window, runtimes)) {}
bool WindowsBusiness::CheckAccount() noexcept { return impl_->CheckAccount(); }
bool WindowsBusiness::MediaScope(const std::string& scope) const {
  return scope == impl_->scope && impl_->Foreground();
}
WindowsBusiness::~WindowsBusiness() = default;
}  // namespace phub
