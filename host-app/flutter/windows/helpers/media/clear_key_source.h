#pragma once
#include "bridge.h"
#include <algorithm>
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
#include "../../../../plugins/phub_media/native/clear_key.hpp"
#include <thread>
#endif

namespace phub::media {
// Never pass the key through a URL, request header, IPC, event or download.
struct PlaybackKeys {
  std::string kid,key;
  PlaybackKeys()=default;
  PlaybackKeys(const PlaybackKeys&)=delete;
  PlaybackKeys& operator=(const PlaybackKeys&)=delete;
  ~PlaybackKeys() {
    for (auto* text:{&kid,&key}) {
      volatile char* bytes=text->data();
      for (size_t i=0;i<text->size();++i) bytes[i]=0;
    }
  }
};
using KeysForPlayback=std::shared_ptr<const PlaybackKeys>;

class ClearKeyBinding {
  bool protected_=false;
  std::string url_;
  KeysForPlayback keys_;
 public:
  bool Protected() const { return protected_; }
  void Stop() { keys_.reset(); }
  KeysForPlayback Get() const {
    Require(!protected_ || keys_,"unavailable");
    return keys_;
  }
  // A null update means no key attributes, not permission to retry the
  // current protected URL as an ordinary downloadable MP4.
  bool Update(const std::string& src,bool bare,KeysForPlayback input) {
    if (!input && !protected_) return false;
    if (!input && !src.empty() && src!=url_) {
      protected_=false;
      url_.clear();
      Stop();
      return true;
    }
    protected_=true;
    if (bare && !input && src==url_) return false;
    if (bare && src==url_ && keys_ && input && keys_->kid==input->kid && keys_->key==input->key) return false;
    url_=src;
    Stop();
    Require(!src.empty() && bare && input);
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
    Require(phub_media::ClearKeyMovie::Valid(input->kid,input->key));
    keys_=std::move(input);
    return true;
#else
    throw Denied{"unavailable"};
#endif
  }
};

#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
// Only the native player holds the readiness callback. The worker never
// waits for the window thread and MF only gets a weak, read-only cursor.
class ClearKeySource {
  struct State {
    Guard current;
    phub_media::ClearKeyMovie movie;
    std::atomic<bool> live{true},ready{false};
    void Check() {
      Require(live,"closed");
      try { current(); }
      catch (...) { live=false; throw; }
    }
    void Prepare(Fetch fetch,const std::weak_ptr<const PlaybackKeys>& license) {
      uint64_t offset=0,total=0;
      do {
        Check();
        auto chunk=fetch(offset,1024*1024);
        Check();
        Require(chunk.total && chunk.total<=phub_media::ClearKeyMovie::kLimit &&
                (!total || total==chunk.total) && !chunk.bytes.empty() &&
                chunk.bytes.size()<=chunk.total-offset);
        total=chunk.total;
        Require(movie.Append(reinterpret_cast<const uint8_t*>(chunk.bytes.data()),chunk.bytes.size()));
        offset+=chunk.bytes.size();
      } while (offset<total);
      auto keys=license.lock();
      Require(keys && movie.Prepare(keys->kid,keys->key,[this]{ return live.load(); }));
      Check();
      ready=true;
    }
  };
  struct Lease {
    std::shared_ptr<State> state=std::make_shared<State>();
    KeysForPlayback keys;
    ~Lease() { state->live=false; }
  };
 public:
  static std::function<bool()> Start(Tracks& tracks,KeysForPlayback keys) {
    Require(keys && phub_media::ClearKeyMovie::Valid(keys->kid,keys->key) &&
            tracks.current && tracks.video && !tracks.audio);
    auto lease=std::make_shared<Lease>();
    auto state=lease->state;
    state->current=std::move(tracks.current);
    state->Check();
    lease->keys=std::move(keys);
    // Cancellation can discard keys even while WinHTTP is waiting for a response.
    std::thread([state,fetch=std::move(tracks.video),keys=std::weak_ptr<const PlaybackKeys>(lease->keys)]() mutable {
      try { state->Prepare(std::move(fetch),keys); }
      catch (...) { state->live=false; }
    }).detach();
    tracks.video=[weak=std::weak_ptr<State>(state)](uint64_t offset,uint32_t count) {
      auto source=weak.lock();
      Require(source && source->ready && count && count<=1024*1024,"closed");
      source->Check();
      const auto size=source->movie.Size();
      Require(offset<size);
      Range result{std::string(std::min<uint64_t>(count,size-offset),'\0'),size};
      Require(source->movie.Read(offset,reinterpret_cast<uint8_t*>(result.bytes.data()),
                                 result.bytes.size())==result.bytes.size());
      source->Check();
      return result;
    };
    return [lease] {
      lease->state->Check();
      return lease->state->ready.load();
    };
  }
};
#endif
}  // namespace phub::media
