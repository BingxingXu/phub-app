#include "../packages.h"
#include <winsock2.h>
#include <ws2tcpip.h>
#include "scan_locator.h"
#include "account.h"
#include "market_icons.h"
#include "owner_market.h"
#include "rig.h"
#include <regex>
#ifdef PHUB_GAME_SESSION
#include "live_wire.h"
#include <thread>
#endif
#include "cloud_chat.h"
#include "storage.h"
#include "../../../native/voice/speech.h"
#include <bcrypt.h>
#include "../lynx_approval_win.h"
#include <winhttp.h>
#include <wincrypt.h>
#include <nlohmann/json.hpp>
#include <chrono>
#include <algorithm>
#include <memory>
#include <mutex>
#include <iomanip>
#include <sstream>
#include <string_view>

#ifndef PHUB_AUTH_ORIGIN
#define PHUB_AUTH_ORIGIN ""
#define PHUB_RELEASE_ORIGIN ""
#define PHUB_AUTH_KEY ""
#endif

namespace phub::local {
std::string ProxyAddress(std::string value) {
  if (value.empty()) return "system";
  if (value.compare(0, 7, "http://") == 0) value.erase(0, 7);
  const auto colon = value.rfind(':');
  if (value.size() > 283 || colon == std::string::npos || colon == 0) throw Failure{"invalid"};
  const auto host = value.substr(0, colon);
  auto port = value.substr(colon + 1);
  if (port.empty() || port.size() > 5 || port.find_first_not_of("0123456789") != std::string::npos ||
      std::stoi(port) <= 0 || std::stoi(port) > 65535) throw Failure{"invalid"};
  if (host.front() == '[' && host.back() == ']') {
    const auto ip = host.substr(1, host.size() - 2);
    IN6_ADDR address{};
    if (ip.find_first_not_of("0123456789abcdefABCDEF:") != std::string::npos ||
        InetPtonA(AF_INET6, ip.c_str(), &address) != 1)
      throw Failure{"invalid"};
  } else {
    if (host.size() > 253 || host.find_first_not_of("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-.") != std::string::npos)
      throw Failure{"invalid"};
    for (size_t index = 0; index <= host.size();) {
      auto end = host.find('.', index);
      if (end == std::string::npos) end = host.size();
      if (end == index || end - index > 63 || host[index] == '-' || host[end - 1] == '-') throw Failure{"invalid"};
      index = end + 1;
    }
  }
  return "http://" + host + ":" + std::to_string(std::stoi(port));
}

namespace {
using Json = nlohmann::json;
using Internet = std::unique_ptr<void, decltype(&WinHttpCloseHandle)>;
const std::string origin = PHUB_AUTH_ORIGIN;
const std::string site = PHUB_RELEASE_ORIGIN;
const std::string public_key = PHUB_AUTH_KEY;
long long Now() {
  return std::chrono::duration_cast<std::chrono::seconds>(
      std::chrono::system_clock::now().time_since_epoch()).count();
}

std::string Digest(std::string input) {
  BCRYPT_ALG_HANDLE alg = nullptr;
  if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) != 0)
    throw Failure{"failed"};
  unsigned char digest[32]{};
  const auto status = BCryptHash(alg, nullptr, 0, reinterpret_cast<PUCHAR>(input.data()),
                                 static_cast<ULONG>(input.size()), digest, sizeof(digest));
  BCryptCloseAlgorithmProvider(alg, 0);
  if (status != 0) throw Failure{"failed"};
  constexpr char hex[] = "0123456789abcdef";
  std::string key;
  for (auto c : digest) { key += hex[c >> 4]; key += hex[c & 15]; }
  return key;
}

std::string Owner(const std::string& id) { return Digest(origin + "|" + site + "|" + id); }

void Network(bool ok) {
  if (!ok) throw Failure{"offline"};
}

struct Connection {
  Internet http{nullptr, WinHttpCloseHandle}, connection{nullptr, WinHttpCloseHandle};
  Connection(const std::wstring& url, const std::string* probe, int timeout) {
    URL_COMPONENTS parts{};
    parts.dwStructSize = sizeof(parts);
    parts.dwHostNameLength = static_cast<DWORD>(-1);
    Network(WinHttpCrackUrl(url.c_str(), 0, 0, &parts) && parts.nScheme == INTERNET_SCHEME_HTTPS);
    std::wstring hostname(parts.lpszHostName, parts.dwHostNameLength);
    const auto route = probe ? *probe : ProxySetting();
    const DWORD access = route == "system" ? WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY :
                         route == "direct" ? WINHTTP_ACCESS_TYPE_NO_PROXY : WINHTTP_ACCESS_TYPE_NAMED_PROXY;
    std::wstring proxy;
    if (access == WINHTTP_ACCESS_TYPE_NAMED_PROXY) {
      if (ProxyAddress(route) != route) throw Failure{"invalid"};
      proxy = Wide(route.substr(7));
    }
    http.reset(WinHttpOpen(L"PHub/1", access, proxy.empty() ? nullptr : proxy.c_str(),
                              nullptr, 0));
    Network(http && WinHttpSetTimeouts(http.get(), std::min(5000, timeout), std::min(8000, timeout),
                                      std::min(10000, timeout), timeout));
    connection.reset(WinHttpConnect(http.get(), hostname.c_str(), parts.nPort, 0));
    Network(connection != nullptr);
  }
};

