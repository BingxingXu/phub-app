#include "http.h"
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <winhttp.h>
#include <wincrypt.h>
#include <bcrypt.h>
#include <array>
#include <memory>
#include <vector>

#ifndef WINHTTP_OPTION_RESOLUTION_HOSTNAME
// Windows SDK winhttp.h. Older runtimes must reject this option and fail closed.
#define WINHTTP_OPTION_RESOLUTION_HOSTNAME 165
#endif

namespace phub::media {
namespace {
using Internet = std::unique_ptr<void, decltype(&WinHttpCloseHandle)>;
constexpr auto store = L"Software\\PHub\\Host\\GroupSessions\\v1";
constexpr auto storage_error = "storage_error";
std::wstring Wide(const std::string& s) { return std::wstring(s.begin(), s.end()); }
void Success(bool ok) { Require(ok, "network_error"); }
std::string Hex(const unsigned char* bytes, size_t size) {
  static constexpr char chars[] = "0123456789abcdef";
  std::string out;
  for (size_t i=0; i < size; ++i) {
    out += chars[bytes[i] >> 4];
    out += chars[bytes[i] & 15];
  }
  return out;
}
std::wstring Key(const std::string& s) {
  std::array<unsigned char,32> digest{};
  BCRYPT_ALG_HANDLE alg = nullptr;
  Require(BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) == 0, storage_error);
  auto status = BCryptHash(alg, nullptr, 0, reinterpret_cast<PUCHAR>(const_cast<char*>(s.data())),
                           static_cast<ULONG>(s.size()), digest.data(), static_cast<ULONG>(digest.size()));
  BCryptCloseAlgorithmProvider(alg, 0);
  Require(status == 0, storage_error);
  return Wide(Hex(digest.data(), digest.size()));
}
std::string Protect(const std::string& key, const std::string& data, bool encrypt) {
  auto blob = [](const std::string& s) {
    return DATA_BLOB{static_cast<DWORD>(s.size()), reinterpret_cast<BYTE*>(const_cast<char*>(s.data()))};
  };
  auto entropy = blob(key), in = blob(data);
  DATA_BLOB out{};
  BOOL ok = encrypt ? CryptProtectData(&in, nullptr, &entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &out)
                    : CryptUnprotectData(&in, nullptr, &entropy, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &out);
  Require(ok, storage_error);
  std::unique_ptr<void, decltype(&LocalFree)> buffer(out.pbData, LocalFree);
  std::string result(reinterpret_cast<const char*>(out.pbData), out.cbData);
  SecureZeroMemory(out.pbData, out.cbData);
  return result;
}
// Only a single validated IP is handed to WinHTTP for resolution. TLS SNI and
// certificate checks still use the original DNS name, never the numeric address.
std::wstring Resolve(const std::string& host) {
  struct Wsa {
    Wsa() { WSADATA info{}; Success(WSAStartup(MAKEWORD(2,2), &info)==0); }
    ~Wsa() { WSACleanup(); }
  };
  static Wsa wsa;
  ADDRINFOW hints{};
  hints.ai_family = AF_INET;
  hints.ai_socktype = SOCK_STREAM;
  ADDRINFOW* list = nullptr;
  Success(GetAddrInfoW(Wide(host).c_str(), nullptr, &hints, &list) == 0);
  std::unique_ptr<ADDRINFOW, decltype(&FreeAddrInfoW)> answers(list, FreeAddrInfoW);
  std::wstring ip;
  for (auto a = list; a; a = a->ai_next) {
    Require(a->ai_family == AF_INET && a->ai_addrlen >= sizeof(sockaddr_in), "blocked_address");
    auto address = reinterpret_cast<const sockaddr_in*>(a->ai_addr)->sin_addr;
    Require(PublicV4(ntohl(address.s_addr)), "blocked_address");
    wchar_t address_string[INET_ADDRSTRLEN]{};
    Success(InetNtopW(AF_INET, &address, address_string, INET_ADDRSTRLEN) != nullptr);
    if (ip.empty()) ip = address_string;
  }
  Require(!ip.empty(), "blocked_address");
  return ip;
}
std::string Query(HINTERNET request, DWORD header, DWORD& index) {
  std::array<wchar_t,8192> buffer{};
  DWORD n = static_cast<DWORD>(sizeof(buffer));
  if (!WinHttpQueryHeaders(request, header, nullptr, buffer.data(), &n, &index)) {
    if (GetLastError() == ERROR_WINHTTP_HEADER_NOT_FOUND) return {};
    throw Denied{"invalid_response"};
  }
  std::string out;
  for (size_t i=0; i < n/sizeof(wchar_t); ++i) {
    Require(buffer[i] >= 32 && buffer[i] < 127, "invalid_response");
    out += static_cast<char>(buffer[i]);
  }
  return out;
}
}  // namespace

