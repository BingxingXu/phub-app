#pragma once
#include "account.h"
#include "host_core.h"
#include "scan_locator.h"

namespace phub::local {
// Only the authenticated owner endpoint can supply candidates. Resolve is a
// lookup by reviewed project UUID, never a label or a browser-provided path.
template<class Fetch, class Resolve>
std::vector<MarketOffer> OwnerListings(const std::string& site, Fetch fetch, Resolve resolve) {
  if (site.compare(0, 8, "https://")) throw Failure{"invalid"};
  std::set<std::string> cursors, targets;
  std::vector<MarketOffer> rows;
  std::string after;
  do {
    const auto page = fetch(MarketPath(true, after));
    const auto items = HostCore("marketItems",page).at("apps");
    for (const auto& row : items) {
      const auto project = row.value("id", "");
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
      if (!targets.insert(item.target).second) throw Failure{"invalid"};
      rows.push_back(std::move(item));
    }
    const auto next = CatalogCursor(page, cursors, true);
    if (next.empty()) break;
    after = next;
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