// All callers run on a worker. Never redirect credentials, send automatic
// logon data, accept a downgraded transport, or expose error bodies to Dart.
Json Request(const wchar_t* path, const Json& fields, const std::string& bearer = std::string(),
             const wchar_t* verb = L"POST", bool api = false, bool discard = false, std::vector<uint8_t>* media = nullptr, size_t media_limit = 262144,
             ChatStream* chat = nullptr, const CustomModel* custom = nullptr, const std::string* probe = nullptr,
             const std::atomic<bool>* prep = nullptr) {
  if (custom && (!api || (!chat && !prep) || !bearer.empty())) throw Failure{"invalid"};
  const bool manifest = api && (std::wstring_view(path).find(L"/distribution/") == 0 ||
                                std::wstring_view(path).find(L"/development/") == 0);
  const bool listing = api && std::wstring_view(path).find(L"/api/host/market?") == 0;
  const auto url = Wide(custom ? custom->address : api ? site : origin);
  Connection server(url,probe,probe ? 8000 : prep ? 100000 : chat ? 60000 : 15000);
  Internet request(WinHttpOpenRequest(server.connection.get(), verb, path, nullptr, nullptr,
                                      nullptr, WINHTTP_FLAG_SECURE), WinHttpCloseHandle);
  DWORD disabled = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION;
  Network(request && WinHttpSetOption(request.get(), WINHTTP_OPTION_DISABLE_FEATURE, &disabled, sizeof(disabled)));
  std::wstring headers = media_limit == 67108864 ? L"Accept: application/zip\r\n" : media ? L"Accept: */*\r\n" : L"Content-Type: application/json\r\nAccept: application/json\r\n";
  if (media && !fields.is_null()) headers += L"Content-Type: application/json\r\n";
  if (chat) {
    chat->Check();
    headers = L"Content-Type: application/json\r\nAccept: text/event-stream\r\n";
  }
  if (custom) headers += Wide("Authorization: Bearer " + custom->key + "\r\n");
  else if (manifest || listing) headers += L"X-Phub-MiniGame: 1\r\n";
  if (manifest && !media && bearer.empty() && !custom) headers += L"X-Phub-Lynx-Approval: 1\r\nX-Phub-Web-Approval: 1\r\n";
  if (!api) headers += Wide("apikey: " + public_key + "\r\n");
  if (!bearer.empty()) headers += Wide("Authorization: Bearer " + bearer + "\r\n");
  auto body = fields.is_null() ? std::string() : fields.dump();
  if (prep && (!custom || *prep || body.size()>52*1024*1024)) throw Failure{"cancelled"};
  const DWORD size = static_cast<DWORD>(body.size());
  if (chat) chat->Check();
  Network(WinHttpSendRequest(request.get(), headers.c_str(), static_cast<DWORD>(headers.size()),
                             body.data(), size, size, 0) && WinHttpReceiveResponse(request.get(), nullptr));
  DWORD status = 0, length = sizeof(status);
  Network(WinHttpQueryHeaders(request.get(), WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                              nullptr, &status, &length, nullptr) != FALSE);
  if (custom && status == 401 && custom->revision.empty()) throw Failure{"model_auth"};
  if (!api && !bearer.empty() && status == 401) throw Failure{"unauthorized"};
  if (custom && status != 200 && status != 429) throw Failure{"failed"};
  if (status == 429) throw Failure{"rate_limited"};
  if (api) {
    if (status == 401 || (status == 403 && manifest && bearer.empty())) throw Failure{"unauthorized"};
    if (status == 409) throw Failure{"profile_conflict"};
    if (status == 422) throw Failure{"invalid_code"};
    if (status == 400) throw Failure{"invalid"};
  } else if (status == 400 || status == 401 || status == 403 || status == 422) throw Failure{"auth_rejected"};
  if (status < 200 || status >= 300) throw Failure{"failed"};
  if (discard) return {};
  if (chat) {
    wchar_t mime[256]{};
    DWORD bytes = sizeof(mime);
    Network(WinHttpQueryHeaders(request.get(), WINHTTP_QUERY_CONTENT_TYPE, nullptr, mime, &bytes, nullptr));
    std::wstring type(mime);
    type = type.substr(0, type.find(L';'));
    chat->sse = _wcsicmp(type.c_str(), L"text/event-stream") == 0;
    if (!chat->sse && _wcsicmp(type.c_str(), L"application/json")) throw Failure{"failed"};
  }
  const auto deadline = GetTickCount64() + (prep ? 200000 : media_limit == 67108864 ? 180000 : 90000);
  std::string data;
  for (;;) {
    char buffer[4096];
    DWORD n = 0;
    if (chat) {
      chat->Check();
      if (GetTickCount64() >= deadline) throw Failure{"offline"};
    }
    if (prep && (*prep || GetTickCount64() >= deadline)) throw Failure{"cancelled"};
    if (media && GetTickCount64() >= deadline) throw Failure{"offline"};
    Network(WinHttpReadData(request.get(), buffer, sizeof(buffer), &n) != FALSE);
    if (!n) break;
    if (chat) {
      chat->Feed(buffer, n);
      if (chat->ended) break;
      continue;
    }
    if (prep && data.size()+n>512*1024) throw Failure{"failed"};
    if (data.size() + n > (media ? media_limit : (api ? (manifest || listing ? 1024u : 2048u) : 512u) * 1024)) throw Failure{"failed"};
    data.append(buffer, n);
  }
  if (chat) return chat->Finish();
  if (media) {
    media->assign(data.begin(), data.end());
    return {};
  }
  return Json::parse(data);
}

bool Token(const std::string& s) {
  return !s.empty() && s.size() <= 16384 &&
      s.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.~+/=") == std::string::npos;
}

Account Parse(const Json& obj) {
  const auto& user = obj.at("user");
  auto id = user.at("id").get<std::string>();
  if (id.size() != 36 || id[8] != '-' || id[13] != '-' || id[18] != '-' || id[23] != '-' ||
      id.find_first_not_of("0123456789abcdefABCDEF-") != std::string::npos) throw Failure{"failed"};
  for (size_t i = 0; i < id.size(); ++i) {
    if (id[i] == '-' && i != 8 && i != 13 && i != 18 && i != 23) throw Failure{"failed"};
    if (id[i] >= 'A' && id[i] <= 'F') id[i] = static_cast<char>(id[i] + ('a' - 'A'));
  }
  Account result;
  result.owner = Owner(id);
  result.id = id;
  if (user.contains("email") && user.at("email").is_string()) result.email = user.at("email").get<std::string>();
  result.access = obj.at("access_token").get<std::string>();
  result.refresh = obj.at("refresh_token").get<std::string>();
  if (!Token(result.access) || !Token(result.refresh)) throw Failure{"failed"};
  const auto lifetime = obj.value("expires_in", 3600LL);
  if (lifetime < 0 || lifetime > 365LL * 24 * 3600) throw Failure{"failed"};
  result.expires = obj.value("expires_at", Now() + lifetime);
  const auto metadata = user.value("user_metadata", Json::object());
  for (const char* key : {"full_name", "name", "display_name", "preferred_username"}) {
    if (metadata.contains(key) && metadata.at(key).is_string()) {
      result.name = metadata.at(key).get<std::string>();
      if (!result.name.empty()) break;
    }
  }
  if (result.name.empty() && user.contains("email") && user.at("email").is_string())
    result.name = user.at("email").get<std::string>();
  if (result.name.empty() || result.name.size() > 512) result.name = "PHub";
  return result;
}
}  // namespace

bool RefreshWeights(const std::atomic<bool>& cancelled) {
  try {
    std::wstring url = L"https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve/main/phub-companion-v1.json";
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(12);
    for (int redirects = 0; redirects <= 6 && !cancelled; ++redirects) {
      const auto slash = url.find(L'/',8);
      Network(slash != std::wstring::npos && url.compare(0,8,L"https://") == 0);
      const auto host = url.substr(8,slash-8);
      Network(host == L"huggingface.co" || host == L"hf.co");
      const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(
          deadline - std::chrono::steady_clock::now()).count();
      Network(remaining > 0);
      Connection server(url,nullptr,static_cast<int>(remaining));
      Internet request(WinHttpOpenRequest(server.connection.get(),L"GET",url.c_str()+slash,nullptr,nullptr,
                                          nullptr,WINHTTP_FLAG_SECURE),WinHttpCloseHandle);
      DWORD disabled = WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION | WINHTTP_DISABLE_REDIRECTS;
      Network(request && WinHttpSetOption(request.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)) &&
              WinHttpSendRequest(request.get(),L"Cache-Control: no-cache\r\n",static_cast<DWORD>(-1),nullptr,0,0,0) &&
              WinHttpReceiveResponse(request.get(),nullptr));
      DWORD status = 0, length = sizeof(status);
      Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_STATUS_CODE|WINHTTP_QUERY_FLAG_NUMBER,nullptr,
                                  &status,&length,nullptr));
      if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
        wchar_t location[4096]{};
        length = sizeof(location);
        Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_LOCATION,nullptr,location,&length,nullptr));
        url = (location[0] == L'/' ? url.substr(0,slash) : std::wstring()) + location;
        continue;
      }
      Network(status == 200);
      std::string data;
      for (;;) {
        char buffer[4096];
        DWORD count = 0;
        Network(!cancelled && std::chrono::steady_clock::now() < deadline &&
                WinHttpReadData(request.get(),buffer,sizeof(buffer),&count));
        if (!count) break;
        Network(data.size()+count <= 32768);
        data.append(buffer,count);
      }
      const auto doc = Json::parse(data);
      const auto& entries = doc.at("models");
      Network(doc.at("schema").is_number_integer() && doc.at("schema") == 1 &&
              entries.is_array() && !entries.empty() && entries.size() <= 100);
      std::string rows;
      for (const auto& item : entries) {
        const auto revision = item.at("revision").get<std::string>();
        const auto sha = item.at("sha256").get<std::string>();
        Network(item.at("version").is_number_integer() && item.at("size").is_number_integer() &&
                revision.size() == 40 && sha.size() == 64 &&
                (revision+sha).find_first_not_of("0123456789abcdef") == std::string::npos);
        rows += item.at("version").dump()+" "+item.at("size").dump()+" "+revision+" "+sha+"\n";
      }
      return !cancelled && phub_weight_catalog(ModelDirectory().c_str(),rows.c_str()) != 0;
    }
  } catch (...) {}
  return false;
}

