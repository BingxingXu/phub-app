#include "policy.h"
#include <algorithm>
#include <charconv>
#include <ctime>
#include <iomanip>
#include <sstream>
#include <memory>

namespace phub::media {
namespace {
std::string Lower(std::string s) {
  for (auto& c : s) if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
  return s;
}
bool DomainMatch(const std::string& host, const std::string& domain) {
  if (host == domain) return true;
  return host.size() > domain.size() &&
         host.compare(host.size() - domain.size() - 1, domain.size() + 1, "." + domain) == 0;
}
std::string Trim(const std::string& s) {
  auto i = s.find_first_not_of(" \t");
  return i == s.npos ? "" : s.substr(i, s.find_last_not_of(" \t") - i + 1);
}
int64_t Expiry(const std::string& value) {
  std::tm t{};
  std::istringstream date(value);
  date.imbue(std::locale::classic());
  date >> std::get_time(&t, "%a, %d %b %Y %H:%M:%S GMT");
  if (date.fail() || date.peek() != EOF) return -1;
#ifdef _WIN32
  return _mkgmtime64(&t);
#else
  return timegm(&t);
#endif
}
}  // namespace
void Require(bool ok, const char* code) { if (!ok) throw Denied{code}; }
bool HeaderValue(const std::string& value) {
  return !value.empty() && value.size() <= 1024 &&
    std::all_of(value.begin(), value.end(), [](unsigned char c) { return c >= 32 && c <= 126; });
}
Url Parse(const std::string& raw) {
  constexpr auto invalid = "invalid_url";
  Require(raw.size() <= 4096 && Lower(raw.substr(0, 8)) == "https://", invalid);
  for (unsigned char c : raw) Require(c > 32 && c < 127 && c != '#' && c != '\\', invalid);
  auto end = raw.find_first_of("/?", 8);
  auto host = Lower(raw.substr(8, end - 8));
  if (host.size() > 4 && host.substr(host.size()-4) == ":443") host.resize(host.size()-4);
  Require(!host.empty() && host.size() <= 253 && host.find('.') != host.npos && host.back() != '.', invalid);
  for (size_t i = 0; i < host.size();) {
    auto stop = host.find('.', i);
    auto label = host.substr(i, stop - i);
    Require(!label.empty() && label.size() <= 63 && label.front() != '-' && label.back() != '-', invalid);
    Require(label.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-") == label.npos, invalid);
    if (stop == host.npos) {
      Require(label.find_first_not_of("0123456789") != label.npos && label.rfind("0x",0) != 0, invalid);
      break;
    }
    i = stop + 1;
  }
  auto target = end == raw.npos ? "/" : raw.substr(end);
  if (target.front() == '?') target = "/" + target;
  // WinHTTP and the cookie jar must see the same path.
  auto path = Lower(target.substr(0, target.find('?'))) + "/";
  for (const auto* bad : {"/../", "/./", "%2e", "%2f", "%5c"}) Require(path.find(bad) == path.npos, invalid);
  return {host, target};
}
Url Redirect(const Url& from, const std::string& location) {
  Require(!location.empty() && location.rfind("//", 0) != 0, "invalid_url");
  return Parse(location.front() == '/' ? from.Origin() + location : location);
}
Site PublicSuffixList(const std::string& verified_ascii_rules) {
  struct Rules { std::set<std::string> exact, wildcard, exception; };
  auto rules=std::make_shared<Rules>();
  bool icann=false, private_section=false;
  std::istringstream data(verified_ascii_rules);
  std::string line;
  while (std::getline(data,line)) {
    if (!line.empty() && line.back()=='\r') line.pop_back();
    line=Trim(line);
    if (line=="// ===BEGIN ICANN DOMAINS===") icann=true;
    if (line=="// ===BEGIN PRIVATE DOMAINS===") private_section=true;
    if (line.empty() || line.rfind("//",0)==0) continue;
    auto dest=&rules->exact;
    if (line.front()=='!') {
      dest=&rules->exception;
      line.erase(0,1);
    } else if (line.rfind("*.",0)==0) {
      dest=&rules->wildcard;
      line.erase(0,2);
    }
    Require(icann && !line.empty() &&
            line.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789.-")==line.npos, "unavailable");
    dest->insert(line);
  }
  Require(icann && private_section && !rules->exact.empty(), "unavailable");
  return [rules](const std::string& host) -> std::string {
    // Longest matching rule wins. An exception removes its leftmost label
    // from the public suffix, so the exception itself is registrable.
    size_t previous=host.npos;
    for (size_t i=0;;) {
      auto suffix=host.substr(i);
      auto dot=host.find('.',i);
      if (rules->exception.count(suffix)) return suffix;
      if (rules->exact.count(suffix) ||
          (dot!=host.npos && rules->wildcard.count(host.substr(dot+1))))
        return previous==host.npos ? "" : host.substr(previous);
      if (dot==host.npos) return {};
      previous=i;
      i=dot+1;
    }
  };
}
std::string CheckGroup(const Origins& group, const Origins& manifest, const Site& site) {
  Require(!group.empty() && group.size() <= 16 && bool(site), "not_declared");
  std::string common;
  for (const auto& origin : group) {
    auto url = Parse(origin);
    Require(url.Origin() == origin && manifest.count(origin), "not_declared");
    auto domain = site(url.host);
    Require(!domain.empty() && DomainMatch(url.host, domain) &&
            (common.empty() || common == domain), "host_not_allowed");
    common = domain;
  }
  return common;
}
bool PublicV4(uint32_t ip) {
  unsigned a = ip >> 24, b = (ip >> 16) & 255, c = (ip >> 8) & 255;
  return a != 0 && a != 10 && a != 127 && a < 224 &&
    !(a == 100 && b >= 64 && b <= 127) && !(a == 169 && b == 254) &&
    !(a == 172 && b >= 16 && b <= 31) &&
    !(a == 192 && (b == 0 || b == 168 || (b == 88 && c == 99))) &&
    !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100))) &&
    !(a == 203 && b == 0 && c == 113);
}
void Accept(Jar& jar, const std::string& site, const Url& url, const std::string& raw, int64_t now) {
  if (raw.size() > 4096 || !DomainMatch(url.host, site)) return;
  for (unsigned char ch : raw) if (ch < 32 || ch >= 127) return;
  auto path = url.Path();
  auto slash = path.rfind('/');
  Cookie cookie;
  cookie.domain = url.host;
  cookie.path = slash ? path.substr(0, slash) : "/";
  std::istringstream stream(raw);
  std::string item;
  if (!std::getline(stream, item, ';')) return;
  auto eq = item.find('=');
  if (eq == item.npos || eq == 0) return;
  cookie.name = item.substr(0, eq);
  cookie.value = item.substr(eq+1);
  if (cookie.name.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!#$%&'*+-.^_`|~") != item.npos ||
      cookie.value.find_first_of(" ,\"\\") != item.npos) return;
  bool secure = false, age = false, root_path = false;
  std::set<std::string> seen;
  while (std::getline(stream, item, ';')) {
    eq = item.find('=');
    auto key = Lower(Trim(item.substr(0, eq)));
    auto value = eq == item.npos ? "" : Trim(item.substr(eq + 1));
    if (!seen.insert(key).second) return;
    if (key == "domain") {
      auto domain = Lower(value);
      if (domain.rfind(".", 0) == 0) domain.erase(0, 1);
      if (!DomainMatch(url.host, domain) || !DomainMatch(domain, site)) return;
      cookie.domain = domain;
      cookie.host_only = false;
    } else if (key == "path") {
      if (value.empty() || value.front() != '/') return;
      cookie.path = value;
      root_path = value == "/";
    } else if (key == "secure") secure = true;
    else if (key == "max-age") {
      int64_t ttl = 0;
      auto parsed = std::from_chars(value.data(), value.data() + value.size(), ttl);
      if (parsed.ec != std::errc{} || parsed.ptr != value.data() + value.size()) return;
      age = true;
      cookie.expiry = ttl <= 0 ? -1 : now + std::min<int64_t>(ttl, 400 * 86400);
    } else if (key == "expires" && !age) {
      cookie.expiry = Expiry(value);
      if (cookie.expiry == 0) cookie.expiry = -1;
    }
  }
  if (cookie.name.rfind("__Host-", 0) == 0 && (!secure || !root_path || !cookie.host_only)) return;
  if (cookie.name.rfind("__Secure-", 0) == 0 && !secure) return;
  jar.erase(std::remove_if(jar.begin(), jar.end(), [&](const Cookie& old) {
    return (old.expiry && old.expiry <= now) ||
           (cookie.name == old.name && cookie.domain == old.domain && cookie.path == old.path);
  }), jar.end());
  if (cookie.expiry && cookie.expiry <= now) return;
  if (jar.size() >= 32) jar.erase(jar.begin());
  jar.push_back(std::move(cookie));
}
std::string Header(const Jar& jar, const Url& url, int64_t now) {
  std::vector<const Cookie*> send;
  auto path = url.Path();
  for (const auto& c : jar) {
    if ((c.expiry && c.expiry <= now) ||
        (c.host_only ? url.host != c.domain : !DomainMatch(url.host, c.domain))) continue;
    if (path.rfind(c.path, 0) != 0 ||
        (path != c.path && c.path.back() != '/' && path[c.path.size()] != '/')) continue;
    send.push_back(&c);
  }
  std::stable_sort(send.begin(), send.end(), [](const Cookie* a, const Cookie* b) {
    return a->path.size() > b->path.size();
  });
  std::string result;
  for (const auto* c : send) {
    if (!result.empty()) result += "; ";
    result += c->name + "=" + c->value;
    Require(result.size() <= 16384, "value_too_large");
  }
  return result;
}
}  // namespace phub::media
