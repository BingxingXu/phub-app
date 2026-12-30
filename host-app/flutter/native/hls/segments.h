#pragma once
#include "playlist.h"
#include <functional>
#include <thread>
#include <chrono>
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
extern "C" {
#include <libavutil/aes.h>
#include <libavutil/mem.h>
}
#endif
namespace phub::hls {
using Fetch=std::function<std::string(const std::string&,size_t,int64_t)>;
struct Cursor {
  std::string url;
  uint64_t sequence=0,behind=0,offset=0;
  bool follow=false;
};

// A live playlist is a sliding interval, not a series of independent videos.
// Only compare sequence numbers within the same rendition. Use distance from
// the live edge for quality changes and external tracks with different MSNs.
struct Window {
  std::string url;
  Media media;
  uint64_t behind=0,resume=0,duration=0;
  bool more=false,finished=false;
  void Select(const Cursor& cursor,bool audio=false) {
    auto& rows=media.segments;
    size_t begin=0;
    if (!cursor.url.empty() && cursor.url==url) {
      if (cursor.sequence>=media.sequence+rows.size()) {
        Check(cursor.follow && media.ended && cursor.sequence==media.sequence+rows.size());
        finished=true;
        return;
      }
      if (cursor.sequence>=media.sequence) {
        begin=size_t(cursor.sequence-media.sequence);
        resume=std::min<uint64_t>(cursor.offset,rows[begin].ms-1);
      }
    } else if (cursor.behind || !media.ended) {
      uint64_t target=cursor.behind ? cursor.behind : uint64_t(media.target)*3000;
      uint64_t sum=0;
      begin=rows.size();
      while (begin && sum<target) sum+=rows[--begin].ms;
      // A switch keeps the same live-edge distance. For the initial load
      // start on a segment boundary and retain a few complete media segments.
      // AAC frames rarely end exactly on a video boundary. Pick the
      // nearest complete audio segment for the shared playback timeline.
      if (audio && cursor.behind && begin+1<rows.size() && sum>=target &&
          sum-target>rows[begin].ms/2) ++begin;
      if (!audio && cursor.behind && sum>target) resume=sum-target;
    }
    size_t end=begin;
    while (end<rows.size() && rows[end].period==rows[begin].period) duration+=rows[end++].ms;
    for (size_t i=begin;i<rows.size();++i) behind+=rows[i].ms;
    more=end<rows.size() || !media.ended;
    media.sequence+=begin;
    rows.resize(end);
    rows.erase(rows.begin(),rows.begin()+begin);
  }
  Cursor Next() const {
    if (!more) return {};
    return {url,media.sequence+media.segments.size(),behind-duration,0,true};
  }
  Cursor Position(uint64_t ms) const {
    if (finished || !duration) return {};
    ms=std::min(ms,duration-1);
    uint64_t within=ms;
    size_t i=0;
    while (within>=media.segments[i].ms) within-=media.segments[i++].ms;
    return {url,media.sequence+i,behind-ms,within,false};
  }
};

#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
inline void Erase(void* ptr,size_t length) {
  auto bytes=static_cast<volatile unsigned char*>(ptr);
  while (length--) *bytes++=0;
}
// Only the standard, explicitly referenced identity key is accepted. Never
// expose key data outside this read or persist it in a playback descriptor.
inline void Decrypt(std::string& bytes,const Part& part,const Fetch& read) {
  Check(!bytes.empty() && bytes.size()%16==0);
  struct Secret {
    std::string key;
    AVAES* aes=av_aes_alloc();
    ~Secret() {
      Erase(key.data(),key.size());
      if (aes) { Erase(aes,size_t(av_aes_size)); av_free(aes); }
    }
  } secret{read(part.key,16,-1)};
  Check(secret.key.size()==16 && secret.aes);
  Check(av_aes_init(secret.aes,reinterpret_cast<const uint8_t*>(secret.key.data()),128,1)==0);
  auto iv=part.iv;
  auto data=reinterpret_cast<uint8_t*>(bytes.data());
  av_aes_crypt(secret.aes,data,data,int(bytes.size()/16),iv.data(),1);
  auto padding=uint8_t(bytes.back());
  Check(padding>0 && padding<=16 && bytes.size()>padding);
  Check(std::all_of(bytes.end()-padding,bytes.end(),[padding](char c){ return uint8_t(c)==padding; }));
  bytes.resize(bytes.size()-padding);
}
#endif
inline std::string ReadPart(const Part& part,size_t limit,const Fetch& read) {
  Check(!part.url.empty() && part.length<=limit);
  auto bytes=read(part.url,part.length ? part.length : limit,part.length ? int64_t(part.offset) : -1);
  Check(!bytes.empty() && bytes.size()<=limit && (!part.length || bytes.size()==part.length));
  if (!part.key.empty()) {
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
    Decrypt(bytes,part,read);
#else
    Check(false);
#endif
  }
  return bytes;
}
}  // namespace phub::hls
