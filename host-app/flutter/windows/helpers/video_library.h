#pragma once
#include "web_store.h"
#include "video_transfer.h"
#include <shlobj.h>

namespace phub::video {
inline std::wstring Folder(const std::wstring& owner) {
  PWSTR path=nullptr;
  if (!web::ValidOwner(owner) || FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData,KF_FLAG_CREATE,nullptr,&path))) return {};
  std::wstring base(path);
  CoTaskMemFree(path);
  base+=L"\\PHub";
  if (!web::Directory(base)) return {};
  base+=L"\\Videos-v1";
  if (!web::Directory(base)) return {};
  base+=L"\\"+owner;
  return web::Directory(base) ? base : L"";
}
inline bool ValidKey(const std::string& key) {
  return key.size()==16 && key.find_first_not_of("0123456789abcdef")==key.npos;
}
inline std::wstring Clip(const std::wstring& folder,const std::string& key) {
  if (folder.empty() || !ValidKey(key)) return {};
  return folder+L"\\"+std::wstring(key.begin(),key.end())+L".mp4";
}
inline std::wstring AudioPath(const std::wstring& video) { return video+L".audio.m4a"; }
inline bool HasAudio(const std::wstring& video) {
  return GetFileAttributesW(AudioPath(video).c_str())!=INVALID_FILE_ATTRIBUTES;
}
inline uint64_t Size(HANDLE file) {
  BY_HANDLE_FILE_INFORMATION info{};
  if (!GetFileInformationByHandle(file,&info) || info.nNumberOfLinks!=1 ||
      (info.dwFileAttributes&(FILE_ATTRIBUTE_DIRECTORY|FILE_ATTRIBUTE_REPARSE_POINT))) return 0;
  return (uint64_t(info.nFileSizeHigh)<<32)|info.nFileSizeLow;
}
}  // namespace phub::video
