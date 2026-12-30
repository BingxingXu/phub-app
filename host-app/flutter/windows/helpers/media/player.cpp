#include "player.h"
#include "quality.h"
#include <mfapi.h>
#include <mfidl.h>
#include <mfplay.h>
#include <commctrl.h>
#include <evr.h>
#include "danmaku_mixer.h"
#include <wrl/client.h>
#include <algorithm>
#include <cstring>
#include <limits>
#ifdef __MINGW32__
// Present in the MinGW mfplat import library, missing from its headers.
STDAPI MFCreateMFByteStreamOnStream(IStream*, IMFByteStream**);
#endif

namespace phub::media {
using Microsoft::WRL::ComPtr;
namespace {
void Check(HRESULT hr) { Require(SUCCEEDED(hr),"video_error"); }

// MFPlay implementations return either signed or unsigned 100 ns timestamps.
// Read the matching union member before converting to the session clock.
int64_t Milliseconds(PROPVARIANT& value) {
  int64_t result=-1;
  if (value.vt==VT_I8 && value.hVal.QuadPart>=0) result=value.hVal.QuadPart/10000;
  if (value.vt==VT_UI8) result=static_cast<int64_t>(value.uhVal.QuadPart/10000);
  PropVariantClear(&value);
  Require(result>=0,"video_error");
  return result;
}

// The decoder only gets an IStream. It cannot follow a CDN URL or forward
// cookies via an independent Media Foundation HTTP stack.
class VideoStream final : public IStream {
 public:
  VideoStream(Fetch fetch, std::shared_ptr<std::atomic<bool>> alive)
    : fetch_(std::move(fetch)), alive_(std::move(alive)) {}
  HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void** out) override {
    if (!out) return E_POINTER;
    *out = nullptr;
    if (iid != IID_IUnknown && iid != IID_ISequentialStream && iid != IID_IStream) return E_NOINTERFACE;
    *out = static_cast<IStream*>(this);
    AddRef();
    return S_OK;
  }
  ULONG STDMETHODCALLTYPE AddRef() override { return ++count_; }
  ULONG STDMETHODCALLTYPE Release() override {
    auto left=--count_;
    if (!left) delete this;
    return left;
  }
  HRESULT STDMETHODCALLTYPE Read(void* dst, ULONG count, ULONG* read) override {
    if (read) *read=0;
    if (!dst && count) return STG_E_INVALIDPOINTER;
    std::lock_guard<std::mutex> guard(lock_);
    try {
      if (!count) return S_OK;
      Length();
      ULONG done=0;
      while (done<count && pos_<total_) {
        auto n = std::min<ULONG>(count-done, 1024*1024);
        // A short read at offset zero must still validate the MP4 header.
        const auto requested=pos_==0 ? std::max<ULONG>(n,12) : n;
        auto chunk=fetch_(pos_,requested);
        if (!*alive_) return STG_E_REVERTED;
        if (chunk.bytes.empty() || chunk.bytes.size()>requested || chunk.total!=total_) return STG_E_READFAULT;
        if (chunk.bytes.size()>n) chunk.bytes.resize(n);
        std::memcpy(static_cast<char*>(dst)+done,chunk.bytes.data(),chunk.bytes.size());
        done+=static_cast<ULONG>(chunk.bytes.size());
        pos_+=chunk.bytes.size();
        if (read) *read=done;
      }
      return done==count ? S_OK : S_FALSE;
    } catch (...) { return STG_E_READFAULT; }
  }
  HRESULT STDMETHODCALLTYPE Seek(LARGE_INTEGER delta, DWORD origin, ULARGE_INTEGER* result) override {
    std::lock_guard<std::mutex> guard(lock_);
    if (!*alive_) return STG_E_REVERTED;
    int64_t start = 0;
    if (origin==STREAM_SEEK_END) {
      try { start=static_cast<int64_t>(Length()); } catch (...) { return STG_E_READFAULT; }
    } else if (origin==STREAM_SEEK_CUR) start=static_cast<int64_t>(pos_);
    else if (origin!=STREAM_SEEK_SET) return STG_E_INVALIDFUNCTION;
    if (delta.QuadPart < -start || delta.QuadPart>std::numeric_limits<int64_t>::max()-start)
      return STG_E_INVALIDFUNCTION;
    pos_=static_cast<uint64_t>(delta.QuadPart+start);
    if (result) result->QuadPart=pos_;
    return S_OK;
  }
  HRESULT STDMETHODCALLTYPE Stat(STATSTG* stat, DWORD) override {
    if (!stat) return STG_E_INVALIDPOINTER;
    std::lock_guard<std::mutex> guard(lock_);
    *stat={};
    stat->type=STGTY_STREAM;
    stat->grfMode=STGM_READ;
    try { stat->cbSize.QuadPart=Length(); } catch (...) { return STG_E_READFAULT; }
    return S_OK;
  }
  HRESULT STDMETHODCALLTYPE Write(const void*,ULONG,ULONG*) override { return STG_E_ACCESSDENIED; }
  HRESULT STDMETHODCALLTYPE SetSize(ULARGE_INTEGER) override { return STG_E_ACCESSDENIED; }
  HRESULT STDMETHODCALLTYPE CopyTo(IStream*,ULARGE_INTEGER,ULARGE_INTEGER*,ULARGE_INTEGER*) override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE Commit(DWORD) override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE Revert() override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE LockRegion(ULARGE_INTEGER,ULARGE_INTEGER,DWORD) override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE UnlockRegion(ULARGE_INTEGER,ULARGE_INTEGER,DWORD) override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE Clone(IStream**) override { return E_NOTIMPL; }
 private:
  uint64_t Length() {
    Require(*alive_,"closed");
    if (!total_) total_=fetch_(0,32).total;
    return total_;
  }
  std::atomic<ULONG> count_{1};
  std::mutex lock_;
  Fetch fetch_;
  std::shared_ptr<std::atomic<bool>> alive_;
  uint64_t pos_=0, total_=0;
};

// The source resolver finishes on MF worker threads. Only the child
// window thread may create an MFPlay item or notify the Lynx element.
constexpr UINT kTracksReady=WM_APP+0x518;
constexpr UINT kQualityTimeout=WM_APP+0x519;
constexpr UINT kPlaybackError=WM_APP+0x51a;
constexpr UINT kPrepare=WM_APP+0x51b;
constexpr UINT kWindowEnded=WM_APP+0x51d;
constexpr UINT kDanmaku=WM_APP+0x51c;
std::wstring MenuText(const std::string& text) {
  wchar_t label[33]{};
  Require(MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,text.c_str(),-1,label,33)>0);
  std::wstring result;
  for (auto ch:label) {
    if (!ch) break;
    if (ch=='&') result+=L'&'; // literal label, no application-defined accelerators
    result+=ch;
  }
  return result;
}
struct Pair {
  std::mutex mutex;
  HWND window=nullptr;
  ComPtr<IMFMediaSource> parts[2],aggregate;
  bool split=false,failed=false,delivered=false,offline=false;
  bool seeking=false; // UI thread only, suppress preroll frames until POSITION_SET
  bool Complete() const { return parts[0] && (!split || parts[1]); }
  DWORD picture=0;
  ComPtr<IMFActivate> renderer;
  ComPtr<IMFVideoDisplayControl> display;
  bool Bind(IMFPMediaItem* item) {
    ComPtr<IMFMediaSink> sink;
    if (!item || FAILED(renderer->ActivateObject(IID_PPV_ARGS(&sink))) ||
        FAILED(MFGetService(sink.Get(),MR_VIDEO_RENDER_SERVICE,IID_PPV_ARGS(&display)))) return false;
    return SUCCEEDED(item->SetStreamSink(picture,renderer.Get()));
  }
  void Resize() {
    RECT rect{};
    if (display && window && GetClientRect(window,&rect) && !IsRectEmpty(&rect))
      display->SetVideoPosition(nullptr,&rect);
  }
  bool HasFrame() {
    if (!display) return false;
    BITMAPINFOHEADER format{};
    format.biSize=sizeof(format);
    BYTE* image=nullptr;
    DWORD count=0;
    LONGLONG timestamp=0;
    HRESULT hr=display->GetCurrentImage(&format,&image,&count,&timestamp);
    bool ok=SUCCEEDED(hr) && image && count && format.biWidth>0 && format.biHeight!=0;
    CoTaskMemFree(image);
    return ok;
  }
  ~Pair() {
    if (renderer) renderer->ShutdownObject();
    if (aggregate) aggregate->Shutdown();
    else for (auto& source : parts) if (source) source->Shutdown();
  }
  void Finish(unsigned index,ComPtr<IMFMediaSource> source,bool ok) {
    std::lock_guard<std::mutex> guard(mutex);
    parts[index]=std::move(source);
    if (!ok) failed=true;
    if (window && !delivered && (failed || Complete()))
      PostMessageW(window,kTracksReady,0,0);
  }
};
class Resolve final : public IMFAsyncCallback {
  std::atomic<ULONG> refs_{1};
  std::shared_ptr<Pair> pair_;
  unsigned index_;
  ComPtr<IMFSourceResolver> resolver_;
 public:
  Resolve(std::shared_ptr<Pair> pair,unsigned index):pair_(std::move(pair)),index_(index) {}
  void Begin(IMFByteStream* bytes) {
    Check(MFCreateSourceResolver(&resolver_));
    Check(resolver_->BeginCreateObjectFromByteStream(bytes,nullptr,MF_RESOLUTION_MEDIASOURCE,
                                                     nullptr,nullptr,this,nullptr));
  }
  HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid,void** out) override {
    if (!out) return E_POINTER;
    *out=nullptr;
    if (iid!=IID_IUnknown && iid!=__uuidof(IMFAsyncCallback)) return E_NOINTERFACE;
    *out=static_cast<IMFAsyncCallback*>(this);
    AddRef();
    return S_OK;
  }
  ULONG STDMETHODCALLTYPE AddRef() override { return ++refs_; }
  ULONG STDMETHODCALLTYPE Release() override {
    auto left=--refs_;
    if (!left) delete this;
    return left;
  }
  HRESULT STDMETHODCALLTYPE GetParameters(DWORD*,DWORD*) override { return E_NOTIMPL; }
  HRESULT STDMETHODCALLTYPE Invoke(IMFAsyncResult* result) override {
    ComPtr<IMFMediaSource> source;
    bool ok=false;
    try {
      MF_OBJECT_TYPE type{};
      ComPtr<IUnknown> object;
      Check(resolver_->EndCreateObjectFromByteStream(result,&type,&object));
      Require(type==MF_OBJECT_MEDIASOURCE);
      Check(object.As(&source));
      ComPtr<IMFPresentationDescriptor> presentation;
      Check(source->CreatePresentationDescriptor(&presentation));
      DWORD count=0;
      Check(presentation->GetStreamDescriptorCount(&count));
      Require(count>0 && count<=32 && (!pair_->split || count==1));
      for (DWORD i=0;i<count;++i) {
        BOOL selected=FALSE;
        ComPtr<IMFStreamDescriptor> stream;
        Check(presentation->GetStreamDescriptorByIndex(i,&selected,&stream));
        if (!selected) continue;
        ComPtr<IMFMediaTypeHandler> handler;
        Check(stream->GetMediaTypeHandler(&handler));
        GUID major{};
        Check(handler->GetMajorType(&major));
        if (major!=(index_ ? MFMediaType_Audio : MFMediaType_Video)) continue;
        if (!index_) pair_->picture=i;
        ok=true;
        break;
      }
    } catch (...) { ok=false; }
    pair_->Finish(index_,std::move(source),ok);
    return S_OK;
  }
};

