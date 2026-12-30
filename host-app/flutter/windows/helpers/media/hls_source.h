#pragma once
#include "bridge.h"
#include "../../../native/hls/stream.h"
#include <thread>

namespace phub::media {
// MF may synchronously query the length when wrapping the IStream. Prepare
// the index on a worker first. The readiness guard stays live for buffered
// playback and expires when the native player is replaced or detached.
struct HLSSource {
  std::shared_ptr<hls::Stream> stream;
  std::function<bool()> ready;
  Fetch fetch;
  std::function<PreparedTracks()> tracks;

  static HLSSource Start(const std::shared_ptr<Bridge>& bridge,const std::string& root,
                         const std::string& mode,uint64_t estimate=0,hls::Cursor cursor={}) {
    bridge->CheckHLS(root);
    auto lease=std::make_shared<int>(0);
    auto check=[weak=std::weak_ptr<int>(lease),bridge,root] {
      Require(!weak.expired(),"closed");
      bridge->CheckHLS(root);
    };
    auto stream=std::make_shared<hls::Stream>([check,bridge,root](const auto& url,size_t limit,int64_t offset) {
      check();
      auto data=bridge->ReadHLS(root,url,limit,offset);
      check();
      return data;
    },check);
    auto status=std::make_shared<std::atomic<int>>(0);
    std::thread([stream,root,mode,status,estimate,cursor] {
      try { stream->Open(root,mode,estimate,cursor); *status=1; }
      catch (...) { *status=-1; }
    }).detach();
    auto read=[stream,check,status](bool audio) -> Fetch {
      return [stream,check,status,audio](uint64_t offset,uint32_t count) {
        check();
        Require(*status==1 && count && count<=1024*1024);
        auto track=audio ? stream->Audio() : stream.get();
        Require(track && track->Size());
        auto bytes=track->Read(offset,count);
        check();
        return Range{std::move(bytes),track->Size()};
      };
    };
    return {stream,[lease,check,status] {
      check();
      int result=status->load();
      Require(result>=0,"video_error");
      return result==1;
    },read(false),[stream,check,status,read] {
      check();
      Require(*status==1);
      return PreparedTracks{stream->Audio() ? read(true) : Fetch{},stream->Finished()};
    }};
  }
};
}  // namespace phub::media