int FetchVoice(const char* raw, int64_t offset, int64_t size, void* transfer) {
  try {
    const auto url = Wide(raw);
    Connection server(url,nullptr,45000);
    const auto path = url.substr(url.find(L'/',8));
    Internet request(WinHttpOpenRequest(server.connection.get(),L"GET",path.c_str(),nullptr,nullptr,
                                        nullptr,WINHTTP_FLAG_SECURE),WinHttpCloseHandle);
    DWORD disabled = WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION;
    DWORD policy = WINHTTP_OPTION_REDIRECT_POLICY_DISALLOW_HTTPS_TO_HTTP;
    Network(request && WinHttpSetOption(request.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)) &&
            WinHttpSetOption(request.get(),WINHTTP_OPTION_REDIRECT_POLICY,&policy,sizeof(policy)));
    std::wstring headers = L"Accept-Encoding: identity\r\n";
    if (offset) headers += L"Range: bytes=" + std::to_wstring(offset) + L"-\r\n";
    Network(WinHttpSendRequest(request.get(),headers.c_str(),static_cast<DWORD>(headers.size()),nullptr,0,0,0) &&
            WinHttpReceiveResponse(request.get(),nullptr));
    DWORD status = 0, length = sizeof(status);
    Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_STATUS_CODE|WINHTTP_QUERY_FLAG_NUMBER,nullptr,
                                &status,&length,nullptr) && status == (offset ? 206u : 200u));
    if (offset) {
      wchar_t range[128]{};
      length = sizeof(range);
      Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_CONTENT_RANGE,nullptr,range,&length,nullptr) &&
              L"bytes " + std::to_wstring(offset) + L"-" + std::to_wstring(size-1) + L"/" + std::to_wstring(size) == range);
    }
    uint8_t buffer[65536];
    while (phub_voice_write(transfer,nullptr,0)) {
      DWORD count = 0;
      Network(WinHttpReadData(request.get(),buffer,sizeof(buffer),&count));
      if (!count) return 1;
      if (!phub_voice_write(transfer,buffer,count)) break;
    }
  } catch (...) {}
  return 0;
}

static std::string MediaKey(const std::string& owner, const std::string& id, const std::string& hash) {
  return Digest(owner + "|" + id + "|" + hash);
}

static std::string Cached(const std::string& key, const std::string& hash, size_t limit) {
  try {
    auto bytes = ReadMedia(key);
    if (!bytes.empty() && bytes.size() <= limit && Digest(bytes) == hash) return bytes;
  } catch (...) { /* A damaged cache entry must not be played. */ }
  return {};
}

std::vector<uint8_t> Portrait(const std::string& id, const std::string& hash,
                              const std::string& owner, bool offline) {
  if (!CardId(id) || hash.size() != 64 || hash.find_first_not_of("0123456789abcdef") != std::string::npos)
    throw Failure{"invalid"};
  auto cache = Cached(MediaKey(owner, id, hash), hash, 262144);
  if (!cache.empty() || offline) return std::vector<uint8_t>(cache.begin(), cache.end());
  std::vector<uint8_t> bytes;
  auto path = Wide("/api/host/characters/" + id + "/portrait?sha256=" + hash);
  Request(path.c_str(), nullptr, "", L"GET", true, false, &bytes);
  if (bytes.empty() || Digest(std::string(bytes.begin(), bytes.end())) != hash) throw Failure{"invalid_image"};
  return bytes;
}

std::string VoiceKey(const std::string& id) { return Digest("voice:" + id); }
bool CatalogConfigured() { return !site.empty(); }
bool LoginConfigured() { return !origin.empty() && !site.empty() && !public_key.empty(); }
#ifdef PHUB_GAME_SESSION
std::shared_ptr<LiveWire> LiveWire::Start(const std::string& owner, const std::string& title) {
  if (owner.empty() || !LoginConfigured()) throw Failure{"unauthorized"};
  auto wire = std::make_shared<LiveWire>();
  std::thread([wire,owner,title] {
    try { wire->Run(owner,title); } catch (...) {}
    wire->Close();
  }).detach();
  return wire;
}

void LiveWire::Run(const std::string& owner, const std::string& title) {
  const auto account = RestoreAccount();
  if (closed || account.owner != owner || account.Expired()) return;
  auto context = RigSearch{}.Lookup(owner, "game", title, closed);
  if (closed) return;
  {
    std::lock_guard<std::mutex> guard(lock_);
    background_ = std::move(context);
  }
  Connection originConnection(Wide(site), nullptr, 15000);
  Internet request(WinHttpOpenRequest(originConnection.connection.get(),L"GET",L"/api/host/live",
      nullptr,nullptr,nullptr,WINHTTP_FLAG_SECURE),WinHttpCloseHandle);
  DWORD disabled = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION;
  Network(request && WinHttpSetOption(request.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)) &&
          WinHttpSetOption(request.get(),WINHTTP_OPTION_UPGRADE_TO_WEB_SOCKET,nullptr,0));
  auto auth = Wide("Authorization: Bearer " + account.access + "\r\n");
  Network(!closed && WinHttpSendRequest(request.get(),auth.data(),static_cast<DWORD>(auth.size()),
          nullptr,0,0,0) && WinHttpReceiveResponse(request.get(),nullptr));
  DWORD status = 0, length = sizeof(status);
  Network(!closed && WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
          nullptr,&status,&length,nullptr) && status == 101);
  Internet socket(WinHttpWebSocketCompleteUpgrade(request.get(),0),WinHttpCloseHandle);
  Network(socket != nullptr);
  request.reset();
  // At most one receive and one send may be outstanding simultaneously.
  std::thread reader([this,handle=socket.get()] {
    try {
      std::string frame;
      char buffer[8192];
      while (!closed) {
        DWORD size = 0;
        WINHTTP_WEB_SOCKET_BUFFER_TYPE kind{};
        auto error = WinHttpWebSocketReceive(handle,buffer,sizeof(buffer),&size,&kind);
        if (error != NO_ERROR || (kind != WINHTTP_WEB_SOCKET_UTF8_FRAGMENT_BUFFER_TYPE &&
            kind != WINHTTP_WEB_SOCKET_UTF8_MESSAGE_BUFFER_TYPE) || frame.size() + size > 65536) break;
        frame.append(buffer,size);
        if (kind == WINHTTP_WEB_SOCKET_UTF8_MESSAGE_BUFFER_TYPE) {
          if (!Push(inbound_,received_,std::move(frame))) break;
          frame.clear();
        }
      }
    } catch (...) {}
    Close();
  });
  try {
    ULONGLONG nextCheck = 0;
    while (!closed && !account.Expired()) {
      if (GetTickCount64() >= nextCheck) {
        const auto current = RestoreAccount();
        if (current.owner != owner || current.access != account.access) break;
        nextCheck = GetTickCount64() + 500;
      }
      std::unique_lock<std::mutex> guard(lock_);
      signal_.wait_for(guard,std::chrono::milliseconds(100),[&]{return closed || !outbound_.empty();});
      if (closed || outbound_.empty()) continue;
      auto text = Pop(outbound_,sending_);
      guard.unlock();
      if (closed || WinHttpWebSocketSend(socket.get(),WINHTTP_WEB_SOCKET_UTF8_MESSAGE_BUFFER_TYPE,
          text.data(),static_cast<DWORD>(text.size())) != NO_ERROR) break;
    }
  } catch (...) {}
  Close();
  WinHttpWebSocketShutdown(socket.get(),1000,nullptr,0);
  reader.join();
}
#endif

