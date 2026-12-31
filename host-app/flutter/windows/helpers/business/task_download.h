#pragma once
#include <algorithm>
#include <string>

namespace phub::local {
// Only signed Cloudflare R2 objects issued by the image service. Parse the
// authority literally so WinHTTP cannot reinterpret an alternate endpoint.
inline bool TaskImageUrl(const std::string& url) {
  if (url.size()>8192 || url.compare(0,8,"https://")!=0 ||
      url.find_first_of("#\\")!=url.npos ||
      std::any_of(url.begin(),url.end(),[](unsigned char c){return c<=32 || c>=127;})) return false;
  const auto split=url.find('/',8);
  if (split==url.npos) return false;
  auto host=url.substr(8,split-8);
  if (host.size()>4 && host.compare(host.size()-4,4,":443")==0) host.resize(host.size()-4);
  if (host.size()<32 || host.substr(32)!=".r2.cloudflarestorage.com" ||
      host.find_first_not_of("0123456789abcdef")!=32) return false;
  auto at=url.find('?',split);
  while (at!=url.npos) {
    const auto end=url.find('&',at+1);
    const auto key=url.substr(at+1,end-at-1);
    if (key=="X-Amz-Signature" || key.compare(0,16,"X-Amz-Signature=")==0) return true;
    at=end;
  }
  return false;
}
}  // namespace phub::local
