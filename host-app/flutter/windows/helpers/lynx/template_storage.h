#pragma once
#include "../web_store.h"
#include "storage_schema.h"
#include <shlobj.h>
#include <winhttp.h>
#include <nlohmann/json.hpp>
#include <algorithm>
#include <atomic>
#include <memory>
#include <stdexcept>

namespace phub::lynx_host {
// This helper has one verified app and one owner for its entire lifetime.
// Never accept an app ID, path or owner from JavaScript.
class TemplateStorage {
  using Json = nlohmann::json;
  static constexpr size_t capacity = 256 * 1024;
  std::unique_ptr<web::Store> store;
  std::wstring lockFile;
  std::atomic<bool> granted{false};
  std::atomic<bool> asking{false};

  static std::wstring Wide(const std::string& value) {
    if (value.empty()) return {};
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value.data(), static_cast<int>(value.size()), nullptr, 0);
    if (!n) throw std::runtime_error("encoding");
    std::wstring text(n, L'\0');
    if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value.data(), static_cast<int>(value.size()), text.data(), n) != n)
      throw std::runtime_error("encoding");
    return text;
  }
  static bool Address(const Json& value) {
    if (!value.is_string()) return false;
    auto text = Wide(value.get<std::string>());
    if (text.empty() || text.find_first_of(L"?#\\") != std::wstring::npos ||
        std::any_of(text.begin(), text.end(), [](wchar_t c) { return c <= 32 || c == 127; })) return false;
    URL_COMPONENTS parts{};
    parts.dwStructSize = sizeof(parts);
    parts.dwHostNameLength = parts.dwUserNameLength = parts.dwPasswordLength = static_cast<DWORD>(-1);
    if (!WinHttpCrackUrl(text.c_str(), static_cast<DWORD>(text.size()), 0, &parts) ||
        (parts.nScheme != INTERNET_SCHEME_HTTP && parts.nScheme != INTERNET_SCHEME_HTTPS) ||
        !parts.dwHostNameLength || parts.dwUserNameLength || parts.dwPasswordLength) return false;
    const auto scheme = text.find(L"://");
    if (scheme == std::wstring::npos) return false;
    const auto authority = text.substr(scheme + 3, text.find(L'/', scheme + 3) - (scheme + 3));
    return !authority.empty() && authority.find(L'@') == std::wstring::npos;
  }
  packages::StoragePolicy policy{};
  bool Allowed(const std::string& key, const std::string& value) const {
#ifdef PHUB_IMPORTED
    return !key.empty() && value.size()<=65536;
#else
    return StorageValueAllowed(policy, key, value, Address);
#endif
  }
  static bool Key(const std::string& key) {
    return !key.empty() && Wide(key).size() <= 128 &&
           std::none_of(key.begin(), key.end(), [](unsigned char c) { return c < 32 || c == 127; });
  }
  size_t Size(const Json& data) const {
    if (!data.is_object() || data.size() > 256) return capacity + 1;
    size_t bytes = 0;
    for (const auto& [key, value] : data.items()) {
      if (!Key(key) || !value.is_string()) return capacity + 1;
      auto text = value.get<std::string>();
      if (!Allowed(key, text)) return capacity + 1;
      bytes += 3 + Wide(key).size() + text.size();
    }
    return bytes;
  }
  static bool Active(HWND hwnd) {
    return hwnd && IsWindowVisible(hwnd) && !IsIconic(hwnd) && GetForegroundWindow() == hwnd;
  }

 public:
  void Bind(const packages::StoragePolicy& entry) { policy = entry; }
  bool Init(std::wstring owner = L"") {
#ifdef PHUB_IMPORTED
    if (!policy.app.id || !web::ValidOwner(owner)) return false;
#elif defined(PHUB_MEDIA_PREVIEW)
    if (!policy.app.id || !web::ValidOwner(owner)) return false;
    granted = true; // Flutter confirms local search history with the window grant.
#else
    if (!policy.app.id || !web::ReadOwner(owner)) return false;
#endif
    PWSTR local = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData, KF_FLAG_CREATE, nullptr, &local)))
      return false;
    const std::wstring base = std::wstring(local) + L"\\PHub";
    CoTaskMemFree(local);
    if (!web::Directory(base)) return false;
    const auto id=Wide(policy.app.id);
    store = std::make_unique<web::Store>(base, owner, id);
    lockFile = base + L"\\Lynx-v1\\" + owner + L"\\" + id + L".lock";
    return true;
  }
  void Revoke() { granted = false; }
  static std::string Error(const char* code) {
    return Json{{"ok", false}, {"error", {{"code", code}, {"message", "本地存储操作未完成"}}}}.dump();
  }
  std::string Invoke(HWND hwnd, const std::string& method, const std::vector<std::string>& args) {
    if (!store || !Active(hwnd)) return Error("consent_required");
    if (method == "showPermissions") {
#ifndef PHUB_MEDIA_PREVIEW
      if (asking.exchange(true)) return Error("busy");
      bool revoke = granted.load();
      auto question = revoke ? L"撤销当前窗口的本地存储权限？已保存的内容会保留。" :
        L"允许此小程序在本机保存数据？只有当前账号下的此小程序能够读取。关闭窗口后需要重新授权。";
      int result = MessageBoxW(hwnd, question, policy.app.caption, MB_YESNO | MB_DEFBUTTON2 | MB_ICONQUESTION);
      asking = false;
      if (!Active(hwnd)) return Error("closed");
      if (result == IDYES) granted = !revoke;
#endif
      return Json{{"ok", true}, {"declared", {{"storage", true}}}, {"granted", {{"storage", granted.load()}}}}.dump();
    }
    if (!granted) return Error("consent_required");
    bool get = method == "storageGet", set = method == "storageSet", remove = method == "storageRemove";
    bool clear = method == "storageClear", info = method == "storageInfo";
    if (!get && !set && !remove && !clear && !info) return Error("unavailable");
    if (args.size() != (set ? 2u : get || remove ? 1u : 0u)) return Error("invalid_argument");
    const std::string key = args.empty() ? "" : args.front();
    if ((get || set || remove) && !Key(key)) return Error("invalid_key");
    if (set && args[1].size() > 65536) return Error("value_too_large");
    if (set && !Allowed(key, args[1])) return Error("invalid_value");
    if (!store->Prepare()) return Error("storage_error");
    web::Handle lock(CreateFileW(lockFile.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_ALWAYS,
                                 FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    if (lock.Get() == INVALID_HANDLE_VALUE) return Error("storage_error");
    Json data = Json::object();
    if (!clear) {
      std::string raw;
      if (!store->Read(raw)) return Error("storage_error");
      data = Json::from_cbor(raw.begin(), raw.end(), true, false);
      if (Size(data) > capacity || !granted || !Active(hwnd)) return Error("storage_error");
    }
    Json reply{{"ok", true}};
    if (!clear && !info) reply["key"] = key;
    if (get) reply["value"] = data.contains(key) ? data.at(key) : Json(nullptr);
    if (info) {
      std::vector<std::string> keys;
      for (auto it = data.begin(); it != data.end(); ++it) keys.push_back(it.key());
      std::sort(keys.begin(), keys.end(), [](const auto& a, const auto& b) { return Wide(a) < Wide(b); });
      reply["keys"] = keys;
      reply["currentSize"] = (Size(data) + 1023) / 1024;
      reply["limitSize"] = capacity / 1024;
    }
    if (set) data[key] = args[1];
    if (remove) reply["removed"] = data.erase(key) != 0;
    if (set || clear || remove) {
      if (Size(data) > capacity) return Error("storage_full");
      const auto encoded = Json::to_cbor(data);
      if (!granted || !Active(hwnd) || !store->Save(std::string(encoded.begin(), encoded.end()))) return Error("storage_error");
    }
    return reply.dump();
  }
};
}  // namespace phub::lynx_host
