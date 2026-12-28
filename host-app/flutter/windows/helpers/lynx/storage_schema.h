#pragma once
#include "../packages.h"
#include <algorithm>
#include <nlohmann/json.hpp>

namespace phub::lynx_host {
// Both helpers use the same reviewed storage schema. The application owns
// all key and field names. No policy is inferred from the helper type.
template <typename Address>
bool StorageValueAllowed(const packages::StoragePolicy& policy, const std::string& key,
                         const std::string& value, Address address) {
  if (value.size() > 65536 || !policy.onlyKey || !policy.urlRecord) return false;
  if (*policy.onlyKey) return !*policy.urlRecord && key == policy.onlyKey;
  if (!*policy.urlRecord || policy.requiredUrls.empty()) return false;
  if (key != policy.urlRecord) return true;

  using Json = nlohmann::json;
  // JSON decoding collapses duplicates. Count original keys before persisting.
  size_t fields = 0;
  bool nested = false;
  auto object = Json::parse(value, [&](int depth, Json::parse_event_t event, Json&) {
    if (event == Json::parse_event_t::key) ++fields;
    if (depth > 1) nested = true;
    return !nested;
  }, false);
  if (nested || !object.is_object() || object.size() != fields) return false;
  for (const auto& field : policy.requiredUrls) {
    if (!object.contains(field) || !address(object.at(field))) return false;
  }
  auto accepted = policy.requiredUrls.size();
  for (const auto& field : policy.optionalUrls) {
    if (!object.contains(field)) continue;
    const auto& item = object.at(field);
    if (item != "" && !address(item)) return false;
    ++accepted;
  }
  return fields == accepted;
}
}  // namespace phub::lynx_host
