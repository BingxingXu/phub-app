#pragma once
#include <algorithm>
#include <cstdint>
#include <array>
#include <charconv>
#include <limits>
#include <cmath>
#include <iterator>
#include <map>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace phub::hls {
inline void Check(bool ok) {
  if (!ok) throw std::runtime_error("invalid HLS");
}
inline bool Manifest(std::string url) {
  url=url.substr(0,url.find('?'));
  for (auto& c:url) if (c>='A' && c<='Z') c+='a'-'A';
  return url.size()>=5 && url.compare(url.size()-5,5,".m3u8")==0;
}
// Resolve paths only. The platform checks its original grant again on every
// request. No independent networking, credential forwarding or URL redirects.
inline std::string Resolve(const std::string& base,const std::string& ref) {
  Check(!ref.empty() && ref.size()<=4096 && base.rfind("https://",0)==0);
  for (unsigned char c:ref) Check(c>32 && c<127 && c!='#' && c!='\\');
  auto origin=base.substr(0,base.find_first_of("/?",8));
  auto value=ref;
  if (value.rfind("//",0)==0) value="https:"+value;
  if (value.rfind("https://",0)==0) {
    Check(value.rfind(origin+"/",0)==0);
    value.erase(0,origin.size());
  }
  auto query=value.find('?');
  auto path=value.substr(0,query);
  Check(!path.empty() && path.find(':')==path.npos && path.rfind("//",0)!=0);
  if (path.front()!='/') {
    auto dir=base.substr(0,base.find('?')).substr(origin.size());
    path=dir.substr(0,dir.rfind('/')+1)+path;
  }
  std::string out,part;
  std::istringstream parts(path);
  while (std::getline(parts,part,'/')) {
    if (part.empty() || part==".") continue;
    if (part=="..") { Check(!out.empty()); out.resize(out.rfind('/')); }
    else out+="/"+part;
  }
  Check(!out.empty());
  return origin+out+(query==value.npos ? "" : value.substr(query));
}
inline std::vector<std::string> Lines(const std::string& text) {
  Check(text.size()<=1024*1024 && text.find('\0')==text.npos);
  std::istringstream input(text);
  std::vector<std::string> rows;
  std::string line;
  while (std::getline(input,line)) {
    if (!line.empty() && line.back()=='\r') line.pop_back();
    Check(line.size()<=8192 && rows.size()<32768);
    if (!line.empty()) rows.push_back(line);
  }
  Check(!rows.empty() && rows.front()=="#EXTM3U");
  return rows;
}
inline std::map<std::string,std::string> Attributes(const std::string& line) {
  std::map<std::string,std::string> attrs;
  size_t i=line.find(':')+1;
  while (i<line.size()) {
    auto eq=line.find('=',i);
    Check(eq!=line.npos && eq>i && eq+1<line.size());
    bool quoted=line[eq+1]=='"';
    size_t start=eq+(quoted ? 2 : 1);
    auto end=line.find(quoted ? '"' : ',',start);
    if (end==line.npos) { Check(!quoted); end=line.size(); }
    Check(attrs.emplace(line.substr(i,eq-i),line.substr(start,end-start)).second);
    i=end+(quoted ? 1 : 0);
    Check(i==line.size() || line[i]==',');
    ++i;
  }
  return attrs;
}
inline int Number(const std::string& text) {
  Check(!text.empty() && text.size()<=9 && text.find_first_not_of("0123456789")==text.npos);
  int n=std::stoi(text);
  Check(n>0);
  return n;
}
struct Variant { std::string url; int bandwidth; std::string audio; };
using Ladder=std::map<int,Variant,std::greater<int>>;
inline Ladder Variants(const std::string& base,const std::string& text) {
  auto lines=Lines(text);
  Ladder result;
  // Audio groups may appear after their referring variants. Prefer DEFAULT,
  // then AUTOSELECT, then declaration order. A missing URI means in-band.
  std::map<std::string,std::pair<int,std::string>> audio;
  for (auto& line:lines) if (line.rfind("#EXT-X-MEDIA:",0)==0) {
    auto attrs=Attributes(line);
    if (attrs["TYPE"]!="AUDIO") continue;
    auto& choice=audio[attrs.at("GROUP-ID")];
    int rank=attrs["DEFAULT"]=="YES" ? 3 : attrs["AUTOSELECT"]=="YES" ? 2 : 1;
    if (rank>choice.first) choice={rank,attrs["URI"]};
  }
  bool master=false;
  for (size_t i=1;i<lines.size();++i) {
    if (lines[i].rfind("#EXT-X-STREAM-INF:",0)!=0) continue;
    master=true;
    auto attrs=Attributes(lines[i]);
    ++i;
    Check(i<lines.size() && lines[i][0]!='#');
    auto res=attrs["RESOLUTION"];
    auto x=res.find('x');
    if (attrs.count("VIDEO")) continue;
    std::string sound;
    if (attrs.count("AUDIO")) {
      auto found=audio.find(attrs.at("AUDIO"));
      if (found==audio.end()) continue;
      if (!found->second.second.empty()) sound=Resolve(base,found->second.second);
    }
    // RESOLUTION is optional. Allow an unlabelled master to play without
    // inventing a selectable height. Prefer declared video heights if present.
    int height=0;
    if (!res.empty()) {
      Check(x!=res.npos);
      height=Number(res.substr(x+1));
      Check(Number(res.substr(0,x))<=16384 && height<=16384);
    }
    auto url=Resolve(base,lines[i]);
    result.emplace(height,Variant{url,Number(attrs.at("BANDWIDTH")),sound});
    Check(result.size()<=32);
  }
  if (result.size()>1) result.erase(0);
  Check(result.size()<=31 && (!master || !result.empty()));
  return result;
}
inline int Choose(const Ladder& ladder,const std::string& id,uint64_t bps) {
  if (id!="auto") {
    int n=Number(id);
    Check(ladder.count(n) && id==std::to_string(n));
    return n;
  }
  if (ladder.empty()) return 0;
  for (auto& entry:ladder)
    if (uint64_t(entry.second.bandwidth)<=bps*3/4) return entry.first;
  return ladder.rbegin()->first;
}
using IV=std::array<uint8_t,16>;
struct Part {
  std::string url,key;
  IV iv{};
  uint64_t offset=0;
  size_t length=0;
};
struct Segment:Part {
  uint32_t ms=0;
  size_t period=0;
};
struct Media {
  std::vector<Part> maps{Part{}};
  std::vector<Segment> segments;
  uint64_t sequence=0;
  int target=0;
  bool ended=false;
};
inline uint64_t Decimal(const std::string& text) {
  uint64_t value=0;
  auto end=text.data()+text.size();
  auto parsed=std::from_chars(text.data(),end,value);
  Check(parsed.ec==std::errc{} && parsed.ptr==end);
  return value;
}
inline void Range(Part& part,const std::string& range,const Part* previous) {
  auto at=range.find('@');
  uint64_t length=Decimal(range.substr(0,at));
  Check(length && length<=(24u<<20));
  if (at!=range.npos) part.offset=Decimal(range.substr(at+1));
  else {
    Check(previous && previous->url==part.url && previous->length);
    part.offset=previous->offset+previous->length;
  }
  Check(part.offset<=(uint64_t{1}<<40)-length);
  part.length=size_t(length);
}
inline IV ExplicitIV(const std::string& text) {
  Check(text.size()>2 && text.size()<=34 && (text.rfind("0x",0)==0 || text.rfind("0X",0)==0));
  IV value{};
  for (size_t i=2;i<text.size();++i) {
    unsigned digit=0;
    auto ch=text.data()+i;
    Check(std::from_chars(ch,ch+1,digit,16).ec==std::errc{});
    auto n=text.size()-i-1;
    value[15-n/2]|=uint8_t(digit<<(4*(n%2)));
  }
  return value;
}
inline Media Playlist(const std::string& base,const std::string& text) {
  Media list;
  Part encryption;
  uint32_t ms=0;
  std::string range;
  bool explicitIV=false,discontinuity=false;
  for (auto& line:Lines(text)) {
    auto tag=line.substr(0,line.find(':'));
    auto field=[&] { Check(line.size()>tag.size()+1); return line.substr(tag.size()+1); };
    if (line=="#EXT-X-ENDLIST") list.ended=true;
    else if (tag=="#EXT-X-MEDIA-SEQUENCE") {
      Check(list.segments.empty());
      list.sequence=Decimal(field());
      Check(list.sequence<=std::numeric_limits<uint64_t>::max()-10000);
    } else if (tag=="#EXT-X-TARGETDURATION") {
      list.target=Number(field());
      Check(list.target<=120);
    } else if (tag=="#EXT-X-KEY") {
      auto attrs=Attributes(line);
      encryption={};
      explicitIV=false;
      if (attrs.at("METHOD")=="NONE") { Check(attrs.size()==1); continue; }
      Check(attrs.at("METHOD")=="AES-128" &&
          (!attrs.count("KEYFORMAT") || attrs.at("KEYFORMAT")=="identity"));
      encryption.key=Resolve(base,attrs.at("URI"));
      explicitIV=attrs.count("IV")!=0;
      if (explicitIV) encryption.iv=ExplicitIV(attrs.at("IV"));
    } else if (tag=="#EXT-X-MAP") {
      auto attrs=Attributes(line);
      Check(encryption.key.empty() || explicitIV);
      auto init=encryption;
      init.url=Resolve(base,attrs.at("URI"));
      if (attrs.count("BYTERANGE")) Range(init,attrs.at("BYTERANGE"),nullptr);
      if (!list.segments.empty()) list.maps.push_back(std::move(init));
      else list.maps.front()=std::move(init);
      discontinuity=false;
    } else if (tag=="#EXT-X-DISCONTINUITY") {
      discontinuity=!list.segments.empty();
    } else if (tag=="#EXT-X-BYTERANGE") {
      Check(range.empty());
      range=field();
    } else if (tag=="#EXTINF") {
      auto value=line.substr(8,line.find(',')-8);
      Check(!ms && value.size()<=16 && value.find_first_not_of("0123456789.")==value.npos);
      size_t used=0;
      double seconds=std::stod(value,&used);
      Check(used==value.size() && seconds>=.001 && seconds<=120);
      ms=uint32_t(std::round(seconds*1000));
    } else if (line.front()!='#') {
      Check(ms && !list.ended && list.segments.size()<10000);
      if (discontinuity) { list.maps.push_back(list.maps.back()); discontinuity=false; }
      Segment part{encryption,ms,list.maps.size()-1};
      part.url=Resolve(base,line);
      if (!range.empty()) Range(part,range,list.segments.empty() ? nullptr : &list.segments.back());
      if (!part.key.empty() && !explicitIV) {
        auto seq=list.sequence+list.segments.size();
        for (size_t i=0;i<8;++i) part.iv[15-i]=uint8_t(seq>>(i*8));
      }
      list.segments.push_back(std::move(part));
      range.clear();
      ms=0;
    } else Check(tag!="#EXT-X-GAP" && tag!="#EXT-X-STREAM-INF" && tag!="#EXT-X-SKIP");
  }
  Check((list.ended || list.target) && !ms && range.empty() && !list.segments.empty());
  return list;
}
}  // namespace phub::hls
