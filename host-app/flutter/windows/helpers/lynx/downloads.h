#pragma once
#include "../video_library.h"
#include "../track_pages.h"
#include "../media/bridge.h"
#include <bcrypt.h>
#include <netlistmgr.h>
#include <nlohmann/json.hpp>
#include <cstring>
#include <thread>
#include <chrono>
#include <stdexcept>

namespace phub::video {
// The runner can request only the currently loaded player. A separate
// approved Range cursor keeps playback and download positions independent.
class Downloads {
  Transfer transfer_;
  std::wstring folder_;
  std::thread worker_;
  std::atomic<bool> closing_{false};
  std::mutex lock_;
  media::Tracks source_;
  uint64_t available_=0;
  std::string episode_;

  // Guarded by Access, like query. Track bodies never enter the shared
  // record or the Flutter channel. Only the local download receives them.
  TrackPages pages_;
  std::string collected_;
  uint64_t stopAt_=0;
  // The worker may be blocked on another transfer when the player switches.
  // Retain exactly the source last offered to Flutter until the next poll.
  media::Tracks offered_;
  uint64_t offeredId_=0;
  void Retire() {
    Access status(transfer_.View());
    if (status) { status->candidate=0; status->query={}; }
    source_={};
    available_=0;
  }

  struct Track {
    uint64_t offset=0,total=0;
    media::Fetch fetch;
    std::wstring path;
    HANDLE file=INVALID_HANDLE_VALUE;
    ~Track() { if (file!=INVALID_HANDLE_VALUE) CloseHandle(file); }
    void Append() {
      auto part=fetch(offset,512*1024);
      media::Require(!part.bytes.empty() && part.total<(uint64_t{1}<<40) &&
          (!total || part.total==total) && offset+part.bytes.size()<=part.total);
      if (!offset) {
        media::Require(part.bytes.size()>=12 && part.bytes.compare(4,4,"ftyp")==0);
        ULARGE_INTEGER free{};
        media::Require(GetDiskFreeSpaceExW(path.substr(0,path.find_last_of(L'\\')).c_str(),&free,nullptr,nullptr) &&
            free.QuadPart>=part.total+96*1024*1024);
        auto staging=path+L".part";
        file=CreateFileW(staging.c_str(),GENERIC_WRITE|FILE_READ_ATTRIBUTES|DELETE,0,nullptr,CREATE_NEW,
                         FILE_ATTRIBUTE_NORMAL|FILE_FLAG_OPEN_REPARSE_POINT,nullptr);
        FILE_DISPOSITION_INFO discard{TRUE};
        if (file==INVALID_HANDLE_VALUE || !SetFileInformationByHandle(file,FileDispositionInfo,&discard,sizeof(discard))) {
          if (file!=INVALID_HANDLE_VALUE) {
            CloseHandle(file);
            file=INVALID_HANDLE_VALUE;
            DeleteFileW(staging.c_str());
          }
          throw media::Denied{"storage_error"};
        }
        total=part.total;
      }
      DWORD n=0;
      media::Require(WriteFile(file,part.bytes.data(),static_cast<DWORD>(part.bytes.size()),&n,nullptr) && n==part.bytes.size());
      offset+=n;
    }
    void Publish() {
      media::Require(FlushFileBuffers(file) && Size(file)==total);
      FILE_DISPOSITION_INFO retain{FALSE};
      media::Require(SetFileInformationByHandle(file,FileDispositionInfo,&retain,sizeof(retain)));
      HANDLE done=file;
      file=INVALID_HANDLE_VALUE;
      auto staging=path+L".part";
      if (!CloseHandle(done) || !MoveFileExW(staging.c_str(),path.c_str(),MOVEFILE_WRITE_THROUGH)) {
        DeleteFileW(staging.c_str());
        throw media::Denied{"storage_error"};
      }
    }
  };
  struct Job {
    uint64_t id;
    media::Tracks initial;
    Track video,audio;
    std::string background;
    Job(uint64_t key,media::Tracks pair,const std::wstring& path):id(key),initial(std::move(pair)) {
      video.fetch=initial.video;
      video.path=path;
      audio.fetch=initial.audio;
      audio.path=AudioPath(path);
    }
    bool Complete() const {
      return video.total && video.offset==video.total &&
             (!audio.fetch || (audio.total && audio.offset==audio.total));
    }
    void Append() {
      if (!video.total || video.offset<video.total) video.Append();
      else audio.Append();
    }
    void Publish() {
      // The library enumerates only .mp4 files. Publish the picture last
      // so a half-written pair never becomes a playable entry.
      if (audio.fetch) audio.Publish();
      auto path=video.path+L".background";
      bool saved=false;
      if (!background.empty()) {
        web::Handle file(CreateFileW(path.c_str(),GENERIC_WRITE,0,nullptr,CREATE_NEW,
                         FILE_ATTRIBUTE_NORMAL|FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
        if (file.Get()!=INVALID_HANDLE_VALUE) {
          DWORD n=0;
          saved=WriteFile(file.Get(),background.data(),static_cast<DWORD>(background.size()),&n,nullptr) &&
                n==background.size() && FlushFileBuffers(file.Get());
          if (!file.Close() || !saved) { DeleteFileW(path.c_str()); saved=false; }
        }
      }
      try { video.Publish(); }
      catch (...) {
        if (saved) DeleteFileW(path.c_str());
        if (audio.fetch) DeleteFileW(audio.path.c_str());
        throw;
      }
    }
  };
  // Probe outside the shared record lock. Unknown cost never authorizes
  // a restricted transfer. Recheck at each range boundary.
  static bool Unmetered(INetworkCostManager*& manager) {
    if (!manager && FAILED(CoCreateInstance(__uuidof(NetworkListManager),nullptr,CLSCTX_ALL,
                                IID_PPV_ARGS(&manager)))) return false;
    DWORD cost=0;
    const auto hr=manager->GetCost(&cost,nullptr);
    if (FAILED(hr)) { manager->Release(); manager=nullptr; }
    return SUCCEEDED(hr) && cost==NLM_CONNECTION_COST_UNRESTRICTED;
  }
  void Run() {
    const bool initialized=SUCCEEDED(CoInitializeEx(nullptr,COINIT_MULTITHREADED));
    INetworkCostManager* manager=nullptr;
    bool checkCost=false;
    std::unique_ptr<Job> jobs[kMaxDownloads];
    while (!closing_) {
      const bool allowed=checkCost && initialized && Unmetered(manager);
      checkCost=false;
      size_t next=kMaxDownloads;
      {
        std::lock_guard<std::mutex> guard(lock_);
        Access status(transfer_.View());
        if (status) {
          status->candidate=available_;
          status->split=source_.audio ? 1 : 0;
          for (size_t i=0;i<kMaxDownloads;++i) {
            auto& item=status->jobs[i];
            auto& job=jobs[i];
            if (item.state==idle) continue;
            auto& q=status->query;
            if (item.state==discarding) {
              if (q.collecting && q.candidate==item.id) q={};
              job.reset();
              item={};
              continue;
            }
            // Capture the approved source before another player replaces it.
            // A stale candidate cannot inherit the new player's request.
            if (!job && item.id==offeredId_ && offered_.video)
              job=std::make_unique<Job>(item.id,offered_,Clip(folder_,Key(item.id)));
            if (!job) { item.state=failed; continue; }
            if (q.collecting && q.candidate==item.id) {
              if (q.size && q.size<=sizeof(q.answer) && available_==item.id) {
                job->background=std::move(collected_);
                q={};
              } else if (available_!=item.id || GetTickCount64()>=q.deadline) q={};
              else if (job->Complete()) continue;
            }
            item.bytes=job->video.offset+job->audio.offset;
            item.total=job->audio.fetch && !job->audio.total ? 0 : job->video.total+job->audio.total;
            if (item.state!=running && item.state!=starting && item.state!=waitingNetwork) continue;
            if (item.unmetered && !job->Complete()) {
              checkCost=true;
              if (!allowed) { item.state=waitingNetwork; continue; }
              if (item.state==waitingNetwork) item.state=starting;
            }
            if (next==kMaxDownloads || item.order<status->jobs[next].order) next=i;
          }
          if (offeredId_!=available_) {
            offeredId_=available_;
            offered_=source_;
          }
          if (next!=kMaxDownloads) status->jobs[next].state=running;
        }
      }
      if (next==kMaxDownloads) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        continue;
      }
      auto& job=jobs[next];
      try {
        if (!job->Complete()) job->Append();
        if (closing_ || !job->Complete()) continue;
        {
          Access status(transfer_.View());
          if (!status || status->jobs[next].state!=running) continue;
          if (status->query.collecting && status->query.candidate==job->id) continue;
          status->jobs[next].state=publishing;
        }
        job->Publish();
        while (!closing_) {
          std::lock_guard<std::mutex> guard(lock_);
          Access status(transfer_.View());
          if (!status) continue;
          if (available_==job->id) { source_={}; available_=0; }
          if (status->candidate==job->id) status->candidate=0;
          status->jobs[next]={};
          break;
        }
        job.reset();
      } catch (...) {
        // Failed writes may have advanced the file cursor. Retry using a
        // fresh temporary file and the same page-authorized source.
        auto background=std::move(job->background);
        job=std::make_unique<Job>(job->id,std::move(job->initial),job->video.path);
        job->background=std::move(background);
        while (!closing_) {
          Access status(transfer_.View());
          if (!status) continue;
          auto& item=status->jobs[next];
          if (item.state!=discarding && item.state!=paused) item.state=failed;
          item.bytes=item.total=0;
          break;
        }
      }
    }
    if (manager) manager->Release();
    if (initialized) CoUninitialize();
  }
 public:
  ~Downloads() { Close(); }
  template<class Dispatch> bool Receive(uint64_t serial,Dispatch dispatch) {
    return !closing_ && transfer_.Receive(serial,dispatch);
  }
  bool Page(const std::string& op,const std::string& raw) {
    using Json=nlohmann::json;
    if (closing_ || raw.size()>65536) return false;
    const auto input=Json::parse(raw);
    if (!input.is_object()) return false;
    if (op=="state") return true;
    if (op=="register") {
      bool enabled=false,tracks=false;
      Access state(transfer_.View());
      if (!state) return false;
      state->query={};
      state->meta=state->prepTracks=0;
      pages_={};
      collected_.clear();
      const auto& tools=input.at("tools");
      if (raw.size()>8192 || !tools.is_array() || tools.size()>16) return false;
      for (const auto& tool:tools) {
        if (tool.at("name")=="page.prepTracks") {
          const auto& schema=tool.at("inputSchema");
          const Json fields={{"kind",{{"type","string"}}},{"segment",{{"type","integer"}}},{"cursor",{{"type","integer"}}}};
          if (tracks || schema.at("type")!="object" || schema.at("additionalProperties")!=false ||
              schema.at("properties")!=fields || schema.at("required")!=Json::array({"kind","segment","cursor"})) return false;
          tracks=true;
          continue;
        }
        if (tool.at("name")!="page.metaInfo") continue;
        const auto& schema=tool.at("inputSchema");
        if (enabled || schema.at("type")!="object" || schema.at("additionalProperties")!=false ||
            schema.at("properties")!=Json::object() || schema.at("required")!=Json::array()) return false;
        enabled=true;
      }
      state->meta=enabled && input.value("watch",false);
      state->prepTracks=state->meta && tracks;
      return true;
    }
    if (op=="media") {
      Access state(transfer_.View());
      if (!state) return false;
      state->query={};
      state->titleSize=0;
      pages_={};
      collected_.clear();
      episode_.clear();
      const auto title=input.at("title").get<std::string>();
      if (input.contains("src") || input.contains("sessionId")) return false;
      auto episode=input.value("episode",std::string{});
      if (episode.size()<=128) episode_=std::move(episode);
      if (title.size()<=sizeof(state->title)) {
        std::memcpy(state->title,title.data(),title.size());
        state->titleSize=static_cast<uint32_t>(title.size());
      }
      return true;
    }
    if (op!="resolve" || !input.at("result").is_object()) return false;
    auto response=input.at("result").dump();
    Access state(transfer_.View());
    if (!state) return false;
    auto& q=state->query;
    if (!q.id || !q.sent || q.size || input.at("id")!=Key(q.id) ||
        state->candidate!=q.candidate || GetTickCount64()>=q.deadline || response.size()>sizeof(q.answer)) return false;
    if (q.collecting) {
      const auto& result=input.at("result");
      if (!q.paging) stopAt_=GetTickCount64()+180000;
      if (!(q.paging ? pages_.Append(result) : pages_.Start(result,episode_,state->prepTracks!=0))) {
        q={};
        pages_={};
        return false;
      }
      if (pages_.Pending()) {
        q.paging=1;
        q.sent=0;
        if (!++q.id) ++q.id;
        q.deadline=std::min<uint64_t>(stopAt_,GetTickCount64()+15000);
        return true;
      }
      collected_=pages_.Finish();
      pages_={};
      q.size=1;
      return true;
    }
    std::memcpy(q.answer,response.data(),response.size());
    q.size=static_cast<uint32_t>(response.size());
    return true;
  }
  std::string NextTool() {
    Access state(transfer_.View());
    if (!state || !state->query.id) return {};
    auto& q=state->query;
    if (state->candidate!=q.candidate || GetTickCount64()>=q.deadline) {
      q={};
      return {};
    }
    if (q.sent) return {};
    if (q.paging) {
      bool runningNow=false;
      for (const auto& job:state->jobs)
        if (job.id==q.candidate && job.state==running) runningNow=true;
      if (!runningNow) return {};
    }
    q.sent=1;
    return nlohmann::json{{"kind","tool"},{"id",Key(q.id)},{"name",q.paging ? "page.prepTracks" : "page.metaInfo"},
                          {"arguments",q.paging ? pages_.Arguments() : nlohmann::json::object()}}.dump();
  }
  bool Start(const std::wstring& owner) {
    if (!transfer_.Attach()) return false;
    folder_=Folder(owner);
    if (folder_.empty()) return false;
    worker_=std::thread([this]{ Run(); });
    return true;
  }
  void Close() {
    closing_=true;
    if (worker_.joinable()) worker_.join();
  }
  uint64_t Offer(media::Tracks fetch) {
    uint64_t id=0;
    if (BCryptGenRandom(nullptr,reinterpret_cast<BYTE*>(&id),sizeof(id),BCRYPT_USE_SYSTEM_PREFERRED_RNG)!=0 || !id) return 0;
    std::lock_guard<std::mutex> guard(lock_);
    Retire();
    source_=std::move(fetch);
    return available_=id;
  }
  void Remove(uint64_t id) {
    std::lock_guard<std::mutex> guard(lock_);
    if (id==available_) Retire();
  }
};
}  // namespace phub::video
