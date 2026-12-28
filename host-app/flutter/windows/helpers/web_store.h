#pragma once
#include <windows.h>
#include <string>
#include <cwchar>
#include "web_session.h"

namespace phub::web {
class Handle {
 public:
  explicit Handle(HANDLE value = INVALID_HANDLE_VALUE) : value_(value) {}
  ~Handle() { Close(); }
  Handle(const Handle&) = delete;
  Handle& operator=(const Handle&) = delete;
  HANDLE Get() const { return value_; }
  bool Close() {
    if (value_ == INVALID_HANDLE_VALUE) return true;
    bool success = CloseHandle(value_) != FALSE;
    value_ = INVALID_HANDLE_VALUE;
    return success;
  }

 private:
  HANDLE value_;
};

inline bool Directory(const std::wstring& path) {
  if (!CreateDirectoryW(path.c_str(), nullptr) && GetLastError() != ERROR_ALREADY_EXISTS) return false;
  DWORD attributes = GetFileAttributesW(path.c_str());
  return attributes != INVALID_FILE_ATTRIBUTES && (attributes & FILE_ATTRIBUTE_DIRECTORY) &&
         !(attributes & FILE_ATTRIBUTE_REPARSE_POINT);
}

// Only a bounded native owner identifier may select a profile. Keep the
// historical directory for a helper launched without an account.
inline bool ValidOwner(const std::wstring& owner) {
  return owner == L"windows-guest-v1" ||
         (owner.size() == 64 && owner.find_first_not_of(L"0123456789abcdef") == std::wstring::npos);
}

inline bool ReadOwner(std::wstring& owner, std::string* selection = nullptr) {
  owner = L"windows-guest-v1";
  wchar_t value[32]{};
  SetLastError(ERROR_SUCCESS);
  const DWORD length = GetEnvironmentVariableW(L"PHUB_OWNER_PIPE", value, 32);
  if (length == 0 && GetLastError() != ERROR_ENVVAR_NOT_FOUND) return false;
  if (selection && !length) return false;
  if (length) {
    if (length >= 32) return false;
    wchar_t* end = nullptr;
    const auto raw = std::wcstoull(value, &end, 10);
    if (!raw || !end || *end) return false;
    Handle input(reinterpret_cast<HANDLE>(static_cast<uintptr_t>(raw)));
    char bytes[64];
    DWORD n = 0;
    if (GetFileType(input.Get()) != FILE_TYPE_PIPE ||
        !ReadFile(input.Get(), bytes, sizeof(bytes), &n, nullptr) || n != sizeof(bytes)) return false;
    owner.assign(bytes, bytes + n);
    if (selection) {
      if (owner == std::wstring(64,L'-')) owner = L"windows-guest-v1";
      char version[32];
      if (!ReadFile(input.Get(),version,sizeof(version),&n,nullptr) || n != sizeof(version)) return false;
      selection->assign(version,sizeof(version));
      if (*selection == std::string(32,'-')) selection->clear();
      if (selection->find_first_not_of("0123456789abcdef") != std::string::npos) return false;
    }
    if (!ValidOwner(owner)) return false;
    SetEnvironmentVariableW(L"PHUB_OWNER_PIPE", nullptr);
  }
  return true;
}

class Store {
 public:

  enum class Format { Web, Lynx };
  Store(const std::wstring& root, const std::wstring& owner, const std::wstring& package,
        Format format = Format::Lynx)
      : folder_(ValidOwner(owner) && !package.empty() && package.size()<=64 &&
                package.find_first_not_of(L"abcdefghijklmnopqrstuvwxyz0123456789-")==package.npos ?
                root + (format == Format::Web ? L"\\GameSaves\\" : L"\\Lynx-v1\\") + owner : L""),
        path_(folder_ + L"\\" + package + (format == Format::Web ? L".json" : L".cbor")),
        limit_(format == Format::Web ? kMaxSave : 1024 * 1024), web_(format == Format::Web) {}

  bool Prepare() const {
    return !folder_.empty() && Directory(folder_.substr(0, folder_.rfind(L'\\'))) && Directory(folder_);
  }

  bool Read(std::string& saved) const {
    if (!Prepare()) return false;
    Handle file(CreateFileW(path_.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                            FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    if (file.Get() == INVALID_HANDLE_VALUE) {
      if (GetLastError() != ERROR_FILE_NOT_FOUND) return false;
      saved = web_ ? "{}" : "\xA0";
      return true;
    }
    BY_HANDLE_FILE_INFORMATION info{};
    if (!GetFileInformationByHandle(file.Get(), &info) ||
        info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY) ||
        info.nNumberOfLinks != 1 || info.nFileSizeHigh || !info.nFileSizeLow ||
        info.nFileSizeLow > limit_) return false;
    saved.resize(info.nFileSizeLow);
    DWORD read = 0;
    return ReadFile(file.Get(), saved.data(), info.nFileSizeLow, &read, nullptr) && read == info.nFileSizeLow;
  }

  bool Save(const std::string& bytes) const {
    if (folder_.empty() || bytes.empty() || bytes.size() > limit_ || !Prepare()) return false;
    const auto tmp = path_ + L"." + std::to_wstring(GetCurrentProcessId()) + L".tmp";
    Handle file(CreateFileW(tmp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW,
                            FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    if (file.Get() == INVALID_HANDLE_VALUE) return false;
    DWORD count = 0;
    const bool ok = WriteFile(file.Get(), bytes.data(), static_cast<DWORD>(bytes.size()), &count, nullptr) &&
                    count == bytes.size() && FlushFileBuffers(file.Get());
    if (file.Close() && ok &&
        MoveFileExW(tmp.c_str(), path_.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) return true;
    DeleteFileW(tmp.c_str());
    return false;
  }

 private:
  std::wstring folder_, path_;
  size_t limit_;
  bool web_;
};
}  // namespace phub::web
