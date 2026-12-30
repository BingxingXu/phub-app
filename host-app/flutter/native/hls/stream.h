#pragma once
#include "transport.h"
#include "segments.h"
#include <memory>
#include <chrono>
#include <atomic>

namespace phub::hls {
inline uint32_t U32(const std::string& data,size_t pos) {
  uint32_t value=0;
  for (size_t j=0;j<4;++j) value=(value<<8)|uint8_t(data.at(pos+j));
  return value;
}
inline std::string Word(uint32_t value) {
  return {char(value>>24),char(value>>16),char(value>>8),char(value)};
}
struct Box {
  size_t start,end;
  std::string type;
};
inline std::vector<Box> Boxes(const std::string& data,size_t begin,size_t end) {
  std::vector<Box> boxes;
  while (begin<end) {
    Check(end-begin>=8 && boxes.size()<2048);
    auto size=U32(data,begin);
    Check(size>=8 && size<=end-begin);
    boxes.push_back({begin,begin+size,data.substr(begin+4,4)});
    begin+=size;
  }
  return boxes;
}
// Only the stream worker samples throughput. The UI thread consumes a
// recommendation on its next playback tick. Require repeated measurements
// before replacing an item, with an extra sample before moving up.
class Adaptation {
  int pending_=0, samples_=0;
  std::atomic<uint64_t> estimate_{0};
 public:
  void Observe(const Ladder& variants,int height,uint64_t bps) {
    int next=Choose(variants,"auto",bps);
    if (next!=pending_) { pending_=next; samples_=0; estimate_=0; }
    if (next!=height && ++samples_>=(next>height ? 3 : 2)) {
      estimate_=bps;
      samples_=0;
    }
  }
  uint64_t Take() { return estimate_.exchange(0); }
};

// Expose an immutable seekable fragmented MP4 to both native byte readers.
// Each index entry reserves its own extent, so a seek needs no preceding
// downloads. Trailing ISO 'free' space is generated locally, never fetched.
class Stream {
 public:
  explicit Stream(Fetch fetch,std::function<void()> check={}):
      fetch_(std::move(fetch)),check_(std::move(check)) {}
  void Open(const std::string& url,const std::string& id,uint64_t estimate=0,const Cursor& cursor={}) {
    Check(offsets_.empty());
    auto master=Get(url,1<<20);
    auto ladder=Variants(url,master);
    int height=Choose(ladder,id,estimate);
    if (cursor.follow && id=="auto") {
      for (const auto& entry:ladder) if (entry.second.url==cursor.url) height=entry.first;
    }
    auto select=[&](int h) {
      auto variant=ladder.empty() ? Variant{url,0,{}} : ladder.at(h);
      Prepare(variant,ladder.empty() ? master : Get(variant.url,1<<20),cursor);
    };
    bool probe=cursor.url.empty() && !estimate && id=="auto" && ladder.size()>1;
    try { select(height); }
    catch (...) {
      // A broken lowest variant must not prevent automatic startup. Keep the
      // retry bounded and never silently substitute a manually chosen height.
      if (cursor.follow || id!="auto" || ladder.size()<2) throw;
      height=height==ladder.rbegin()->first ? std::next(ladder.rbegin())->first : ladder.rbegin()->first;
      select(height);
      probe=false;
    }
    if (probe) {
      auto best=Choose(ladder,id,bps_);
      if (best!=height) {
        try { select(best); height=best; }
        catch (...) { select(height); }
      }
    }
    if (ladder.size()>1) {
      for (auto& option:ladder) heights_.push_back(option.first);
      if (id=="auto") { ladder_=std::move(ladder); height_=height; }
    }
  }
  const std::vector<int>& Heights() const { return heights_; }
  uint64_t TakeEstimate() { return adaptation_.Take(); }
  uint64_t Size() const { return offsets_.empty() ? 0 : offsets_.back(); }
  Stream* Audio() const { return audio_.get(); }
  bool Finished() const { return window_.finished; }
  Cursor Next() const { return window_.Next(); }
  Cursor Position(uint64_t ms) const {
    return rolling_ ? window_.Position(ms) : Cursor{};
  }
  uint64_t Resume() const { return window_.resume; }
  std::string Read(uint64_t pos,size_t count) {
    if (pos<init_.size()) return init_.substr(size_t(pos),count);
    Check(pos<Size());
    auto n=size_t(std::upper_bound(offsets_.begin(),offsets_.end(),pos)-offsets_.begin()-1);
    if (n!=loaded_) Load(n);
    size_t local=size_t(pos-offsets_[n]), span=size_t(offsets_[n+1]-offsets_[n]);
    Check(chunk_.size()+8<=span);
    if (local<chunk_.size()) return chunk_.substr(local,count);
    auto header=Word(uint32_t(span-chunk_.size()))+"free";
    if (local<chunk_.size()+8) return header.substr(local-chunk_.size(),count);
    return std::string(std::min(count,span-local),0);
  }
 private:
  void Prepare(const Variant& variant,std::string text,const Cursor& cursor) {
    window_={};
    window_.url=variant.url;
    audio_.reset();
    origins_.clear();
    offsets_.clear();
    starts_.clear();
    for (int tries=0;;++tries) {
      window_.media=Playlist(variant.url,text);
      const auto& list=window_.media;
      if (!cursor.follow || cursor.url!=variant.url || list.ended ||
          cursor.sequence<list.sequence+list.segments.size()) break;
      // A stale CDN response must not replay the preceding window or signal EOS.
      Check(tries<12);
      for (int i=0;i<list.target*5;++i) {
        if (check_) check_();
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
      }
      text=Get(variant.url,1<<20);
    }
    window_.Select(cursor,audioOnly_);
    rolling_=window_.more || !cursor.url.empty();
    if (Finished()) return;
    const auto& map=window_.media.maps.at(window_.media.segments.front().period);
    transport_=map.url.empty();
    init_=transport_ ? "" : ReadPart(map,1<<20,fetch_);
    if (!variant.audio.empty()) {
      audio_=std::make_unique<Stream>(fetch_,check_);
      audio_->audioOnly_=true;
      Cursor start;
      if (rolling_) start.behind=window_.behind;
      audio_->Prepare({variant.audio,0,{}},Get(variant.audio,1<<20),start);
    }
    Load(0);
    uint64_t rate=uint64_t(chunk_.size())*1000/window_.media.segments.front().ms;
    rate=std::max(rate,uint64_t(variant.bandwidth)/8);
    auto count=uint32_t(window_.media.segments.size());
    std::string index=Word(32+12*count)+"sidx"+Word(0)+Word(trackId_)+Word(1000)+Word(0)+Word(0)+Word(count);
    offsets_.push_back(init_.size()+32+12*count);
    uint64_t start=0;
    for (auto& seg:window_.media.segments) {
      starts_.push_back(start);
      start+=seg.ms;
      auto size=std::min<uint64_t>(32<<20,65536+rate*seg.ms*3/1000);
      Check(size>=chunk_.size()+8 || offsets_.size()!=1);
      index+=Word(uint32_t(size))+Word(seg.ms)+Word(0x90000000);
      offsets_.push_back(offsets_.back()+size);
    }
    init_+=index;
  }
  std::string Get(const std::string& url,size_t limit) {
    auto value=fetch_(url,limit,-1);
    Check(!value.empty() && value.size()<=limit);
    return value;
  }
  void Load(size_t n) {
    auto start=std::chrono::steady_clock::now();
    auto segment=ReadPart(window_.media.segments.at(n),24<<20,fetch_);
    auto elapsed=std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now()-start).count();
    bps_=segment.size()*8000/std::max<int64_t>(1,elapsed);
    bool ts=transport_;
    if (ts) {
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
      segment=Transport().Fragment(segment,audioOnly_,bool(audio_));
#else
      Check(false);
#endif
    }
    std::string fragment;
    bool moof=false,mdat=false;
    for (auto& box:Boxes(segment,0,segment.size())) {
      if (ts && box.type=="moov") {
        auto init=segment.substr(0,box.end);
        if (offsets_.empty()) init_=std::move(init);
        else {
          // Track layout and codec parameters must stay constant within a
          // rendition. Ignore metadata such as the per-segment bitrate.
          for (auto type:{"avcC","esds"}) {
            auto a=init.find(type), b=init_.find(type);
            Check((a==init.npos)==(b==init_.npos));
            if (a==init.npos) continue;
            Check(a>=4 && b>=4 && U32(init,a-4)==U32(init_,b-4));
            if (type[0]=='a') Check(init.compare(a-4,U32(init,a-4),init_,b-4,U32(init_,b-4))==0);
          }
        }
      }
      if (box.type=="moof") moof=true;
      if (box.type=="mdat") mdat=true;
      if (moof) fragment.append(segment,box.start,box.end-box.start);
    }
    Check(moof && mdat);
    if (offsets_.empty()) Inspect();
    if (ts || rolling_ || audioOnly_) Rebase(fragment,n);
    chunk_=std::move(fragment);
    if (height_ && n==loaded_+1) adaptation_.Observe(ladder_,height_,bps_);
    loaded_=n;
  }
  void Inspect() {
    scales_.clear();
    trackId_=0;
    for (auto& box:Boxes(init_,0,init_.size())) if (box.type=="moov") {
      for (auto& track:Boxes(init_,box.start+8,box.end)) if (track.type=="trak") {
        uint32_t id=0,scale=0;
        bool selected=false;
        for (auto& part:Boxes(init_,track.start+8,track.end)) {
          if (part.type=="tkhd") id=U32(init_,part.start+(init_.at(part.start+8) ? 28 : 20));
          if (part.type=="mdia") for (auto& child:Boxes(init_,part.start+8,part.end)) {
            if (child.type=="mdhd") scale=U32(init_,child.start+(init_.at(child.start+8) ? 28 : 20));
            if (child.type=="hdlr") selected=init_.substr(child.start+16,4)==(audioOnly_ ? "soun" : "vide");
          }
        }
        Check(id && scale);
        scales_[id]=scale;
        if (selected) trackId_=id;
      }
    }
    Check(trackId_ && init_.substr(4,4)=="ftyp");
  }
  void Rebase(std::string& fragment,size_t n) {
    uint64_t ms=n ? starts_.at(n) : 0;
    for (auto& box:Boxes(fragment,0,fragment.size())) if (box.type=="moof")
      for (auto& part:Boxes(fragment,box.start+8,box.end)) {
        if (part.type=="mfhd") fragment.replace(part.start+12,4,Word(uint32_t(n+1)));
        if (part.type!="traf") continue;
        uint32_t scale=0,id=0;
        for (auto& child:Boxes(fragment,part.start+8,part.end)) {
          if (child.type=="tfhd") {
            id=U32(fragment,child.start+12);
            scale=scales_.at(id);
          }
          if (child.type=="tfdt") {
            auto version=uint8_t(fragment.at(child.start+8));
            size_t p=child.start+12;
            Check(scale && version<=1 && child.end>=p+(version ? 8 : 4));
            uint64_t t=ms*scale/1000;
            if (!transport_) {
              uint64_t original=U32(fragment,p);
              if (version) original=(original<<32)|U32(fragment,p+4);
              auto origin=origins_.emplace(id,original).first->second;
              Check(original>=origin);
              t=original-origin;
            }
            if (version) fragment.replace(p,8,Word(uint32_t(t>>32))+Word(uint32_t(t)));
            else { Check(t<=UINT32_MAX); fragment.replace(p,4,Word(uint32_t(t))); }
          }
        }
      }
  }
  Fetch fetch_;
  std::function<void()> check_;
  Ladder ladder_;
  Adaptation adaptation_;
  int height_=0;
  std::vector<int> heights_;
  Window window_;
  bool audioOnly_=false,transport_=false,rolling_=false;
  std::unique_ptr<Stream> audio_;
  std::map<uint32_t,uint64_t> origins_;
  std::vector<uint64_t> offsets_,starts_;
  std::map<uint32_t,uint32_t> scales_;
  uint32_t trackId_=0;
  uint64_t bps_=0;
  std::string init_,chunk_;
  size_t loaded_=0;
};
}  // namespace phub::hls
