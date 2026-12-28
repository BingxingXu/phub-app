#pragma once
#include <cstdint>
#include <functional>
#include <set>
#include <string>
#include <vector>

namespace phub::media {
using Origins = std::set<std::string>;
using Site = std::function<std::string(const std::string&)>; // native PSL, including private suffixes
// Input is the native owner's verified PSL resource, normalized to ASCII.
// Never parse rules from a MiniApp manifest or network response.
Site PublicSuffixList(const std::string& verified_ascii_rules);
struct Denied { const char* code; };
void Require(bool ok, const char* code = "invalid_value");

struct Url {
  std::string host, target;
  std::string Origin() const { return "https://" + host; }
  std::string Path() const { return target.substr(0, target.find('?')); }
};
Url Parse(const std::string& url);
Url Redirect(const Url& from, const std::string& location);
bool PublicV4(uint32_t address);
bool HeaderValue(const std::string& value);
std::string CheckGroup(const Origins& group, const Origins& manifest, const Site& site);
struct Cookie {
  std::string name, value, domain, path;
  bool host_only = true;
  int64_t expiry = 0; // unix seconds, zero means session only
};
using Jar = std::vector<Cookie>;
void Accept(Jar& jar, const std::string& site, const Url& url, const std::string& raw, int64_t now);
std::string Header(const Jar& jar, const Url& url, int64_t now);
}  // namespace phub::media