class Events final : public IMFPMediaPlayerCallback {
 public:
  Events(std::shared_ptr<std::atomic<bool>> alive, Player::Event notify,std::weak_ptr<Pair> tracks)
      : alive_(std::move(alive)),notify_(std::move(notify)),tracks_(std::move(tracks)) {}
  HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void** out) override {
    if (!out) return E_POINTER;
    *out=nullptr;
    if (iid!=IID_IUnknown && iid!=__uuidof(IMFPMediaPlayerCallback)) return E_NOINTERFACE;
    *out=static_cast<IMFPMediaPlayerCallback*>(this);
    AddRef();
    return S_OK;
  }
  ULONG STDMETHODCALLTYPE AddRef() override { return ++refs_; }
  ULONG STDMETHODCALLTYPE Release() override {
    auto left=--refs_;
    if (!left) delete this;
    return left;
  }
  void STDMETHODCALLTYPE OnMediaPlayerEvent(MFP_EVENT_HEADER* e) override {
    if (!*alive_) return;
    try {
      if (FAILED(e->hrEvent)) return notify_("error");
      switch (e->eEventType) {
        case MFP_EVENT_TYPE_MEDIAITEM_SET:
          if (auto tracks=tracks_.lock()) {
            tracks->Resize();
            if (!tracks->offline) SetTimer(tracks->window,kTracksReady,125,nullptr);
          }
          return notify_("loaded");
        case MFP_EVENT_TYPE_MF: {
          auto tracks=tracks_.lock();
          if (!tracks) return;
          const auto type=reinterpret_cast<MFP_MF_EVENT*>(e)->MFEventType;
          if (type==MEBufferingStarted) notify_("buffering");
          if (type==MEBufferingStopped) notify_("buffered");
          return;
        }
        case MFP_EVENT_TYPE_PLAY: return notify_("play");
        case MFP_EVENT_TYPE_PAUSE: return notify_("pause");
        case MFP_EVENT_TYPE_POSITION_SET:
          if (auto tracks=tracks_.lock()) tracks->seeking=false;
          return notify_("seeked");
        case MFP_EVENT_TYPE_PLAYBACK_ENDED: return notify_("ended");
        case MFP_EVENT_TYPE_ERROR: return notify_("error");
        default: return;
      }
    } catch (...) { /* No exceptions across the COM boundary. */ }
  }
 private:
  std::atomic<ULONG> refs_{1};
  std::shared_ptr<std::atomic<bool>> alive_;
  Player::Event notify_;
  std::weak_ptr<Pair> tracks_;
};
}  // namespace

