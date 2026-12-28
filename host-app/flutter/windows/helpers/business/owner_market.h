#pragma once
#include "account.h"
#include "scan_locator.h"

namespace phub::local {
// Only the authenticated owner endpoint can supply candidates. Resolve is a
// lookup by reviewed project UUID, never a label or a browser-provided path.
template<class Fetch, class Resolve>
std::vector<MarketOffer> OwnerListings(const std::string& site, Fetch fetch, Resolve resolve) {
  static const std::regex uuid("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
  if (site.compare(0, 8, "https://")) throw Failure{"invalid"};
  std::set<std::string> cursors, targets;
  std::vector<MarketOffer> rows;
  std::string after;
  do {
    const auto page = fetch("/api/host/market/private?limit=50" + after);
    const auto& items = page.at("apps");
    if (!items.is_array() || items.size() > 50) throw Failure{"invalid"};
    for (const auto& row : items) {
      const auto project = row.value("id", "");
      if (!std::regex_match(project, uuid)) continue;
      MarketOffer item;
      item.target = resolve(project);
      if (item.target.empty()) continue;
      item.manifest = row.value("manifestUrl", "");
      if (item.manifest != site + "/distribution/v1/apps/" + project + "/manifest" &&
          item.manifest != site + "/distribution/v2/apps/" + project + "/manifest") continue;
      item.release = row.value("releaseId", "");
      item.build = row.value("buildId", "");
      item.title = row.value("name", "");
      item.description = row.value("description", "");
      if (!std::regex_match(item.release, uuid) || !std::regex_match(item.build, uuid) ||
          item.title.empty() || item.title.size() > 512 || item.description.size() > 4096 ||
          item.title.find('\0') != std::string::npos || item.description.find('\0') != std::string::npos) continue;
      if (!targets.insert(item.target).second) throw Failure{"invalid"};
      rows.push_back(std::move(item));
    }
    if (!page.contains("nextCursor") || page.at("nextCursor").is_null()) break;
    const auto next = page.at("nextCursor").template get<std::string>();
    if (!std::regex_match(next,uuid) || cursors.size() >= 99 || !cursors.insert(next).second)
      throw Failure{"invalid"};
    after = "&after=" + next;
  } while (true);
  return rows;
}

template<class Fetch, class Resolve, class Pin>
std::string OpenOwner(const std::string& site, const MarketOffer& selected, Fetch fetch, Resolve resolve, Pin pinned) {
  for (const auto& item : OwnerListings(site,fetch,resolve)) {
    if (item.target != selected.target) continue;
    if (item.release != selected.release || item.build != selected.build || item.manifest != selected.manifest)
      throw Failure{"stale_entry"};
    const auto locator = ScanLocator::Parse(item.manifest,site);
    const auto manifest = fetch(locator.path);
    if (manifest.value("public",false) || manifest.at("releaseId") != item.release ||
        manifest.at("buildId") != item.build || !pinned(item.target,locator.Entry(manifest,site,true)))
      throw Failure{"unsupported_package"};
    return item.target;
  }
  throw Failure{"unauthorized"};
}
}  // namespace phub::local