bool Account::Expired() const { return SignedIn() && expires <= Now(); }

Account Authenticate(const std::string& email, const std::string& password, const Account* previous) {
  if (!LoginConfigured()) throw Failure{"unavailable"};
  const auto response = previous
      ? Request(L"/auth/v1/token?grant_type=refresh_token", {{"refresh_token", previous->refresh}})
      : Request(L"/auth/v1/token?grant_type=password", {{"email", email}, {"password", password}});
  auto next = Parse(response);
  if (next.Expired() || (previous && next.owner != previous->owner)) throw Failure{"auth_rejected"};
  return next;
}

void RequestMail(const std::string& action, const std::string& email, const std::string& password) {
  if (!LoginConfigured() || (action != "signup" && action != "recover")) throw Failure{"invalid"};
  Json body{{"email", email}};
  if (action == "signup") body["password"] = password;
  // Never accept an implicit session from registration.
  Request(action == "signup" ? L"/auth/v1/signup" : L"/auth/v1/recover", body, "", L"POST", false, true);
}

namespace {
Json Authorized(Account& account, const wchar_t* path, const wchar_t* verb, const Json& body,
                std::vector<uint8_t>* media = nullptr, ChatStream* chat = nullptr, size_t media_limit = 1000000, bool supabase = false) {
  if (chat) chat->Check();
  if (!account.SignedIn()) throw Failure{"unauthorized"};
  auto refresh = [&] {
    auto next = Authenticate("", "", &account);
    SaveAccount(next, account);
    account = std::move(next);
  };
  if (account.Expired()) refresh();
  try {
    return Request(path, body, account.access, verb, !supabase, false, media, media_limit, chat);
  } catch (Failure error) {
    if (std::string(error.code) != "unauthorized") throw;
    if (chat) chat->Check();
    refresh();
    return Request(path, body, account.access, verb, !supabase, false, media, media_limit, chat);
  }
}

std::string Bounded(const Json& row, const char* key, size_t limit) {
  auto value = row.value(key, "");
  if (value.find('\0') != std::string::npos) throw Failure{"failed"};
  for (size_t i = 0; i < value.size(); ++i) {
    if ((value[i] & 0xc0) != 0x80 && !limit--) { value.resize(i); break; }
  }
  return value;
}

void Tags(Card& card, const Json& item) {
  if (!item.contains("tags") || !item.at("tags").is_array()) return;
  for (const auto& entry : item.at("tags")) {
    if (card.tags.size() >= 80) break;
    if (!entry.is_string()) continue;
    auto tag = entry.get<std::string>();
    if (!tag.empty() && tag.size() <= 256 &&
        std::find(card.tags.begin(), card.tags.end(), tag) == card.tags.end()) card.tags.push_back(tag);
  }
}
}  // namespace

namespace {
bool Pinned(const std::string& id, const std::pair<std::string, int>& entry) {
#ifdef PHubLynx_SHA
#include <companion_pins.inc>
#endif
#ifdef PHUB_MEDIA_PREVIEW
#include <media_pins.inc>
#endif
#ifdef PHubStorage_SHA
#include <storage_pins.inc>
#endif
#ifdef PHubSession_SHA
#include <table_pins.inc>
#endif
  if (packages::WebMarket(id)) {
    for (const auto& game:packages::webGames)
      if (game.id==id) return entry.first==game.digest && entry.second>0;
  }
  return false;
}

std::string ReleaseSite() {
  return !site.empty() && site.back() == '/' ? site.substr(0, site.size() - 1) : site;
}

std::string MarketAsset(MarketOffer& offer) {
  const auto location = ScanLocator::Parse(offer.manifest, site);
  if (!location.build.empty()) throw Failure{"invalid"};
  auto manifest = Request(Wide(location.path).c_str(), nullptr, "", L"GET", true);
  const bool web=packages::WebMarket(offer.target);
  const auto entry = location.Entry(manifest, ReleaseSite(), false, web);
  if (manifest.at("releaseId") != offer.release || manifest.at("buildId") != offer.build ||
      packages::MarketTarget(location.app,offer.title)!=offer.target) throw Failure{"unavailable"};
  offer.digest=entry.first;
  offer.bytes=entry.second;
  offer.approval.clear();
  if (!Pinned(offer.target,entry)) {
    const auto proof=manifest.value(web ? "webApproval" : "lynxApproval",std::string());
    if (packages::MarketProject(offer.target)!=location.app ||
        !approval::Admit<approval::Cng>(offer.target,offer.release,offer.build,entry,proof,std::time(nullptr)))
      throw Failure{"unavailable"};
    offer.approval=proof;
  }
  return "/distribution/v1/apps/" + location.app + "/assets/" + offer.release + (web ? "/index.html" : "/main.lynx.bundle");
}

MarketCopy CopyState(const std::string& owner, const std::string& id, std::string* update=nullptr) {
  MarketCopy copy;
  copy.target = id;
  try {
    const auto data = ReadPackage(owner, id, copy.revision);
    if (data.empty()) return copy;
    if (data.size() > 64) {
      copy.key = data.substr(0, 64);
      copy.size = static_cast<int>(data.size() - 64);
      auto file=std::string_view(data).substr(64);
      copy.digest=Digest(std::string(file));
      copy.valid=Pinned(id,{copy.digest,copy.size});
      if (!copy.valid) {
        auto verified=approval::Resolve<approval::Cng>(id,file,std::time(nullptr));
        if (verified && verified->replacement) {
          copy.digest=verified->digest;
          copy.size=static_cast<int>(verified->script.size());
          copy.valid=true;
          if (update) update->assign(file);
        }
      }
    }
  } catch (Failure error) {
    if (copy.revision.empty() || std::string(error.code) == "busy") throw;
  }
  if (!copy.valid) copy.key = "damaged";
  return copy;
}

bool MatchesLaunch(const std::string& owner,const std::string& id,const std::pair<std::string,int>& entry) {
  const auto copy=CopyState(owner,id);
  if (copy.key.empty()) return Pinned(id,entry);
  return copy.valid && copy.digest==entry.first && copy.size==entry.second;
}

std::string EscapeCursor(const std::string& value) {
  constexpr char hex[] = "0123456789ABCDEF";
  std::string encoded;
  for (unsigned char c : value) {
    if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
        c == '-' || c == '_' || c == '.' || c == '~') encoded += static_cast<char>(c);
    else { encoded += '%'; encoded += hex[c >> 4]; encoded += hex[c & 15]; }
  }
  return encoded;
}

std::string Lower(std::string s) {
  for (auto& c : s) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c + ('a' - 'A'));
  return s;
}
}  // namespace

void OwnerRequest::Run(Account& account, const std::atomic<bool>& cancelled) {
  const auto root = ReleaseSite();
  auto fetch = [&](const std::string& path) {
    if (cancelled) throw Failure{"cancelled"};
    return Authorized(account,Wide(path).c_str(),L"GET",nullptr);
  };
  auto resolve = [](const std::string& project) {
    auto id=packages::MarketTarget(project, "");
    return packages::WebMarket(id) ? std::string() : id;
  };
  if (opening) {
    target = OpenOwner(root, selected, fetch, resolve, [&](const auto& id,const auto& entry) {
      return MatchesLaunch(account.owner,id,entry);
    });
    return;
  }
  const auto filter = Lower(query);
  for (auto& item : OwnerListings(root,fetch,resolve)) {
    if (Lower(item.title + " " + item.description).find(filter) != std::string::npos)
      rows.push_back(std::move(item));
  }
}

