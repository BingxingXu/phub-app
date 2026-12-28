#include "../helpers/business/market_icons.h"
#include <cassert>

int main() {
  using namespace phub::local;
  assert(!MarketBusy("installedIcons", "", "download"));
  assert(!MarketBusy("installedIcons", "", "remove"));
  assert(MarketBusy("installedIcons", "download", "market"));
  assert(MarketBusy("market", "", "installedIcons"));
  assert(MarketBusy("download", "", "installedIcons"));
  assert(MarketBusy("download", "", "downloads"));
  assert(MarketBusy("market", "", "remove"));
  assert(!MarketBusy("market", "", "downloads"));
  const std::string root = "https://example.invalid";
  const std::string id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
  const auto url = root + "/market-icons/" + id + "/123.jpg";
  assert(MarketIcon(root, id, url) == url);
  assert(MarketIcon(root, id, url + "?token=1").empty());
  assert(MarketIcon(root, "other", url).empty());
  assert(MarketIcon(root, id, "https://evil.invalid" + url.substr(root.size())).empty());
  MarketOffer offer;
  offer.icon = url;
  const auto cover = root + "/market-covers/" + id + "/42.jpg";
  offer.cover = MarketIcon(root, id, cover, true);
  assert(MarketIcon(root, id, cover).empty());
  assert(MarketIcon(root, id, url, true).empty());
  assert(MarketIcon(root, id, cover + "?token=1", true).empty());
  offer.key = "key";
  offer.target = "sample";
  MarketCopy copy{"sample","key","revision",10,true};
  InstalledIcons cache;
  cache.Update("owner", {offer});
  assert(cache.For("owner",{copy}).at("sample")==url);
  assert(cache.For("owner",{copy}).at("cover:sample")==cover);
  assert(cache.For("guest",{copy}).empty());
  assert(cache.For("owner",{}).empty());
  copy.key = "different";
  assert(cache.For("owner",{copy}).empty());
  copy.key = "key";
  copy.valid = false;
  assert(cache.For("owner",{copy}).empty());
}