struct Player::Impl {
  ComPtr<IMFPMediaPlayer> player;
  ComPtr<IMFByteStream> bytes,audio;
  std::shared_ptr<Pair> pair;
  Event notify;
  Player* owner=nullptr;
  bool firstFrame=false;
  bool keepParent=false;
  std::function<bool()> prepared;
  Fetch input,soundInput;
  std::function<PreparedTracks()> tracksReady;
  bool resolving=false;
  void BeginResolve() {
    resolving=true;
    if (tracksReady) {
      auto tracks=tracksReady();
      tracksReady={};
      if (tracks.ended) {
        KillTimer(video,kPrepare);
        prepared={};
        Require(PostMessageW(video,kWindowEnded,0,0)!=FALSE);
        return;
      }
      soundInput=std::move(tracks.audio);
    }
    pair->split=bool(soundInput);
    if (soundInput) {
      ComPtr<IStream> sound;
      sound.Attach(new VideoStream(std::move(soundInput),alive));
      Check(MFCreateMFByteStreamOnStream(sound.Get(),&audio));
      ComPtr<IMFAttributes> soundMeta;
      Check(audio.As(&soundMeta));
      Check(soundMeta->SetString(MF_BYTESTREAM_CONTENT_TYPE,L"audio/mp4"));
    }
    // MF may ask for the stream length immediately when wrapping IStream.
    // Bind the protected cursor only after the worker has completed.
    ComPtr<IStream> stream;
    stream.Attach(new VideoStream(std::move(input),alive));
    Check(MFCreateMFByteStreamOnStream(stream.Get(),&bytes));
    ComPtr<IMFAttributes> meta;
    Check(bytes.As(&meta));
    Check(meta->SetString(MF_BYTESTREAM_CONTENT_TYPE,L"video/mp4"));
    for (unsigned i=0;i<(pair->split ? 2u : 1u);++i) {
      ComPtr<Resolve> resolver;
      resolver.Attach(new Resolve(pair,i));
      resolver->Begin(i ? audio.Get() : bytes.Get());
    }
  }
  DanmakuMixer overlay;
  bool ticking=false;
  void Schedule(bool enable) {
    if (enable==ticking) return;
    if (enable) ticking=SetTimer(video,kDanmaku,USER_TIMER_MINIMUM,nullptr)!=0;
    else { KillTimer(video,kDanmaku); ticking=false; }
  }
  void Tick() {
    if (!ticking || pair->seeking || !overlay.clock.Moving()) return Schedule(false);
    try {
      if (!overlay.Prepare(pair->renderer.Get()) || !overlay.Draw(owner->Position())) return Schedule(false);
      Schedule(overlay.clock.Moving());
    } catch (...) { overlay.Clear(); Schedule(false); }
  }
  HWND qualityButton=nullptr;
  QualityMenu quality;
  std::function<void(std::string)> select;
  uint64_t deadline=0;
  void LayoutButton() {
    if (!qualityButton) return;
    RECT rect{};
    GetClientRect(video,&rect);
    const int dpi=static_cast<int>(GetDpiForWindow(video));
    const int pad=MulDiv(8,dpi,96);
    const int width=std::clamp<int>(rect.right-2*pad,1,MulDiv(172,dpi,96));
    const int height=std::clamp<int>(rect.bottom-2*pad,1,MulDiv(32,dpi,96));
    SetWindowPos(qualityButton,HWND_TOP,std::max<int>(0,rect.right-width-pad),
                 std::max<int>(0,rect.bottom-height-pad),width,height,SWP_NOACTIVATE);
  }
  void ShowQuality() {
    if (!qualityButton || !IsWindowVisible(qualityButton) || !select) return;
    auto menu=CreatePopupMenu();
    if (!menu) return;
    const auto choices=quality;
    const auto pick=select;
    const auto live=alive;
    RECT anchor{};
    GetWindowRect(qualityButton,&anchor);
    UINT id=0;
    for (const auto& entry:choices.options) {
      AppendMenuW(menu,MF_STRING|(entry.first==choices.current ? MF_CHECKED : 0),
                  ++id,MenuText(entry.second).c_str());
    }
    SetFocus(video);
    const auto selected=static_cast<UINT>(TrackPopupMenu(menu,TPM_RETURNCMD|TPM_NONOTIFY|
      TPM_RIGHTALIGN|TPM_BOTTOMALIGN,anchor.right,anchor.top,0,video,nullptr));
    DestroyMenu(menu);
    // The popup pumps window messages, including source changes and teardown.
    if (*live && selected && selected<=choices.options.size() && quality.options==choices.options)
      pick(choices.options[selected-1].first);
  }
  static LRESULT CALLBACK Ready(HWND hwnd,UINT msg,WPARAM w,LPARAM l,UINT_PTR,DWORD_PTR context) {
    auto* self=reinterpret_cast<Impl*>(context);
    if (msg==WM_SIZE) { self->pair->Resize(); self->LayoutButton(); }
    if (msg==WM_DPICHANGED_AFTERPARENT) self->LayoutButton();
    if (msg==WM_TIMER && w==kDanmaku) { self->Tick(); return 0; }
    if (msg==WM_TIMER && w==kPrepare) {
      if (!self->prepared) return 0;
      try {
        // Continue checking the grant while paused or playing buffered data.
        if (self->prepared() && !self->resolving) self->BeginResolve();
      } catch (...) {
        KillTimer(hwnd,kPrepare);
        self->prepared={};
        try { auto callback=self->notify; callback("error"); } catch (...) {}
      }
      return 0;
    }
    if (self->qualityButton && ((msg==WM_KEYDOWN && w=='Q' && !(l&(1L<<30))) ||
        msg==WM_CONTEXTMENU || (msg==WM_COMMAND && reinterpret_cast<HWND>(l)==self->qualityButton &&
         HIWORD(w)==BN_CLICKED))) {
      try { self->ShowQuality(); } catch (...) {}
      return 0;
    }
    if (msg==kWindowEnded) {
      // The view can replace this player to fetch the next live window.
      // Never shut down MFPlay inside its own media-ended callback.
      try { auto callback=self->notify; callback("ended"); } catch (...) {}
      return 0;
    }
    if (msg==kPlaybackError || (msg==WM_TIMER && w==kQualityTimeout)) {
      if (msg==WM_TIMER && (!self->deadline || GetTickCount64()<self->deadline)) return 0;
      try {
        auto callback=self->notify;
        callback(msg==WM_TIMER ? "qualitytimeout" : "error");
      } catch (...) {}
      return 0;
    }
    if (msg==WM_LBUTTONDOWN) SetFocus(hwnd);
    if (msg==WM_KEYDOWN || msg==WM_LBUTTONUP) {
      auto key=msg==WM_LBUTTONUP ? static_cast<WPARAM>(VK_SPACE) : w;
      try {
        if (key==VK_SPACE || key=='M' || key=='F' || key==VK_ESCAPE) {
          if (msg==WM_KEYDOWN && (l&(1L<<30))) return 0;
          if (key==VK_SPACE) {
            MFP_MEDIAPLAYER_STATE state{};
            Check(self->player->GetState(&state));
            if (state==MFP_MEDIAPLAYER_STATE_PLAYING) self->owner->Pause();
            else self->owner->Play();
          } else if (key=='M') {
            BOOL muted=FALSE;
            Check(self->player->GetMute(&muted));
            self->owner->Mute(!muted);
          } else if (self->keepParent && (key=='F' || IsZoomed(self->parent))) {
            ShowWindow(self->parent,IsZoomed(self->parent) ? SW_RESTORE : SW_MAXIMIZE);
          } else if (key=='F' || self->full) self->owner->Fullscreen(!self->full);
          else PostMessageW(self->parent,WM_KEYDOWN,VK_ESCAPE,l);
          return 0;
        }
        if (key==VK_LEFT || key==VK_RIGHT) {
          auto at=self->owner->Position()+(key==VK_LEFT ? -5000 : 5000);
          self->owner->Seek(std::max<int64_t>(0,at));
          return 0;
        }
      } catch (...) { return 0; }
    }
    if (msg==WM_TIMER && w==kTracksReady) {
      if (!self->firstFrame && !self->pair->seeking && self->pair->HasFrame()) {
        self->firstFrame=true;
        SetTimer(hwnd,kTracksReady,330,nullptr);
        try { auto callback=self->notify; callback("firstframe"); } catch (...) {}
      } else if (self->firstFrame) {
        try { auto callback=self->notify; callback("timeupdate"); } catch (...) {}
      }
      return 0;
    }
    if (msg!=kTracksReady) return DefSubclassProc(hwnd,msg,w,l);
    auto tracks=self->pair;
    try {
      {
        std::lock_guard<std::mutex> guard(tracks->mutex);
        if (tracks->delivered || (!tracks->failed && !tracks->Complete())) return 0;
        tracks->delivered=true;
        Require(!tracks->failed);
      }
      IMFMediaSource* source=tracks->parts[0].Get();
      if (tracks->split) {
        ComPtr<IMFCollection> sources;
        Check(MFCreateCollection(&sources));
        for (auto& part : tracks->parts) Check(sources->AddElement(part.Get()));
        Check(MFCreateAggregateSource(sources.Get(),&tracks->aggregate));
        source=tracks->aggregate.Get();
      }
      // Resolve already opened each byte stream asynchronously. Wrap the
      // resolved source directly. Wine 9 writes to the item output even in
      // async mode, where MFPlay normally accepts a null output pointer.
      ComPtr<IMFPMediaItem> item;
      Check(self->player->CreateMediaItemFromObject(source,TRUE,0,&item));
      Require(tracks->Bind(item.Get()),"video_error");
      Check(self->player->SetMediaItem(item.Get()));
    } catch (...) {
      try { auto callback=self->notify; callback("error"); } catch (...) {}
    }
    return 0;
  }
  std::shared_ptr<std::atomic<bool>> alive = std::make_shared<std::atomic<bool>>(true);
  HWND parent = nullptr, video = nullptr;
  RECT bounds{};
  bool full=false;
  ~Impl() {
    *alive=false;
    prepared={};
    Schedule(false);
    overlay.Clear();
    if (pair) {
      std::lock_guard<std::mutex> guard(pair->mutex);
      pair->window=nullptr;
      KillTimer(video,kTracksReady);
      KillTimer(video,kQualityTimeout);
      KillTimer(video,kPrepare);
      RemoveWindowSubclass(video,Ready,1);
    }
    if (player) player->Shutdown();
    pair.reset();
    if (audio) audio->Close();
    if (bytes) bytes->Close();
    if (video && IsWindow(video)) DestroyWindow(video);
  }
};

