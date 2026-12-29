#pragma once
#include <windows.h>
#include "video_record.h"
#include <memory>
#include "../../../plugins/phub_media/windows/playback_request.h"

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
// A window message only wakes the owning STA. A third party posting the
// same message cannot create, alter or replay a request. Independent of
// download locks, which may be held by the worker during an IPC exchange.
inline constexpr UINT kVideoControl=WM_APP+0x51b;
struct PlaybackMailbox {
  enum : LONG { idle, ready, running, done, expired };
  LONG phase;
  uint64_t serial,deadline;
  PlaybackRequest input;
  PlaybackReply output;
};
struct VideoMapping {
  Record record;
  PlaybackMailbox mailbox;
};
class Transfer {
  HANDLE handle_=nullptr;
  VideoMapping* view_=nullptr;
  bool Map() {
    view_=static_cast<VideoMapping*>(MapViewOfFile(handle_,FILE_MAP_ALL_ACCESS,0,0,sizeof(VideoMapping)));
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
    handle_=CreateFileMappingW(INVALID_HANDLE_VALUE,&sa,PAGE_READWRITE,0,sizeof(VideoMapping),nullptr);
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
  Record* View() const { return view_ ? &view_->record : nullptr; }
  PlaybackReply Exchange(HWND window,const PlaybackRequest& command) {
    if (!view_ || !window) return {};
    auto& box=view_->mailbox;
    using M=PlaybackMailbox;
    const auto old=InterlockedCompareExchange(&box.phase,M::idle,M::done);
    if (old!=M::done && old!=M::idle) return {};
    const auto seq=++box.serial;
    box.deadline=GetTickCount64()+120;
    box.input=command;
    InterlockedExchange(&box.phase,M::ready);
    DWORD_PTR ack=0;
    const bool sent=SendMessageTimeoutW(window,kVideoControl,static_cast<WPARAM>(seq),0,
        SMTO_ABORTIFHUNG|SMTO_BLOCK|SMTO_ERRORONEXIT,120,&ack)!=0;
    if (InterlockedCompareExchange(&box.phase,M::idle,M::done)==M::done)
      return sent && ack==1 ? box.output : PlaybackReply{};
    // Never allow a queued request to run after a timeout.
    if (InterlockedCompareExchange(&box.phase,M::idle,M::ready)==M::running)
      InterlockedCompareExchange(&box.phase,M::expired,M::running);
    return {};
  }
  template<class Dispatch> bool Receive(uint64_t serial,Dispatch dispatch) {
    if (!view_) return false;
    auto& box=view_->mailbox;
    using M=PlaybackMailbox;
    if (InterlockedCompareExchange(&box.phase,M::running,M::ready)!=M::ready) return false;
    box.output={};
    if (serial==box.serial && GetTickCount64()<=box.deadline) {
      try { box.output=dispatch(box.input); } catch (...) {}
    }
    if (InterlockedCompareExchange(&box.phase,M::done,M::running)==M::running) return true;
    InterlockedExchange(&box.phase,M::idle);
    return false;
  }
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