void ServiceTransfer::Run(Account& account) {
  if (!account.SignedIn()) throw Failure{"unauthorized"};
  if (!grant.empty() && grant != Digest(account.access)) throw Failure{"account_changed"};
  if (action == "read" || action == "save") {
    ServiceArchive(account.owner, [&](std::string& rows) {
      stamp = Digest(rows);
      if (action == "read") { origin = ReleaseSite(); content = std::move(rows); return false; }
      if (stamp != key) throw Failure{"busy"};
      rows = std::move(content);
      return true;
    });
    return;
  }
  origin = ReleaseSite();
  const std::string uuid = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
  std::string path;
  Json body = nullptr;
  size_t limit = 65536;
  if (action == "catalog" && key.size() <= 2048) {
    path = "/api/host/services?limit=20";
    if (!key.empty()) path += "&cursor=" + EscapeCursor(key);
    limit = 2097152;
  } else if (action == "resolve" && key.size() == 36 && std::regex_match(key, std::regex(uuid))) {
    path = "/api/host/services/resolve";
    body = {{"serviceId",key},{"versionRange","^1.0.0"},{"apiVersion",1},{"hostAbi","phub-service-js-v1"}};
  } else if (action == "manifest" || action == "session" || action == "file") {
    const bool file = action == "file";
    if (key.size() > 592 || !std::regex_match(key, std::regex(uuid + "/" + uuid +
          (file ? "/files/[A-Za-z0-9._/-]+" : "/manifest"))) ||
        key.find("//") != std::string::npos || key.back() == '/' ||
        std::regex_search(key, std::regex("/[.]{1,2}(/|$)"))) throw Failure{"invalid"};
    if (file) limit = 2097152;
    path = "/distribution/v1/services/" + key;
    if (action == "session") path += "?sessionServiceV1=1";
  } else throw Failure{"invalid"};
  Authorized(account,Wide(path).c_str(),body.is_null() ? L"GET" : L"POST",body,&bytes,nullptr,limit);
  if (!grant.empty() && grant != Digest(account.access)) throw Failure{"account_changed"};
  grant = Digest(account.access);
}

std::vector<MarketCopy> MarketCopies(const std::string& owner) {
  std::vector<MarketCopy> results;
  for (const auto& app : packages::market) {
    auto copy = CopyState(owner, app.id);
    if (!copy.key.empty()) results.push_back(std::move(copy));
  }
  return results;
}

bool VerifyMarketCopy(const std::string& owner, const std::string& target) noexcept {
  std::string ignored;
  return PrepareMarketLaunch(owner,target,ignored);
}

bool PrepareMarketLaunch(const std::string& owner,const std::string& target,std::string& update) noexcept {
  update.clear();
  if (!packages::Market(target)) return true;
  try {
    const auto copy = CopyState(owner, target, &update);
    return copy.key.empty() || copy.valid;
  } catch (...) { return false; }
}

