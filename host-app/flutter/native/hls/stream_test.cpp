#ifdef NDEBUG
#undef NDEBUG
#endif
#include "stream.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <iterator>
using namespace phub::hls;

template<class F> void reject(F fn) {
  try { fn(); } catch (const std::exception&) { return; }
  assert(false);
}
int main(int argc,char** argv) {
  assert(argc==3);
  std::string base="https://media.example.org/video/master.m3u8?sig=abc";
  std::string master="#EXTM3U\r\n#EXT-X-STREAM-INF:BANDWIDTH=400000,CODECS=\"avc1.42,mp4a.40\",RESOLUTION=640x360\r\nlow/index.m3u8\r\n"
    "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\n/hi/index.m3u8?v=2\n"
    "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=1280x720\nother.m3u8\n";
  assert(Manifest("https://media.example.org/MASTER.M3U8?token=x"));
  assert(!Manifest("https://media.example.org/v.mp4?path=bad.m3u8"));
  assert(Resolve(base,"../audio/v.m3u8?x=123")=="https://media.example.org/audio/v.m3u8?x=123");
  auto variants=Variants(base,master);
  assert(variants.size()==2 && variants.begin()->first==720);
  assert(variants.at(360).url=="https://media.example.org/video/low/index.m3u8");
  assert(variants.at(720).url=="https://media.example.org/hi/index.m3u8?v=2");
  assert(Choose(variants,"auto",600000)==360 && Choose(variants,"auto",2000000)==720);
  assert(Choose(variants,"720",1)==720);
  Adaptation automatic;
  automatic.Observe(variants,720,400000);
  assert(!automatic.Take());
  automatic.Observe(variants,720,450000);
  assert(Choose(variants,"auto",automatic.Take())==360);
  assert(!automatic.Take());
  automatic.Observe(variants,360,2000000);
  automatic.Observe(variants,360,350000);
  assert(!automatic.Take());
  for (int i=0;i<3;++i) automatic.Observe(variants,360,2000000);
  assert(Choose(variants,"auto",automatic.Take())==720);
  reject([&]{Choose(variants,"1080",0);});
  reject([&]{Variants(base,"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=12,RESOLUTION=1x2\nfile:///secret\n");});
  reject([&]{Variants(base,"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=12,RESOLUTION=1x2\n//other.example.com/index\n");});
  reject([&]{Playlist(base,"#EXTM3U\n#EXTINF:4,\n1.ts\n");});
  for (auto key:{"METHOD=SAMPLE-AES,URI=\"k\"","METHOD=AES-128,KEYFORMAT=\"other\",URI=\"k\"",
                 "METHOD=AES-128,URI=\"//outside.example.net/x\"","METHOD=AES-128,IV=0xz,URI=\"k\""}) {
    reject([&]{Playlist(base,std::string("#EXTM3U\n#EXT-X-KEY:")+key+"\n#EXTINF:4,\n1.ts\n#EXT-X-ENDLIST");});
  }
  auto live=Playlist(base,"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:257\n"
     "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:4,\na.ts\n"
     "#EXT-X-KEY:METHOD=AES-128,URI=\"key2\",IV=0xF\n#EXTINF:4,\nb.ts\n"
     "#EXT-X-KEY:METHOD=NONE\n#EXTINF:4,\nc.ts\n");
  assert(!live.ended && live.sequence==257 && live.target==4);
  assert(live.segments[0].iv[14]==1 && live.segments[0].iv[15]==1);
  assert(live.segments[1].iv[15]==15 && live.segments[1].key=="https://media.example.org/video/key2");
  assert(live.segments[2].key.empty());
  auto packed=Playlist(base,"#EXTM3U\n#EXT-X-MAP:URI=\"p\",BYTERANGE=\"100@0\"\n"
    "#EXTINF:2,\n#EXT-X-BYTERANGE:600@100\np\n#EXTINF:2,\n#EXT-X-BYTERANGE:300\np\n#EXT-X-ENDLIST");
  assert(packed.maps.front().length==100 && packed.segments[1].offset==700 && packed.segments[1].length==300);
  reject([&]{Playlist(base,"#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:4\np\n#EXT-X-ENDLIST");});
  auto groups=Variants(base,"#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",URI=\"en\"\n"
    "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"中文\",DEFAULT=YES,URI=\"zh\"\n"
    "#EXT-X-STREAM-INF:BANDWIDTH=12345,AUDIO=\"a\",RESOLUTION=640x360\nvideo\n");
  assert(groups.at(360).audio=="https://media.example.org/video/zh");
  auto unlabelled=Variants(base,"#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio\"\n"
    "#EXT-X-STREAM-INF:BANDWIDTH=12345,AUDIO=\"a\"\nvideo\n");
  assert(unlabelled.size()==1 && unlabelled.at(0).audio==Resolve(base,"audio"));
  // The audio boundary is 16 ms short of the video edge distance.
  // Starting a whole segment earlier would be audible after every refresh.
  Window sound;
  sound.media=Playlist(base,"#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:87\n"
    "#EXTINF:2.016,\na.aac\n#EXTINF:1.984,\nb.aac\n");
  sound.Select({"",0,2000},true);
  assert(sound.media.sequence==88 && sound.duration==1984);
  Window expired;
  expired.url=base;
  expired.media=live;
  expired.Select({base,200,0,0,true});
  assert(expired.media.sequence==257 && expired.Next().sequence==260);
  reject([&] { ReadPart(live.segments.front(),16,[&](const auto& url,size_t,int64_t) {
    return std::string(url==live.segments.front().key ? 15 : 16,'x');
  }); });
  reject([&] { ReadPart(packed.segments.front(),600,[](const auto&,size_t,int64_t){return std::string(599,'x');}); });
  std::vector<std::string> formats={"fmp4"};
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
  // Independent OpenSSL fixture, 16-byte key 00..0f, sequence 257.
  const unsigned char encrypted[]={
    0x4f,0x7a,0xf9,0xca,0xa6,0xc3,0x01,0x1e,0x6c,0xe8,0x84,0xeb,0x3e,0x67,0x95,0xd4,
    0x7a,0x8d,0xd3,0x4f,0x5b,0xcd,0xdf,0xfa,0x97,0x71,0xb4,0x8f,0x1c,0xb1,0x74,0xef
  };
  int calls=0;
  auto decrypt=[&](const std::string& url,size_t max,int64_t offset) {
    assert(offset==-1);
    if (!calls++) {
      assert(url==Resolve(base,"a.ts") && max==32);
      return std::string(reinterpret_cast<const char*>(encrypted),sizeof(encrypted));
    }
    assert(url==Resolve(base,"key") && max==16);
    std::string key;
    for (char byte=0;byte<16;++byte) key+=byte;
    return key;
  };
  assert(ReadPart(live.segments.front(),32,decrypt)=="HLS fixture bytes" && calls==2);
  formats.emplace_back("mpegts");
#endif
  for (const auto& ext:formats) {
    int reads=0;
    auto read=[&](const std::string& url,size_t max,int64_t offset) {
      assert(offset==-1);
      if (url==base) return master;
      auto name=url.substr(url.rfind('/')+1);
      if (name=="index.m3u8?v=2") name=ext+".m3u8";
      else ++reads;
      std::ifstream file(std::string(argv[1])+"/"+name,std::ios::binary);
      std::string data{std::istreambuf_iterator<char>(file),{}};
      assert(!data.empty() && data.size()<=max);
      return data;
    };
    if (ext=="fmp4") {
      const std::string prefix="#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"init.mp4\"\n";
      std::string manifest=prefix+"#EXTINF:2,\nfmp40.m4s\n";
      auto update=[&](const std::string& url,size_t max,int64_t offset) {
        return url==base ? manifest : read(url,max,offset);
      };
      Stream first(update);
      first.Open(base,"auto");
      auto next=first.Next();
      assert(next.follow && next.sequence==1);
      assert(first.Position(654).behind==1346);
      manifest=prefix+"#EXT-X-MEDIA-SEQUENCE:1\n#EXTINF:2,\nfmp41.m4s\n";
      Stream second(update);
      second.Open(base,"auto",0,next);
      assert(second.Next().sequence==2);
      manifest+="#EXT-X-ENDLIST\n";
      Stream end(update);
      end.Open(base,"auto",0,second.Next());
      assert(end.Finished() && !end.Size());
      manifest=prefix+"#EXTINF:2,\nfmp40.m4s\n#EXT-X-DISCONTINUITY\n#EXTINF:2,\nfmp41.m4s\n#EXT-X-ENDLIST\n";
      Stream before(update),after(update);
      before.Open(base,"auto");
      after.Open(base,"auto",0,before.Next());
      assert(before.Next().sequence==1 && after.Size() && after.Next().url.empty());
    }
    if (ext=="mpegts") {
      std::string firstAudio;
      auto mixed=[&](const std::string& url,size_t max,int64_t offset) -> std::string {
        if (url==base) return "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"g\",URI=\"sound\"\n"
          "#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360,AUDIO=\"g\"\nsmall\n"
          "#EXT-X-STREAM-INF:BANDWIDTH=1600000,RESOLUTION=1280x720,AUDIO=\"g\"\nlarge\n";
        if (url==Resolve(base,"sound")) return "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:87\n"
          "#EXTINF:2.016,\nmpegts0.ts\n#EXTINF:1.984,\nmpegts1.ts\n";
        if (url==Resolve(base,"small") || url==Resolve(base,"large"))
          return std::string("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:")+
             (url==Resolve(base,"small") ? "40" : "100")+"\n#EXTINF:2,\nmpegts0.ts\n#EXTINF:2,\nmpegts1.ts\n";
        if (firstAudio.empty()) firstAudio=url;
        return read(url,max,offset);
      };
      Stream low(mixed),high(mixed);
      low.Open(base,"360");
      firstAudio.clear();
      high.Open(base,"720",0,low.Position(2500));
      assert(high.Next().sequence==102 && high.Resume()==500 && high.Audio());
      assert(firstAudio==Resolve(base,"mpegts1.ts") && high.Audio()->Next().sequence==89);
      assert(high.Audio()->Read(0,12).substr(4,4)=="ftyp");
    }
    Stream fallback([&](const std::string& url,size_t max,int64_t offset) {
      assert(offset==-1);
      if (url==variants.at(360).url) throw std::runtime_error("unavailable");
      return read(url,max,offset);
    });
    fallback.Open(base,"auto");
    assert(fallback.Size()>0);
    Stream single(read);
    single.Open(variants.at(720).url,"auto");
    assert(single.Heights().empty());
    reads=0;
    Stream stream(read);
    stream.Open(base,"720");
    assert(stream.Heights()==std::vector<int>({720,360}));
    int initial=reads;
    assert(initial<=2);
    assert(stream.Read(0,12).substr(4,4)=="ftyp");
    std::ofstream output(std::string(argv[2])+"/"+ext+"-hls.mp4",std::ios::binary);
    for (uint64_t pos=0;pos<stream.Size();) {
      auto data=stream.Read(pos,65536);
      assert(!data.empty());
      output<<data;
      pos+=data.size();
    }
    assert(output.good() && reads==initial+1);
    reject([&]{stream.Read(stream.Size(),1);});
    // Backward seek from the second segment must fetch the first again.
    assert(stream.Read(stream.Size()-1,1).size()==1);
    stream.Read(stream.Size()/4,1);
    assert(reads==initial+2);
    assert(stream.Read(0,12).substr(4,4)=="ftyp");
  }
  std::cout<<"HLS selection, live refresh, audio alignment, policy and seeks passed\n";
}
