#pragma once
#include <vector>
#include <cstdint>
#include <cwchar>
#include <string>

namespace phub::video {
#ifdef _WIN32
using WireLong = long;  // InterlockedCompareExchange requires LONG.
#else
using WireLong = int32_t;
#endif
static_assert(sizeof(WireLong)==4);
// Anonymous, inherited by one verified process. No URL, cookie, filename
// or native pointer is carried in this record. Both peers are Windows x64.
enum State : WireLong { idle, starting, running, paused, failed, discarding, publishing, waitingNetwork };
constexpr size_t kMaxDownloads=8;
struct Slot {
  State state;
  WireLong unmetered;
  uint64_t id, bytes, total, order;
};
struct PageQuery {
  uint64_t id, candidate, deadline;
  WireLong sent, collecting, paging;
  uint32_t size;
  char answer[16384];
};
struct Record {
  WireLong lock;
  uint64_t candidate, sequence;
  WireLong split;
  Slot jobs[kMaxDownloads];
  WireLong meta, prepTracks;
  uint32_t titleSize;
  char title[640];
  PageQuery query;
};
inline uint64_t Candidate(const Record& status) {
  bool space=false;
  for (const auto& item : status.jobs) {
    if (item.id==status.candidate) return 0;
    if (item.state==idle) space=true;
  }
  return space ? status.candidate : 0;
}
inline std::string Key(uint64_t id) {
  std::string value(16,'0');
  for (int i=15;i>=0;--i,id>>=4) value[i]="0123456789abcdef"[id&15];
  return value;
}
// Caller holds all records for this account. Never guess on duplicate handles.
inline Record* Route(const std::vector<Record*>& live,const std::string& op,const std::string& key) {
  Record* match=nullptr;
  for (auto* record : live) {
    if (!record) return nullptr;
    bool found=false;
    if (op=="inspection") {
      found=record->query.id && Key(record->query.id)==key;
    } else if (op=="inspect" || op=="download" || op=="downloadUnmetered") {
      const auto candidate=Candidate(*record);
      found=candidate && Key(candidate)==key;
    } else {
      for (const auto& job : record->jobs)
        if (job.state!=idle && job.id && Key(job.id)==key) found=true;
    }
    if (found) {
      if (match) return nullptr;
      match=record;
    }
  }
  return match;
}
// Called only while the peer owns Access. Never accept a caller-selected
// ID for a new job, or resume a job belonging to a previous window.
inline bool Command(Record& status,const std::string& op,const std::string& key) {
  if (op=="read") return true;
  if (op=="download" || op=="downloadUnmetered") {
    const auto id=Candidate(status);
    if (!id || key!=Key(id)) return false;
    for (auto& item : status.jobs) if (item.state==idle) {
      item={starting,op=="downloadUnmetered" ? 1 : 0,id,0,0,++status.sequence};
      return true;
    }
    return false;
  }
  for (auto& item : status.jobs) {
    if (!item.id || Key(item.id)!=key) continue;
    if (op=="pause" && (item.state==starting || item.state==running || item.state==waitingNetwork)) item.state=paused;
    else if (op=="resume" && (item.state==paused || item.state==failed)) {
      item.order=++status.sequence;
      item.state=starting;
    } else if (op=="discard" && (item.state==paused || item.state==failed)) item.state=discarding;
    else return false;
    return true;
  }
  return false;
}
}  // namespace phub::video
