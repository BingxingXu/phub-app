#pragma once
#include "policy.h"
#include <map>

namespace phub::media {
using Headers = std::map<std::string,std::string>;
struct Response {
  int status;
  std::string body, location, range;
  std::vector<std::string> cookies;
  std::string contentType{};
};
struct Request {
  Url url;
  std::string method = "GET";
  std::string body;
  Headers headers;
  size_t max_bytes = 2 * 1024 * 1024;
};
using Guard = std::function<void()>;
Response Send(const Request& request, const Guard& check);
std::string NewHandle();
void WithSecretLock(const std::string& key, const Guard& critical);
std::string ReadSecret(const std::string& key);
void WriteSecret(const std::string& key, const std::string& contents);
void EraseSecret(const std::string& key);
}  // namespace phub::media
