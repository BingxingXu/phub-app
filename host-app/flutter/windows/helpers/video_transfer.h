#pragma once
#include <windows.h>
#include "video_record.h"
#include <memory>

namespace phub::video {
class Access {
  Record* record_;
 public:
  explicit Access(Record* record):record_(record) {
    if (record && InterlockedCompareExchange(&record->lock,1,0)) record_=nullptr;
  }
  Access(const Access&)=delete;
  Access& operator=(const Access&)=delete;
  ~Access() { if (record_) InterlockedExchange(&record_->lock,0); }
  explicit operator bool() const { return record_!=nullptr; }
  Record* operator->() const { return record_; }
};
class Transfer {
  HANDLE handle_=nullptr;
  Record* view_=nullptr;
  bool Map() {
    view_=static_cast<Record*>(MapViewOfFile(handle_,FILE_MAP_ALL_ACCESS,0,0,sizeof(Record)));
    return view_!=nullptr;
  }
 public:
  Transfer()=default;
  Transfer(const Transfer&)=delete;
  Transfer& operator=(const Transfer&)=delete;
  ~Transfer() {
    if (view_) UnmapViewOfFile(view_);
    if (handle_) CloseHandle(handle_);
  }
  HANDLE Create() {
    SECURITY_ATTRIBUTES sa{sizeof(SECURITY_ATTRIBUTES),nullptr,TRUE};
    handle_=CreateFileMappingW(INVALID_HANDLE_VALUE,&sa,PAGE_READWRITE,0,sizeof(Record),nullptr);
    return handle_ && Map() ? handle_ : nullptr;
  }
  bool Attach() {
    wchar_t value[32]{};
    auto length=GetEnvironmentVariableW(L"PHUB_VIDEO",value,32);
    SetEnvironmentVariableW(L"PHUB_VIDEO",nullptr);
    if (!length || length>=32) return false;
    wchar_t* end=nullptr;
    handle_=reinterpret_cast<HANDLE>(std::wcstoull(value,&end,10));
    return handle_ && end && !*end && Map();
  }
  Record* View() const { return view_; }
};

// Acquisition is nonblocking. A busy peer invalidates the entire snapshot.
class LiveAccess {
  std::vector<std::unique_ptr<Access>> locks_;
 public:
  explicit LiveAccess(const std::vector<Record*>& records) {
    for (auto* record : records) {
      auto lock=std::make_unique<Access>(record);
      if (!*lock) return;
      locks_.push_back(std::move(lock));
    }
    ready_=true;
  }
  explicit operator bool() const { return ready_; }
 private:
  bool ready_=false;
};
}  // namespace phub::video