std::vector<MarketOffer> BrowseMarket(const std::string& owner, const std::string& query,
                                     const std::set<std::string>& supported, const std::atomic<bool>& cancelled) {
  const auto copies = MarketCopies(owner);
  const auto filter = Lower(query);
  const auto root = ReleaseSite();
  std::vector<MarketOffer> results;
  std::set<std::string> cursors, apps;
  std::string cursor;
  int checks = 0;
  static const std::regex uuid("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
  do {
    if (cancelled) throw Failure{"cancelled"};
    auto path = Wide("/api/host/market?limit=50" + (cursor.empty() ? std::string() : "&cursor=" + EscapeCursor(cursor)));
    Json page;
    try { page = Request(path.c_str(), nullptr, "", L"GET", true); }
    catch (Failure) { return {}; } // Keep the local catalog usable offline.
    const auto& items = page.at("apps");
    if (!items.is_array() || items.size() > 50) throw Failure{"invalid"};
    for (const auto& item : items) {
      if (cancelled) throw Failure{"cancelled"};
      if (!item.is_object() || !item.contains("id") || !item.at("id").is_string() ||
          !item.contains("name") || !item.at("name").is_string() ||
          !item.contains("releaseId") || !item.at("releaseId").is_string() ||
          !item.contains("buildId") || !item.at("buildId").is_string()) continue;
      MarketOffer row;
      const auto app = item.value("id", "");
      row.release = item.value("releaseId", "");
      row.build = item.value("buildId", "");
      row.title = Bounded(item, "name", 128);
      if (item.contains("description") && item.at("description").is_string()) row.description = Bounded(item, "description", 1024);
      if (!std::regex_match(app, uuid) || !std::regex_match(row.release, uuid) ||
          !std::regex_match(row.build, uuid) || row.title.empty() ||
          Lower(row.title + " " + row.description).find(filter) == std::string::npos ||
          !apps.insert(Lower(app)).second) continue;
      row.key = Digest("market-v1|" + owner + "|" + root + "|" + app + "|" + row.release + "|" + row.build);
      const auto target = packages::MarketTarget(app,row.title);
      const bool bound = packages::MarketProject(target) != "";
      if (item.contains("manifestUrl") && item.at("manifestUrl").is_string()) row.manifest = item.at("manifestUrl").get<std::string>();
      if (row.manifest == root + "/distribution/v1/apps/" + app + "/manifest" ||
          row.manifest == root + "/distribution/v2/apps/" + app + "/manifest") row.packageUrl=row.manifest;
      if (supported.count(target) && (bound || checks < 4) &&
          (row.manifest == root + "/distribution/v1/apps/" + app + "/manifest" ||
           row.manifest == root + "/distribution/v2/apps/" + app + "/manifest")) {
        if (!bound) ++checks;
        row.target = target;
        try { MarketAsset(row); } catch (...) { row.target.clear(); }
        if (!row.target.empty() && item.contains("iconUrl") && item.at("iconUrl").is_string())
          row.icon = MarketIcon(root, app, item.at("iconUrl").get<std::string>());
        if (!row.target.empty() && item.contains("coverUrl") && item.at("coverUrl").is_string())
          row.cover = MarketIcon(root, app, item.at("coverUrl").get<std::string>(), true);
        for (const auto& copy : copies) {
          if (copy.target != row.target) continue;
          row.revision = copy.revision;
          row.installed = copy.valid && copy.key == row.key && copy.digest == row.digest;
        }
      }
      results.push_back(std::move(row));
    }
    if (!page.contains("nextCursor") || page.at("nextCursor").is_null()) break;
    cursor = page.at("nextCursor").get<std::string>();
    if (cursor.size() > 512 || cursor.find_first_not_of(" \r\n\t") == std::string::npos ||
        !cursors.insert(cursor).second || cursors.size() >= 100) throw Failure{"invalid"};
  } while (true);
  return results;
}

std::string ObtainMarket(const MarketOffer& offer, const std::atomic<bool>& cancelled) {
  auto fresh=offer;
  const auto asset = MarketAsset(fresh);
  if (fresh.approval!=offer.approval || fresh.digest!=offer.digest || fresh.bytes!=offer.bytes)
    throw Failure{"unavailable"};
  if (cancelled) throw Failure{"cancelled"};
  std::vector<uint8_t> bytes;
  if (offer.bytes<=0 || offer.bytes>16*1024*1024-4096) throw Failure{"invalid"};
  Request(Wide(asset).c_str(), nullptr, "", L"GET", true, false, &bytes, static_cast<DWORD>(offer.bytes));
  std::string data(bytes.begin(), bytes.end());
  if (offer.key.size()!=64 || data.size()!=static_cast<size_t>(offer.bytes) || Digest(data)!=offer.digest)
    throw Failure{"invalid"};
  if (!offer.approval.empty()) {
    const auto file=offer.approval+"\n"+data;
    if (approval::Unpack<approval::Cng>(offer.target,file,std::time(nullptr)).empty()) throw Failure{"invalid"};
    return offer.key+file;
  }
  return offer.key + data;
}

#ifdef PHUB_SCAN
std::string ResolveScan(const std::string& qr, Account& account) {
  const auto locator = ScanLocator::Parse(qr, site);
  const auto path = Wide(locator.path);
  bool authenticated = !locator.build.empty();
  Json manifest;
  if (!authenticated) {
    try { manifest = Request(path.c_str(), nullptr, "", L"GET", true); }
    catch (Failure error) {
      if (std::string(error.code) != "unauthorized") throw;
      authenticated = true;
    }
  }
  if (authenticated) {
    if (!account.SignedIn()) return {};
    manifest = Authorized(account, path.c_str(), L"GET", nullptr);
  }
  auto target = packages::MarketTarget(locator.app, "");
  const auto entry = locator.Entry(manifest, site, authenticated, packages::WebMarket(target));
  if (target.empty()) target=packages::MarketTarget(locator.app,"",entry.first);
  if (!target.empty() && MatchesLaunch(account.owner,target,entry)) return target;
  throw Failure{"unsupported_package"};
}
#endif

#include "rig_search.inc"

static std::wstring CustomPath(const CustomModel& endpoint) {
  const auto& url = endpoint.address;
  if (url.size() > 2048 || url.compare(0, 8, "https://") != 0 ||
      url.find_first_of("\\?#@") != std::string::npos ||
      std::any_of(url.begin(), url.end(), [](unsigned char c) { return c <= 32 || c == 127; }) ||
      endpoint.model.empty() || endpoint.model.size() > 512 ||
      std::any_of(endpoint.model.begin(), endpoint.model.end(), [](unsigned char c) { return c < 32 || c == 127; }) ||
      endpoint.key.empty() || endpoint.key.size() > 8192 ||
      std::any_of(endpoint.key.begin(), endpoint.key.end(), [](unsigned char c) { return c < 33 || c > 126; }))
    throw Failure{"invalid"};
  auto wide = Wide(url);
  URL_COMPONENTS parts{};
  parts.dwStructSize = sizeof(parts);
  parts.dwHostNameLength = parts.dwUrlPathLength = static_cast<DWORD>(-1);
  if (!WinHttpCrackUrl(wide.c_str(), 0, 0, &parts) || parts.nScheme != INTERNET_SCHEME_HTTPS ||
      !parts.dwHostNameLength || !parts.nPort || !parts.dwUrlPathLength || *parts.lpszUrlPath != L'/')
    throw Failure{"invalid"};
  return std::wstring(parts.lpszUrlPath, parts.dwUrlPathLength);
}

CustomModel CustomModel::Load(const std::string& owner) {
  auto data = CustomSettings(owner);
  if (data.empty()) return {};
  auto doc = Json::parse(data);
  CustomModel saved{doc.at("address").get<std::string>(), doc.at("model").get<std::string>(),
                    doc.at("key").get<std::string>(), doc.at("revision").get<std::string>()};
  CustomPath(saved);
  return saved;
}

void CustomModel::Save(const std::string& owner, std::string url, std::string name, std::string secret) {
  for (auto* field : {&url, &name, &secret}) {
    field->erase(0, field->find_first_not_of(" \t\r\n"));
    field->erase(field->find_last_not_of(" \t\r\n") + 1);
  }
  if (secret.empty() && url == address) secret = key;
  while (!url.empty() && url.back() == '/') url.pop_back();
  const std::string suffix = "/chat/completions";
  if (url.size() < suffix.size() || url.compare(url.size() - suffix.size(), suffix.size(), suffix))
    url += suffix;
  CustomModel next{url, name, secret, Scope()};
  CustomPath(next);
  const auto data = Json{{"address",url},{"model",name},{"key",secret},{"revision",next.revision}}.dump();
  CustomSettings(owner, &data);
  *this = std::move(next);
}

// Account resolution and inference run only on a business worker. Never pass
// an endpoint, cookie or key through a Lynx mapping or Flutter's codec.
std::vector<uint8_t> RigPost(Account account,const std::string& op,const std::string& mime,
                             std::vector<uint8_t> body,const std::atomic<bool>& cancelled,
                             const std::function<void(std::string)>& emit) {
  const bool image=op=="generate" || op=="edit";
  if ((!image && op!="chat" && op!="stream") || mime.size()>200 || mime.find_first_of("\r\n")!=mime.npos ||
      body.empty() || body.size()>(52u<<20)) throw Failure{"invalid"};
  if (cancelled || !account.SignedIn() || RestoreAccount().owner!=account.owner) throw Failure{"unauthorized"};
  const auto data=Authorized(account,L"/functions/v1/newapi-credentials",L"POST",Json::object(),nullptr,nullptr,0,true);
  auto base=data.at("baseUrl").get<std::string>();
  while(!base.empty() && base.back()=='/') base.pop_back();
  if (base.size()<3 || base.compare(base.size()-3,3,"/v1")) base+="/v1";
  base+=op=="generate"?"/images/generations":op=="edit"?"/images/edits":"/chat/completions";
  CustomModel endpoint{base,"rig",data.at("apiKey").get<std::string>(),""};
  auto path=CustomPath(endpoint);
  Connection server(Wide(base),nullptr,image?1200000:300000);
  Internet request(WinHttpOpenRequest(server.connection.get(),L"POST",path.c_str(),nullptr,nullptr,nullptr,
                                      WINHTTP_FLAG_SECURE),WinHttpCloseHandle);
  DWORD disabled=WINHTTP_DISABLE_REDIRECTS|WINHTTP_DISABLE_COOKIES|WINHTTP_DISABLE_AUTHENTICATION;
  Network(request && WinHttpSetOption(request.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)));
  const auto headers=Wide("Content-Type: "+mime+"\r\nAuthorization: Bearer "+endpoint.key+"\r\n");
  auto size=static_cast<DWORD>(body.size());
  if (cancelled || RestoreAccount().owner!=account.owner) throw Failure{"cancelled"};
  Network(WinHttpSendRequest(request.get(),headers.c_str(),static_cast<DWORD>(headers.size()),body.data(),size,size,0)
          && WinHttpReceiveResponse(request.get(),nullptr));
  DWORD status=0,length=sizeof(status);
  Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_STATUS_CODE|WINHTTP_QUERY_FLAG_NUMBER,nullptr,&status,&length,nullptr)!=FALSE);
  if (status!=200) throw Failure{status==429?"rate_limited":"model_failed"};
  std::vector<uint8_t> result;
  std::string pending;
  size_t total=0;
  for (;;) {
    char block[16384];
    DWORD count=0;
    if (cancelled) throw Failure{"cancelled"};
    Network(WinHttpReadData(request.get(),block,sizeof(block),&count)!=FALSE);
    if (!count) break;
    total+=count;
    if (total>(18u<<20)) throw Failure{"too_large"};
    if(op!="stream") { result.insert(result.end(),block,block+count); continue; }
    pending.append(block,count);
    size_t end;
    while((end=pending.find('\n'))!=pending.npos) {
      auto line=pending.substr(0,end);
      pending.erase(0,end+1);
      if (!line.empty() && line.back()=='\r') line.pop_back();
      if (line.compare(0,5,"data:")==0) emit(line+"\n\n");
    }
    if (pending.size()>(512u<<10)) throw Failure{"too_large"};
  }
  return result;
}

std::string CustomModel::Video(const std::string& raw,const std::atomic<bool>& cancelled) const {
  auto path=CustomPath(*this);
  auto body=Json::parse(raw);
  if (!body.is_object() || body.at("stream")!=false || !body.at("messages").is_array() ||
      !body.at("tools").is_array()) throw Failure{"invalid"};
  body["model"]=model;
  return Request(path.c_str(),body,"",L"POST",true,false,nullptr,0,nullptr,this,nullptr,&cancelled).dump();
}

