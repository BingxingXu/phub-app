#pragma once
#include "bridge.h"
#include <nlohmann/json.hpp>

namespace phub::media {
// Only compile-time pinned package policy may supply cookie sites or routes.
// Restrict intersects these ceilings with the separately pinned app.json.
inline Approved PackageGrant(const std::string& policy, std::string account,
                             std::string epoch, std::function<bool()> current) {
  Require(!account.empty() && epoch.size()==32 &&
          epoch.find_first_not_of("0123456789abcdef")==std::string::npos && current && current());
  const auto doc=nlohmann::json::parse(policy);
  Approved grant;
  grant.account=std::move(account);
  grant.app=doc.at("app").get<std::string>();
  grant.epoch=std::move(epoch);
  grant.current=std::move(current);
  grant.preview=true;
  grant.network=doc.at("referers").get<Origins>();
  grant.groups=doc.at("groups").get<decltype(grant.groups)>();
  for (const auto& group:grant.groups) grant.network.insert(group.second.begin(),group.second.end());
  grant.images=doc.at("images").get<decltype(grant.images)>();
  grant.resources=doc.at("resources").get<Origins>();
  grant.resource_array=doc.at("resourceArray").get<std::string>();
  grant.anonymous=grant.resources;
  for (const auto& [origin,paths]:doc.at("anonymous").items()) {
    grant.anonymous.insert(origin);
    for (const auto& path:paths) grant.reads.insert(origin+path.get<std::string>());
  }
  grant.network.insert(grant.anonymous.begin(),grant.anonymous.end());
  grant.binary=doc.at("binary").get<Origins>();
  grant.media_suffixes=doc.at("mediaSuffixes").get<Origins>();
  grant.exchanges=doc.at("status").get<Origins>();
  for (const auto& [route,profile]:doc.at("responses").items())
    grant.projections.emplace(route,doc.at("projections").at(profile.get<std::string>()).dump());
  grant.registrable=[sites=doc.at("sites")](const std::string& host) {
    return sites.value(host,std::string{});
  };
  grant.validated=true;
  return grant;
}
}  // namespace phub::media