Player::Player(HWND parent, const RECT& bounds, Fetch fetch, Event notify, Fetch audio, bool keepParent,
               std::function<bool()> prepared,std::function<PreparedTracks()> tracks)
    : impl_(std::make_unique<Impl>()) {
  Require(IsWindow(parent) && bool(notify) && bool(fetch));
  impl_->owner=this;
  impl_->keepParent=keepParent;
  impl_->parent=parent;
  impl_->bounds=bounds;
  impl_->video=CreateWindowExW(0,L"STATIC",nullptr,WS_CHILD|WS_VISIBLE|WS_CLIPSIBLINGS|SS_BLACKRECT|SS_NOTIFY,
                            bounds.left,bounds.top,bounds.right-bounds.left,bounds.bottom-bounds.top,
                            parent,nullptr,GetModuleHandleW(nullptr),nullptr);
  Require(impl_->video!=nullptr,"video_error");
  ComPtr<Events> events;
  impl_->notify=notify;
  impl_->pair=std::make_shared<Pair>();
  impl_->pair->window=impl_->video;
  impl_->tracksReady=std::move(tracks);
  impl_->pair->offline=keepParent;
  Check(MFCreateVideoRendererActivate(impl_->video,&impl_->pair->renderer));
  // A failed replacement can release this player. Leave the MFPlay callback
  // before rolling back so Shutdown never runs inside its own error callback.
  events.Attach(new Events(impl_->alive,[window=impl_->video,notify=std::move(notify),defer=bool(impl_->tracksReady)](const char* name){
    if (!std::strcmp(name,"error")) PostMessageW(window,kPlaybackError,0,0);
    else if (defer && !std::strcmp(name,"ended")) PostMessageW(window,kWindowEnded,0,0);
    else notify(name);
  },impl_->pair));
  Check(MFPCreateMediaPlayer(nullptr,FALSE,MFP_OPTION_NONE,events.Get(),impl_->video,&impl_->player));
  impl_->input=std::move(fetch);
  impl_->soundInput=std::move(audio);
  Require(SetWindowSubclass(impl_->video,Impl::Ready,1,reinterpret_cast<DWORD_PTR>(impl_.get()))!=FALSE);
  if (prepared) {
    impl_->prepared=std::move(prepared);
    Require(SetTimer(impl_->video,kPrepare,125,nullptr)!=0,"video_error");
  } else impl_->BeginResolve();
}
Player::~Player()=default;
void Player::SetBounds(const RECT& b) {
  impl_->bounds=b;
  if (impl_->full) return;
  Require(MoveWindow(impl_->video,b.left,b.top,b.right-b.left,b.bottom-b.top,TRUE),"video_error");
  impl_->player->UpdateVideo();
}
void Player::Play() { Check(impl_->player->Play()); }
void Player::Pause() {
  Check(impl_->player->Pause());
  impl_->notify("pausing");
}
void Player::Speed(float rate) {
  Require(rate>=0.25f && rate<=4.0f);
  Check(impl_->player->SetRate(rate));
}
void Player::Volume(float level) {
  Require(level>=0 && level<=1);
  Check(impl_->player->SetVolume(level));
}
void Player::Stop() { Check(impl_->player->Stop()); }
void Player::Mute(bool mute) { Check(impl_->player->SetMute(mute)); }
bool Player::Fullscreen() const { return impl_->full; }
bool Player::Playing() const {
  MFP_MEDIAPLAYER_STATE state{};
  Check(impl_->player->GetState(&state));
  return state==MFP_MEDIAPLAYER_STATE_PLAYING;
}
bool Player::Muted() const {
  BOOL muted=FALSE;
  Check(impl_->player->GetMute(&muted));
  return muted!=FALSE;
}
void Player::PostError() { PostMessageW(impl_->video,kPlaybackError,0,0); }
void Player::SetDanmaku(const Danmaku::Batch& items) {
  auto& clock=impl_->overlay.clock;
  clock.Set(items);
  if (clock.Empty()) impl_->overlay.Clear();
  impl_->Schedule(clock.Moving() && !impl_->pair->seeking);
}
void Player::DanmakuEvent(const char* event) {
  auto& clock=impl_->overlay.clock;
  clock.Event(event);
  if (clock.Lines().empty()) impl_->overlay.Clear();
  impl_->Schedule(clock.Moving() && !impl_->pair->seeking);
}
void Player::QualityDeadline(bool enable) {
  KillTimer(impl_->video,kQualityTimeout);
  impl_->deadline=enable ? GetTickCount64()+15000 : 0;
  if (enable) Require(SetTimer(impl_->video,kQualityTimeout,15000,nullptr)!=0,"video_error");
}
void Player::SetQualityMenu(const QualityMenu& menu,std::function<void(std::string)> select) {
  impl_->quality=menu;
  impl_->select=std::move(select);
  auto& button=impl_->qualityButton;
  if (menu.options.size()<2) {
    if (button) ShowWindow(button,SW_HIDE);
    return;
  }
  if (!button) {
    const auto window=impl_->video;
    SetWindowLongPtrW(window,GWL_STYLE,GetWindowLongPtrW(window,GWL_STYLE)|WS_CLIPCHILDREN);
    button=CreateWindowExW(0,L"BUTTON",nullptr,WS_CHILD|BS_PUSHBUTTON,0,0,0,0,
                           window,nullptr,GetModuleHandleW(nullptr),nullptr);
    Require(button!=nullptr,"video_error");
  }
  for (const auto& entry:menu.options)
    if (entry.first==menu.current) SetWindowTextW(button,(L"清晰度 · "+MenuText(entry.second)+L"  ▾").c_str());
  impl_->LayoutButton();
  ShowWindow(button,SW_SHOWNOACTIVATE);
}
void Player::Seek(int64_t ms) {
  Require(ms>=0 && ms<=std::numeric_limits<int64_t>::max()/10000);
  PROPVARIANT t{};
  t.vt=VT_I8;
  t.hVal.QuadPart=ms*10000;
  Check(impl_->player->SetPosition(GUID_NULL,&t));
  impl_->pair->seeking=true;
  impl_->notify("seeking");
}
int64_t Player::Duration() const {
  PROPVARIANT t{};
  Check(impl_->player->GetDuration(GUID_NULL,&t));
  int64_t result=Milliseconds(t);
  Require(result>0,"video_error");
  return result;
}
int64_t Player::Position() const {
  PROPVARIANT t{};
  Check(impl_->player->GetPosition(GUID_NULL,&t));
  return Milliseconds(t);
}
void Player::Fullscreen(bool enabled) {
  if (impl_->full==enabled) return;
  SetFocus(impl_->video);
  auto window=impl_->video;
  auto style=GetWindowLongPtrW(window,GWL_STYLE);
  if (enabled) {
    MONITORINFO monitor{};
    monitor.cbSize=sizeof(monitor);
    Require(GetMonitorInfoW(MonitorFromWindow(window,MONITOR_DEFAULTTONEAREST),&monitor),"video_error");
    auto rect=monitor.rcMonitor;
    SetParent(window,nullptr);
    SetWindowLongPtrW(window,GWL_STYLE,(style&~WS_CHILD)|WS_POPUP);
    SetWindowPos(window,HWND_TOP,rect.left,rect.top,rect.right-rect.left,rect.bottom-rect.top,
                 SWP_FRAMECHANGED|SWP_SHOWWINDOW);
    impl_->full=true;
    impl_->player->UpdateVideo();
  } else {
    SetWindowLongPtrW(window,GWL_STYLE,(style&~WS_POPUP)|WS_CHILD);
    SetParent(window,impl_->parent);
    impl_->full=false;
    SetBounds(impl_->bounds);
  }
  impl_->LayoutButton();
}
}  // namespace phub::media