std::string CustomModel::Send(const std::string& persona, const std::vector<Message>& history,
                              const std::string& prompt, const std::string& scene,
                              const std::atomic<bool>& cancelled, const std::function<void(std::string)>& delta, const std::string& jpeg) const {
  auto path = CustomPath(*this);
  ChatStream stream(cancelled, delta, true);
  auto body = ChatBody("", persona, history, prompt, scene, model, jpeg);
  return Request(path.c_str(), body, "", L"POST", true, false, nullptr, 0, &stream, this).get<std::string>();
}

static Json ModelCatalog(Account& account) {
  auto rows = Authorized(account, L"/rest/v1/ai_models?select=model_id,display_name,type,tags,enabled"
      L"&type=in.(chat,vision)&enabled=eq.true&order=sort_order.asc,display_name.asc",
      L"GET", nullptr, nullptr, nullptr, 0, true);
  if (!rows.is_array()) throw Failure{"failed"};
  auto& models = rows.get_ref<Json::array_t&>();
  std::stable_partition(models.begin(), models.end(), [](const Json& row) {
    return row.contains("tags") && row["tags"].is_array() &&
        std::find(row["tags"].begin(), row["tags"].end(), "recommended") != row["tags"].end();
  });
  return rows;
}

std::string CloudChat(Account& account, const std::string& model, const std::string& role, const std::string& persona,
                      const std::vector<Message>& history, const std::string& prompt, const std::string& scene,
                      const std::atomic<bool>& cancelled, const std::function<void(std::string)>& delta, const std::string& jpeg) {
  if (!LoginConfigured() || !account.SignedIn() || RestoreAccount().owner != account.owner)
    throw Failure{"unauthorized"};
  if (role != kBuiltin && !CardId(role)) throw Failure{"unauthorized"};
  struct Cached {
    std::string session, address, key, fallback;
    ULONGLONG expires = 0;
  };
  static std::mutex lock;
  static Cached cached;
  for (int attempt = 0; attempt < 2; ++attempt) {
    CustomModel endpoint;
    {
      std::lock_guard<std::mutex> guard(lock);
      if (cancelled) throw Failure{"cancelled"};
      if (cached.session != account.access || cached.expires <= GetTickCount64() || account.Expired()) {
        cached = {};
        const auto data = Authorized(account, L"/functions/v1/newapi-credentials", L"POST",
                                     Json::object(), nullptr, nullptr, 0, true);
        auto base = data.at("baseUrl").get<std::string>();
        while (!base.empty() && base.back() == '/') base.pop_back();
        if (base.size() < 3 || base.compare(base.size() - 3, 3, "/v1")) base += "/v1";
        cached = {account.access, base + "/chat/completions", data.at("apiKey").get<std::string>(), "", GetTickCount64() + 300000};
      }
      if (model.empty() && cached.fallback.empty()) {
        auto rows = ModelCatalog(account);
        if (rows.empty()) throw Failure{"unavailable"};
        cached.fallback = rows.front().at("model_id").get<std::string>();
      }
      endpoint = {cached.address, model.empty() ? cached.fallback : model, cached.key, ""};
    }
    if (cancelled || RestoreAccount().owner != account.owner) throw Failure{"cancelled"};
    try {
      return endpoint.Send(persona, history, prompt, scene, cancelled, delta, jpeg);
    } catch (Failure error) {
      if (std::string(error.code) != "model_auth") throw;
      std::lock_guard<std::mutex> guard(lock);
      if (cached.session == account.access && cached.key == endpoint.key) cached = {};
    }
  }
  throw Failure{"model_auth"};
}

std::vector<uint8_t> RoleModelPackage(Account& account, const Card& card) {
  if (!account.SignedIn() || !CardId(card.id) || card.model_hash.empty()) throw Failure{"invalid"};
  auto path = Wide("/api/host/characters/"+card.id+"/avatar?sha256="+card.model_hash);
  std::vector<uint8_t> bytes;
  Authorized(account,path.c_str(),L"GET",nullptr,&bytes,nullptr,67108864);
  if (bytes.size()<22 || Digest(std::string(bytes.begin(),bytes.end())) != card.model_hash) throw Failure{"failed"};
  return bytes;
}