std::string NewHandle() {
  std::array<unsigned char, 20> id{};
  Require(BCryptGenRandom(nullptr, id.data(), static_cast<ULONG>(id.size()),
                          BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0, "internal");
  return "ng:" + Hex(id.data(), id.size());
}
void WithSecretLock(const std::string& key, const Guard& critical) {
  auto name = L"Local\\PHubHostCookie-" + Key(key);
  std::unique_ptr<void, decltype(&CloseHandle)> lock(CreateMutexW(nullptr,FALSE,name.c_str()),CloseHandle);
  Require(bool(lock),storage_error);
  auto state=WaitForSingleObject(lock.get(),5000);
  Require(state==WAIT_OBJECT_0 || state==WAIT_ABANDONED,storage_error);
  try { critical(); }
  catch (...) { ReleaseMutex(lock.get()); throw; }
  ReleaseMutex(lock.get());
}
std::string ReadSecret(const std::string& key) {
  auto name = Key(key);
  DWORD n = 0;
  auto status = RegGetValueW(HKEY_CURRENT_USER, store, name.c_str(), RRF_RT_REG_BINARY, nullptr, nullptr, &n);
  if (status == ERROR_FILE_NOT_FOUND || status == ERROR_PATH_NOT_FOUND) return {};
  Require(status == ERROR_SUCCESS && n && n <= 512 * 1024, storage_error);
  std::string data(n, '\0');
  Require(RegGetValueW(HKEY_CURRENT_USER, store, name.c_str(), RRF_RT_REG_BINARY, nullptr, data.data(), &n)
          == ERROR_SUCCESS, storage_error);
  data.resize(n);
  return Protect(key, data, false);
}
void WriteSecret(const std::string& key, const std::string& contents) {
  auto data = Protect(key, contents, true);
  Require(data.size() <= 512 * 1024 && RegSetKeyValueW(HKEY_CURRENT_USER, store, Key(key).c_str(), REG_BINARY,
          data.data(), static_cast<DWORD>(data.size())) == ERROR_SUCCESS, storage_error);
}
void EraseSecret(const std::string& key) {
  auto s = RegDeleteKeyValueW(HKEY_CURRENT_USER, store, Key(key).c_str());
  Require(s == ERROR_SUCCESS || s == ERROR_FILE_NOT_FOUND || s == ERROR_PATH_NOT_FOUND, storage_error);
}

Response Send(const Request& r, const Guard& check) {
  check();
  auto ip = Resolve(r.url.host);
  Internet session(WinHttpOpen(L"PHub/1", WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, 0), WinHttpCloseHandle);
  Success(session && WinHttpSetTimeouts(session.get(), 5000, 5000, 10000, 10000));
  Internet connection(WinHttpConnect(session.get(), Wide(r.url.host).c_str(), INTERNET_DEFAULT_HTTPS_PORT, 0),
                      WinHttpCloseHandle);
  Success(bool(connection));
  Internet request(WinHttpOpenRequest(connection.get(), Wide(r.method).c_str(), Wide(r.url.target).c_str(),
                    nullptr, nullptr, nullptr, WINHTTP_FLAG_SECURE | WINHTTP_FLAG_ESCAPE_DISABLE), WinHttpCloseHandle);
  Success(bool(request));
  DWORD flags = WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_AUTHENTICATION |
                WINHTTP_DISABLE_KEEP_ALIVE;
  Success(WinHttpSetOption(request.get(), WINHTTP_OPTION_DISABLE_FEATURE, &flags, sizeof(flags)));
  Require(WinHttpSetOption(request.get(), WINHTTP_OPTION_RESOLUTION_HOSTNAME, ip.data(),
          static_cast<DWORD>((ip.size()+1)*sizeof(wchar_t))), "unavailable");
  for (const auto& [key,value] : r.headers) {
    auto header = Wide(key + ": " + value);
    Success(WinHttpAddRequestHeaders(request.get(), header.c_str(), static_cast<DWORD>(header.size()),
                                      WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE));
  }
  auto n = static_cast<DWORD>(r.body.size());
  check();
  Success(WinHttpSendRequest(request.get(), nullptr, 0, n ? const_cast<char*>(r.body.data()) : nullptr, n, n, 0));
  Success(WinHttpReceiveResponse(request.get(), nullptr));
  check();
  Response response{};
  DWORD code{}, size = sizeof(code), index=0;
  Success(WinHttpQueryHeaders(request.get(), WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                               nullptr, &code, &size, nullptr));
  response.status = static_cast<int>(code);
  response.contentType = Query(request.get(), WINHTTP_QUERY_CONTENT_TYPE, index);
  index = 0;
  if (code >= 300 && code < 400) {
    response.location = Query(request.get(), WINHTTP_QUERY_LOCATION, index);
    return response;
  }
  if (code == 206) response.range = Query(request.get(), WINHTTP_QUERY_CONTENT_RANGE, index);
  index = 0;
  for (;;) {
    auto cookie = Query(request.get(), WINHTTP_QUERY_SET_COOKIE, index);
    if (cookie.empty()) break;
    Require(response.cookies.size() < 32, "invalid_response");
    response.cookies.push_back(std::move(cookie));
  }
  std::array<char,16384> buf{};
  while (true) {
    check();
    DWORD read = 0;
    Success(WinHttpReadData(request.get(), buf.data(), static_cast<DWORD>(buf.size()), &read));
    if (!read) break;
    Require(response.body.size()+read <= r.max_bytes, "response_too_large");
    response.body.append(buf.data(), read);
  }
  check();
  return response;
}
}  // namespace phub::media
