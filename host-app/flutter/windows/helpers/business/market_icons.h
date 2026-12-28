#pragma once
#include "account.h"
#include <algorithm>

namespace phub::local {
// Icon work is cancelable and never replaces a user operation or a queued install.
inline bool MarketBusy(const std::string& active, const std::string& queued,
                       const std::string& next) {
  if (next == "installedIcons" || active == "download" || queued == "download") return true;
  if (active == "installedIcons" && queued.empty()) return false;
  return next == "download" || next == "remove";
}

inline std::string MarketIcon(const std::string& root, const std::string& id, const std::string& url, bool cover = false) {
  const auto prefix = root + (cover ? "/market-covers/" : "/market-icons/") + id + "/";
  if (root.compare(0,8,"https://") || url.compare(0,prefix.size(),prefix) ||
      url.size() < prefix.size()+5 || url.size() > prefix.size()+24 ||
      url.compare(url.size()-4,4,".jpg")) return {};
  return std::all_of(url.begin()+prefix.size(),url.end()-4,
                     [](char c) { return c >= '0' && c <= '9'; }) ? url : std::string();
}

class InstalledIcons {
  std::string scope;
  std::map<std::pair<std::string,std::string>,std::string> urls, covers;
 public:
  void Update(const std::string& identity, const std::vector<MarketOffer>& offers) {
    scope = identity;
    urls.clear();
    covers.clear();
    for (const auto& offer : offers) {
      if (!offer.target.empty() && !offer.icon.empty()) urls[{offer.target,offer.key}] = offer.icon;
      if (!offer.target.empty() && !offer.cover.empty()) covers[{offer.target,offer.key}] = offer.cover;
    }
  }
  std::map<std::string,std::string> For(const std::string& identity,
                                        const std::vector<MarketCopy>& copies) const {
    std::map<std::string,std::string> result;
    if (scope == identity) for (const auto& copy : copies) {
      auto it = urls.find({copy.target,copy.key});
      if (copy.valid && it != urls.end()) result[copy.target] = it->second;
      auto cover = covers.find({copy.target,copy.key});
      if (copy.valid && cover != covers.end()) result["cover:" + copy.target] = cover->second;
    }
    return result;
  }
};
}  // namespace phub::local
