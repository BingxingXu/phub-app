#pragma once
#include "packages.h"
#include <array>
#include <charconv>
#include <cstdint>
#include <optional>
#include <string_view>

namespace phub::approval {
using Point = std::array<unsigned char,64>;
using Signature = std::array<unsigned char,64>;
inline constexpr size_t MaxScript = 4 << 20;
inline constexpr size_t MaxFile = MaxScript + 1024;
inline constexpr std::string_view digits="0123456789abcdef";
inline std::string Hex(const unsigned char* bytes,size_t size) {
  std::string out;
  for (size_t i=0;i<size;++i) {
    out+=digits[bytes[i]>>4];
    out+=digits[bytes[i]&15];
  }
  return out;
}

// The offline signer emits base64 DER. CNG consumes two fixed-width big-endian
// integers. Only canonical encodings of P-256 signatures fit this wire format.
inline bool Decode(std::string_view text,Signature& out) {
  constexpr std::string_view alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  if (text.empty() || text.size()>96 || text.size()%4) return false;
  size_t end=text.size();
  while (end && text[end-1]=='=') --end;
  if (text.size()-end>2) return false;
  std::array<unsigned char,72> der{};
  size_t n=0;
  unsigned bits=0,buffer=0;
  for(size_t i=0;i<end;++i) {
    auto code=alphabet.find(text[i]);
    if (code==alphabet.npos) return false;
    buffer=(buffer<<6)|static_cast<unsigned>(code);
    bits+=6;
    if (bits>=8) {
      bits-=8;
      der[n++]=static_cast<unsigned char>(buffer>>bits);
    }
  }
  if ((buffer&((1u<<bits)-1)) || n<8 || der[0]!=0x30 || der[1]!=n-2) return false;
  size_t pos=2;
  out.fill(0);
  for (size_t offset : {0u,32u}) {
    if (pos+2>n || der[pos++]!=2) return false;
    size_t len=der[pos++];
    if (!len || len>33 || pos+len>n || der[pos]>=128) return false;
    if (der[pos]==0) {
      if (len==1 || der[pos+1]<128) return false;
      ++pos;
      --len;
    }
    if (len>32) return false;
    for (size_t j=0;j<len;++j) out[offset+32-len+j]=der[pos++];
  }
  return pos==n;
}

struct Grant {
  std::string release,build,digest;
  int bytes;
  bool Matches(const std::string& r,const std::string& b,const std::pair<std::string,int>& file) const {
    return release==r && build==b && digest==file.first && bytes==file.second;
  }
};
inline bool UUID(std::string_view id) {
  if (id.size()!=36) return false;
  for (size_t i=0;i<id.size();++i) {
    if (i==8 || i==13 || i==18 || i==23) {
      if (id[i]!='-') return false;
    } else if (digits.find(id[i])==digits.npos) return false;
  }
  return true;
}
inline bool Number(std::string_view value,int64_t& result) {
  if (value.empty() || value.front()=='0') return false;
  const auto end=value.data()+value.size();
  auto read=std::from_chars(value.data(),end,result);
  return read.ec==std::errc{} && read.ptr==end && result>0;
}
template<class Crypto>
std::optional<Grant> Check(const std::string& id,std::string_view text,int64_t now) {
  if (text.size()>1024) return {};
  const packages::MarketBinding* profile=nullptr;
  for (const auto& item:packages::marketBindings) if (id==item.id) profile=&item;
  if (!profile || !*profile->updateKey || !*profile->policy || !*profile->project) return {};
  std::array<std::string_view,9> fields;
  size_t pos=0;
  for (auto& field:fields) {
    const auto next=text.find('|',pos);
    if (next==text.npos) return {};
    field=text.substr(pos,next-pos);
    pos=next+1;
  }
  int64_t start=0,end=0,count=0;
  if (fields[0]!=(packages::WebMarket(id) ? "phub-web-v1" : "phub-lynx-v1") || fields[1]!=profile->project ||
      !UUID(fields[2]) || !UUID(fields[3]) || fields[4]!=profile->policy ||
      fields[5].size()!=64 || fields[5].find_first_not_of(digits)!=text.npos ||
      !Number(fields[6],count) || count>static_cast<int64_t>(MaxScript) ||
      !Number(fields[7],start) || !Number(fields[8],end) ||
      start>now || now>=end || end-start>90*86400) return {};
  const std::string_view key=profile->updateKey;
  if (key.size()!=130 || key.substr(0,2)!="04" || key.find_first_not_of(digits)!=key.npos) return {};
  Point point{};
  for (size_t i=0;i<point.size();++i)
    point[i]=static_cast<unsigned char>(16*digits.find(key[2*i+2])+digits.find(key[2*i+3]));
  Signature signature{};
  if (!Decode(text.substr(pos),signature) || !Crypto::Verify(point,text.substr(0,pos-1),signature)) return {};
  return Grant{std::string(fields[2]),std::string(fields[3]),std::string(fields[5]),static_cast<int>(count)};
}

template<class Crypto>
std::string_view Unpack(const std::string& id,std::string_view file,int64_t now) {
  if (file.size()>MaxFile) return {};
  const auto split=file.find('\n');
  if (split>=1024) return {};
  auto grant=Check<Crypto>(id,file.substr(0,split),now);
  if (!grant) return {};
  auto payload=file.substr(split+1);
  if (payload.size()!=static_cast<size_t>(grant->bytes) || Crypto::Digest(payload)!=grant->digest) return {};
  return payload;
}

template<class Crypto>
bool Admit(const std::string& id,const std::string& release,const std::string& build,
           const std::pair<std::string,int>& entry,std::string_view receipt,int64_t now) {
  const auto grant=Check<Crypto>(id,receipt,now);
  return grant && grant->Matches(release,build,entry);
}

struct Verified {
  std::string_view script;
  std::string digest;
  bool replacement;
  bool Matches(const std::pair<std::string,int>& entry) const {
    return entry.first==digest && entry.second==static_cast<int>(script.size());
  }
};

template<class Crypto>
std::optional<Verified> Resolve(const std::string& id,std::string_view file,int64_t now) {
  if (file.empty() || file.size()>MaxFile) return {};
  for (const auto& profile:packages::marketBindings) {
    if (id!=profile.id) continue;
    if (Crypto::Digest(file)==profile.digest) return Verified{file,profile.digest,false};
    auto script=Unpack<Crypto>(id,file,now);
    if (!script.empty()) return Verified{script,Crypto::Digest(script),true};
    break;
  }
  return {};
}
}  // namespace phub::approval