std::vector<uint8_t> RoleMedia(Account& account, const Card& card, bool install, bool offline) {
  if (!account.SignedIn() || !CardId(card.id)) throw Failure{"unauthorized"};
  if (install && !card.portrait.empty()) {
    auto photo = Portrait(card.id, card.portrait, account.owner, false);
    WriteMedia(MediaKey(account.owner, card.id, card.portrait), std::string(photo.begin(), photo.end()));
  }
  const auto& hash = card.voice_hash;
  if (hash.empty() && install) return {};
  if (hash.size() != 64 || hash.find_first_not_of("0123456789abcdef") != std::string::npos)
    throw Failure{"invalid"};
  auto key = MediaKey(account.owner, card.id, hash);
  auto bytes = Cached(key, hash, 1000000);
  if (bytes.empty()) {
    if (offline) throw Failure{"unavailable"};
    auto path = Wide("/api/host/characters/" + card.id + "/reference?sha256=" + hash);
    std::vector<uint8_t> media;
    Authorized(account, path.c_str(), L"GET", nullptr, &media);
    bytes.assign(media.begin(), media.end());
    if (bytes.empty() || Digest(bytes) != hash) throw Failure{"invalid"};
  }
  const auto row = Json::parse(bytes);
  const auto text = Wide(row.at("text").get<std::string>());
  const auto encoded = row.at("pcm").get<std::string>();
  if (text.find_first_not_of(L" \t\r\n") == std::wstring::npos || text.size() > 300 ||
      encoded.empty() || encoded.size() > 960000 || encoded.size() % 4 ||
      encoded.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=") != std::string::npos)
    throw Failure{"invalid"};
  DWORD size = 720000;
  std::vector<uint8_t> pcm(size);
  if (!CryptStringToBinaryA(encoded.c_str(), static_cast<DWORD>(encoded.size()),
                            CRYPT_STRING_BASE64 | CRYPT_STRING_STRICT, pcm.data(), &size, nullptr, nullptr) ||
      size < 48000 || size > 720000 || size % 2) throw Failure{"invalid"};
  pcm.resize(size);
  if (install) WriteMedia(key, bytes);
  return pcm;
}

void Directory::Fetch(Account& account, const std::string& action, const std::string& id, bool enabled) {
  const bool listing = action == "list";
  const bool signed_in = account.SignedIn();
  std::vector<std::string> ids;
  if (listing) {
    if (!cursor.empty() && !CardId(cursor)) throw Failure{"invalid"};
    auto path = Wide(std::string("/api/host/characters") + (signed_in ? "" : "/catalog") +
                     "?limit=20" + (cursor.empty() ? "" : "&cursor=" + cursor));
    const auto data = signed_in ? Authorized(account, path.c_str(), L"GET", nullptr)
                                : Request(path.c_str(), nullptr, "", L"GET", true);
    const auto& rows = data.at("characters");
    if (!rows.is_array() || rows.size() > 20) throw Failure{"failed"};
    for (const auto& row : rows) {
      Card card;
      card.id = row.at("id").get<std::string>();
      if (card.id == kBuiltin) continue;
      card.name = Bounded(row, "name", 120);
      card.portrait = row.value("portraitHash", "");
      card.voice_hash = row.value("voiceHash", "");
      if (row.contains("avatar") && !row.at("avatar").is_null()) {
        const auto& spec = row.at("avatar");
        card.model_hash = spec.at("sha256").get<std::string>();
        card.scale = spec.at("scale").get<double>();
        card.motion = spec.at("motion").get<double>();
        card.x = spec.at("x").get<double>();
        card.y = spec.at("y").get<double>();
        if (card.model_hash.size()!=64 || card.model_hash.find_first_not_of("0123456789abcdef")!=std::string::npos ||
            !(card.scale>=.55 && card.scale<=1.65 && card.motion>=.25 && card.motion<=1 &&
              card.x>=0 && card.x<=1 && card.y>=0 && card.y<=1)) throw Failure{"failed"};
      }
      if (!CardId(card.id) || card.name.empty()) throw Failure{"failed"};
      card.description = Bounded(row, "description", 8000);
      card.persona = Bounded(row, "persona", 8000);
      card.greeting = Bounded(row, "greeting", 8000);
      Tags(card, row);
      ids.push_back(card.id);
      cards.erase(std::remove_if(cards.begin(), cards.end(), [&](const Card& c) { return c.id == card.id; }), cards.end());
      cards.push_back(std::move(card));
    }
    cursor = data.contains("nextCursor") && data.at("nextCursor").is_string() ? data.at("nextCursor").get<std::string>() : "";
    if (!cursor.empty() && !CardId(cursor)) throw Failure{"failed"};
    if (ids.empty()) return;
    try {
      std::string query = "/api/host/catalog/labels?kind=role";
      for (const auto& key : ids) query += "&id=" + key;
      const auto labels = Request(Wide(query).c_str(), nullptr, "", L"GET", true);
      for (const auto& item : labels.at("items"))
        for (auto& card : cards) if (card.id == item.at("target_id")) Tags(card, item);
    } catch (...) { partial = true; }
    if (!signed_in) return;
  } else {
    if (!signed_in || (action != "like" && action != "favorite") ||
        std::none_of(cards.begin(), cards.end(), [&](const Card& c) { return c.id == id; })) throw Failure{"invalid"};
    ids.push_back(id);
  }
  try {
    Json body{{"kind", "role"}, {"ids", ids}};
    if (!listing) { body["action"] = action; body["enabled"] = enabled; }
    const auto response = Authorized(account, L"/api/host/catalog/reactions", L"POST", body);
    bool found = false;
    for (const auto& item : response.at("items")) {
      for (auto& card : cards) {
        if (card.id != item.at("id") || std::find(ids.begin(), ids.end(), card.id) == ids.end()) continue;
        card.liked = item.at("liked").get<bool>();
        card.favorite = item.at("favorite").get<bool>();
        card.likes = item.at("likes").get<int64_t>();
        found = true;
      }
    }
    if (!listing && !found) throw Failure{"failed"};
  } catch (Failure err) {
    if (!listing || std::string(err.code) == "auth_rejected" || std::string(err.code) == "account_changed") throw;
    partial = true;
  } catch (...) {
    if (!listing) throw;
    partial = true;
  }
}

void AccountPage::Run(Account& account) {
  if (page == "profile.network") {
    if (!CatalogConfigured()) throw Failure{"unavailable"};
    const auto candidate = ProxyAddress(name);
    try {
      Request(L"/workspace", nullptr, "", L"HEAD", true, true, nullptr, 0, nullptr, nullptr, &candidate);
      tested = true;
    } catch (...) { tested = false; }
    return;
  }
  if (!account.SignedIn()) throw Failure{"unauthorized"};
  if (page == "profile.model") {
    const auto rows = ModelCatalog(account);
    if (!rows.is_array()) throw Failure{"failed"};
    std::set<std::string> seen;
    for (const auto& row : rows) {
      if (!row.is_object() || (row.value("type", "") != "chat" && row.value("type", "") != "vision") || !row.value("enabled", true)) continue;
      auto id = row.value("model_id", "");
      if (id.size() > 512 || id.find_first_not_of(" \t\r\n") == std::string::npos || !seen.insert(id).second) continue;
      auto label = row.value("display_name", "");
      models.emplace_back(id, label.empty() || label.size() > 800 ? id : label);
    }
    return;
  }
  auto fetch = [&](const wchar_t* path, const wchar_t* verb, const Json& body) {
    auto result = Authorized(account, path, verb, body);
    if (result.value("id", "") != account.id) throw Failure{"account_changed"};
    return result;
  };
  if (page == "profile.profile") {
    Json patch = nullptr;
    if (action == "save") {
      if (version.empty() || version.size() > 128 || Wide(name).size() > 40 || Wide(bio).size() > 200)
        throw Failure{"invalid"};
      patch = {{"id", account.id}, {"updated_at", version}, {"display_name", name}, {"bio", bio}};
      if (remove) patch["avatar_url"] = "";
      else if (!avatar.empty()) patch["avatar_url"] = avatar;
    } else if (action != "read") throw Failure{"invalid"};
    const auto row = fetch(L"/api/profile", patch.is_null() ? L"GET" : L"PATCH", patch);
    version = row.at("updated_at").get<std::string>();
    auto field = [&](const char* key) {
      return row.contains(key) && row.at(key).is_string() ? row.at(key).get<std::string>() : std::string();
    };
    name = field("display_name");
    bio = field("bio");
    avatar = field("avatar_url");
    has_photo = !avatar.empty();
    return;
  }
  if (page != "profile.redeem") throw Failure{"invalid"};
  Json row;
  if (action == "redeem") {
    if (code.empty() || code.size() > 128) throw Failure{"invalid"};
    row = fetch(L"/api/credits", L"POST", Json{{"id", account.id}, {"code", code}});
    if (!row.value("redeemed", false)) throw Failure{"invalid_code"};
    redeemed = true;
  } else if (action != "read") throw Failure{"invalid"};
  if (!row.contains("points") || row.at("points").is_null()) {
    try { row = fetch(L"/api/credits", L"GET", nullptr); }
    catch (...) {
      // The server already confirmed redemption. Do not resubmit the code.
      if (redeemed) return;
      throw;
    }
  }
  if (!row.at("points").is_number()) throw Failure{"failed"};
  std::ostringstream formatted;
  formatted << std::fixed << std::setprecision(4) << row.at("points").get<double>();
  balance = formatted.str();
  while (!balance.empty() && balance.back() == '0') balance.pop_back();
  if (!balance.empty() && balance.back() == '.') balance.pop_back();
}

void Revoke(const Account& account) noexcept {
  try { Request(L"/auth/v1/logout?scope=local", Json::object(), account.access, L"POST", false, true); } catch (...) {}
}

Account RestoreAccount() {
  if (!LoginConfigured()) return {};
  auto text = ReadSession();
  if (text.empty()) return {};
  auto value = Json::parse(text, nullptr, false);
  if (!value.is_object() || value.value("realm", "") != Owner("")) return {};
  Account account{value.at("owner").get<std::string>(), value.at("name").get<std::string>(),
                  value.at("access").get<std::string>(), value.at("refresh").get<std::string>(),
                  value.at("expires").get<long long>(), value.at("id").get<std::string>(), value.value("email", "")};
  if (account.owner != Owner(account.id) || account.owner.size() != 64 || account.owner.find_first_not_of("0123456789abcdef") != std::string::npos ||
      !Token(account.access) || !Token(account.refresh)) throw Failure{"failed"};
  return account;
}

void SaveAccount(const Account& next, const Account& expected) {
  std::string text;
  if (next.SignedIn()) {
    text = Json{{"realm", Owner("")}, {"owner", next.owner}, {"name", next.name},
                {"id", next.id}, {"email", next.email}, {"access", next.access}, {"refresh", next.refresh}, {"expires", next.expires}}.dump();
  }
  ReplaceSession(text, [&] {
    const auto current = RestoreAccount();
    return current.owner == expected.owner && current.refresh == expected.refresh;
  });
}
}  // namespace phub::local
