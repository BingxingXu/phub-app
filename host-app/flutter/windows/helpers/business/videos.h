#pragma once
#include "video_wire.h"
#include "video_progress.h"

namespace phub::video {
class Library {
  using V=flutter::EncodableValue;
  using Map=flutter::EncodableMap;
  using List=flutter::EncodableList;
  std::shared_ptr<Offline> playback_;
  wire::Online online_;
  wire::AnalysisJob job_;
  bool keyedJob_=false;
  std::unique_ptr<Analysis> analysis_;
  std::shared_ptr<Preparation> prep_;
  std::vector<Hook> hooks_;
#ifdef PHUB_VIDEO_HOOKS
  bool loaded_=false;
  void LoadHooks(const std::string& owner) {
    if (loaded_) return;
    std::vector<Hook> hooks;
    std::set<std::string> producers;
    auto installed=local::VideoHooks(owner);
    for (const auto& item:installed) {
      try {
        auto hook=Hook::Read(item.second);
        Require(hook.id==item.first);
        // Older installations allowed several script revisions with one id.
        // Keep ambiguous versions addressable by digest for explicit removal.
        if ((hook.ProducerId()!=hook.id && installed.count(hook.ProducerId())) ||
            !producers.insert(hook.ProducerId()).second) hook.meta["producer"]=hook.id;
        hooks.push_back(std::move(hook));
      } catch (const media::Denied&) {
        // A previously accepted manifest may now be prohibited. Never execute
        // it, but do not block playback or lose the ability to uninstall it.
        Json info={{"id",item.first},{"name","不兼容的扩展"},{"version","1"},
                   {"grant","不可用"},{"audio",false}};
        hooks.push_back({item.first,{},std::move(info)});
      }
    }
    hooks_=std::move(hooks);
    loaded_=true;
  }
#endif
  // The directory poll only retains metadata. Reparse a sidecar on replacement,
  // never copy curve arrays into Flutter or a per-video cache.
  struct Summary {
    std::string revision;
    Map prep;
    List producers,plugins;
    int tracks=0;
    bool audio=false,audioReusable=false,failed=false,analyzed=false,watchReady=false;
  };
  std::map<std::string,Summary> summaries_;
  const Summary& Describe(const std::string& owner,const std::string& id,const std::wstring& path) {
    auto fingerprint=Fingerprint(path);
    auto revision=fingerprint+":"+FileVersion(path+L".brightness");
    auto& result=summaries_[id];
    if (result.revision==revision) return result;
    result={};
    auto trace=Trace(path+L".brightness",fingerprint);
    result.analyzed=trace.is_object();
    if (result.analyzed) {
      if (!trace.at("values").empty()) {
        result.producers.emplace_back(lightId);
        result.plugins.emplace_back(brightnessId);
      }
      if (trace.contains("audioCurves")) {
        result.producers.emplace_back(audioId);
        result.audio=true;
        result.audioReusable=ReusableAudio(trace,fingerprint);
      }
      if (trace.contains("extensions")) for (const auto& row:trace.at("extensions")) {
        result.producers.emplace_back(Map{{V("id"),V(Producer(row))},{V("name"),V(row.at("name").get<std::string>())}});
        result.plugins.emplace_back(row.at("id").get<std::string>());
      }
      if (trace.contains("failedHooks")) {
        result.failed=true;
        for (const auto& failed:trace.at("failedHooks")) result.plugins.emplace_back(failed.get<std::string>());
      }
    }
    Json notes;
    try {
      notes=ReadNotes(owner,id,fingerprint);
      if (notes.is_object()) {
        result.prep={{V("ready"),V(true)},{V("lines"),V(static_cast<int>(notes.at("narration").size()))},
                     {V("dialogue"),V(static_cast<int>(notes.at("dialogue").size()))}};
        for (auto field:{"seconds","tokens"})
          if (notes.contains(field)) result.prep[V(field)]=V(notes.at(field).get<int64_t>());
        result.producers.emplace_back(prepId);
      }
    } catch (...) { result.prep={{V("error"),V("无法读取解说")}}; }
    auto tracks=Tracks(notes,trace);
    result.tracks=static_cast<int>(tracks.size());
    result.watchReady=std::any_of(tracks.begin(),tracks.end(),[](const Track& t){return !t.rows->empty();});
    result.revision=std::move(revision);
    return result;
  }
  static bool TransferRow(Record* record,const std::string& op,const std::string& key,Map& result,List& rows) {
    if (!record) return op=="read";
    Record snapshot{};
    {
      if (!Command(*record,op,key)) return false;
      if ((op=="download" || op=="downloadUnmetered") && record->meta) {
        auto& q=record->query;
        q={};
        uint64_t token=0;
        if (BCryptGenRandom(nullptr,reinterpret_cast<PUCHAR>(&token),sizeof(token),
                            BCRYPT_USE_SYSTEM_PREFERRED_RNG)==0 && token) {
          q.id=token;
          q.candidate=record->candidate;
          q.deadline=GetTickCount64()+5000;
          q.collecting=1;
        }
      }
      snapshot=*record;
    }
    if (auto id=Candidate(snapshot); id && !result.count(V("candidate"))) {
      result[V("candidate")]=V(Key(id));
      result[V("metaTool")]=V(snapshot.meta!=0);
      result[V("prepTracks")]=V(snapshot.prepTracks!=0);
      if (snapshot.titleSize && snapshot.titleSize<=sizeof(snapshot.title))
        result[V("mediaTitle")]=V(std::string(snapshot.title,snapshot.titleSize));
      result[V("split")]=V(snapshot.split!=0);
    }
    for (const auto& live : snapshot.jobs) {
      if (live.state==idle) continue;
      const bool active=live.state!=paused && live.state!=failed;
      const int percent=live.total ? static_cast<int>(100*live.bytes/live.total) : -1;
      rows.emplace_back(Map{{V("id"),V(Key(live.id))},{V("title"),V("视频下载 · "+Key(live.id).substr(0,6))},
        {V("active"),V(active)},{V("local"),V(false)},{V("bytes"),V(static_cast<int64_t>(live.bytes))},
        {V("percent"),V(percent)},{V("tracks"),V(0)},{V("sound"),V(false)},{V("plugins"),V(List{})},
        {V("state"),V(live.state==paused ? "已暂停" : live.state==failed ? "下载失败" :
                      live.state==waitingNetwork ? "等待非计费网络" : live.state==discarding ? "正在移除" : live.state==starting ? "等待下载" : "下载中")}});
    }
    return true;
  }
  void RevokeHook(const std::string& digest) {
    if (!analysis_) return;
    const auto& used=analysis_->Hooks();
    if (std::any_of(used.begin(),used.end(),[&](const Hook& h){return h.id==digest;})) {
      CancelPreparation();
      analysis_.reset();
      job_={};
    }
  }
 public:
  bool Foreground() const { return playback_ && playback_->Foreground(); }
  std::optional<V> Progress(const std::string& owner,const Map& args) const {
    return job_.Progress(owner,args,prep_.get(),analysis_.get());
  }
  template<class Exchange>
  V PlayerAction(const std::string& owner,const std::string& action,const Map& args,Exchange exchange) {
    if (action=="open") {
      auto result=online_.Open(owner,args,NewHandle(),exchange);
      if (playback_) playback_->Close();
      playback_.reset();
      return result;
    }
    if (online_.Bound()) return online_.Action(owner,action,args,exchange);
    auto player=playback_;
    Require(bool(player),"stale_session");
    return wire::PlayerAction(*player,owner,action,args);
  }
  void RevokeModel() {
    CancelPreparation();
    if (playback_ && !playback_->session.closed && !playback_->session.role.empty()) playback_->Watch({},{});
  }
  void RevokeRole(const std::string& id) {
    auto player=playback_;
    if (!player) return;
    try { player->RevokeRole(id); }
    catch (...) { player->Close(); }
  }
#ifdef PHUB_VIDEO_HOOKS
  void Install(const std::string& owner,const std::string& code) {
    auto hook=Hook::Read(code);
    LoadHooks(owner);
    std::vector<std::string> replace;
    for (const auto& old:hooks_) {
      Require(old.id!=hook.ProducerId() || old.id==hook.id);
      if (old.ProducerId()==hook.ProducerId() && old.id!=hook.id) {
        replace.push_back(old.id);
        RevokeHook(old.id);
      }
    }
    local::VideoHooks(owner,hook.id,code,replace);
    loaded_=false;
  }
  void Uninstall(const std::string& owner,const std::string& id) {
    Require(!id.empty() && id!=brightnessId);
    RevokeHook(id);
    local::VideoHooks(owner,id);
    loaded_=false;
  }
#endif
  void CancelPreparation() { if (prep_) prep_->Cancel(); }
  ~Library() { Close(); }
  void Close() {
    CancelPreparation();
    prep_.reset();
    online_={};
    summaries_.clear();
    hooks_.clear();
#ifdef PHUB_VIDEO_HOOKS
    loaded_=false;
#endif
    if (playback_) playback_->Close();
    playback_.reset();
    analysis_.reset();
    job_={};
  }
  V Handle(HWND parent,const std::string& owner,const std::vector<Record*>& records,const std::string& action,const std::string& key,
           const std::string& root,bool frames,bool sound,std::set<std::string> external,bool resume,const Map& args) {
    auto model=phub_voice_state(root.c_str(),"VIDEO_AUDIO");
    using media::Require;
    Require(action=="read" || ValidKey(key));
    if (action=="inspect" || action=="inspection") {
      LiveAccess locks(records);
      Require(bool(locks));
      auto* record=Route(records,action,key);
      Require(record!=nullptr);
      auto& q=record->query;
      if (action=="inspect") {
        const auto candidate=Candidate(*record);
        Require(candidate && key==Key(candidate) && record->meta);
        uint64_t token=0;
        Require(BCryptGenRandom(nullptr,reinterpret_cast<PUCHAR>(&token),sizeof(token),
                               BCRYPT_USE_SYSTEM_PREFERRED_RNG)==0 && token);
        q={};
        q.id=token;
        q.candidate=candidate;
        q.deadline=GetTickCount64()+5000;
        return V(Map{{V("query"),V(Key(token))}});
      }
      Require(!q.collecting && q.id && key==Key(q.id) && q.candidate==record->candidate && GetTickCount64()<q.deadline);
      if (!q.size) return V(Map{{V("pending"),V(true)}});
      Require(q.size<=sizeof(q.answer));
      std::string result(q.answer,q.size);
      q={};
      return V(Map{{V("answer"),V(result)}});
    }
#ifdef PHUB_VIDEO_HOOKS
    // Re-read protected storage at dispatch, not on each progress poll.
    if (action=="analyze" || action=="redo") loaded_=false;
    LoadHooks(owner);
#endif
    auto folder=Folder(owner.empty() ? L"windows-guest-v1" : std::wstring(owner.begin(),owner.end()));
    Require(!folder.empty());
    bool supported=phub_video_prep_enabled()!=0;
    local::CustomModel config;
    if (supported) {
      try { config=local::CustomModel::Load(owner); }
      catch (...) { supported=false; }
    }
    auto target=Destination(config);
    bool prepare=action=="prepare",reuseAudio=false;
    if (action=="analyze") {
      auto request=wire::Selection::Read(args,hooks_);
      prepare=request.prepare;
      frames=request.frames;
      sound=request.sound;
      reuseAudio=request.reuseAudio;
      external=std::move(request.external);
      resume=request.resume;
    }
    if (prep_ && !prep_->active && prep_->Status(false).empty()) {
      summaries_.erase(prep_->key);
      prep_.reset();
    }
    const bool preparing=prep_ && prep_->active;
    const bool selected=prep_ && prep_->key==key;
    const bool localAction=action=="open" || action=="listTracks" || action=="preview" || action=="removeTrack" ||
                     action=="analyze" || action=="cancel" || action=="prepare" || action=="cancelPrep" || action=="deletePrep" ||
                     action=="playPrepared" || action=="play" || action=="redo" || action=="analysis" ||
                     action=="cancelAnalysis" || action=="delete";
    if (localAction) {
      auto path=Clip(folder,key);
      web::Handle pin(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,
                                  FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
      Require(Size(pin.Get())>0);
      auto progress=analysis_ ? analysis_->progress.load() : -1;
      bool busy=progress>=0 && progress<100;
      bool same=analysis_ && analysis_->key==key;
      if (action=="listTracks" || action=="preview") {
        auto fingerprint=Fingerprint(path);
        return wire::Inspect(action,args,ReadNotes(owner,key,fingerprint),Trace(path+L".brightness",fingerprint));
      }
      if (action=="cancel" || action=="cancelPrep" || action=="cancelAnalysis") {
        wire::CheckJob(args,key,job_.id,job_.token,(selected && preparing) || (same && busy),
                       action,keyedJob_,selected && preparing);
        if (selected) CancelPreparation();
        if (same) analysis_.reset();
        job_={};
      } else if (action=="deletePrep" || action=="removeTrack") {
        Require((!same || !busy) && (!selected || !preparing),"busy");
        auto producer=action=="deletePrep" ? std::string(prepId) : wire::Field(args,"producer");
        if (playback_ && playback_->key==key && !playback_->session.closed && !playback_->session.role.empty())
          playback_->Watch({},{});
        if (producer==prepId) {
          const std::string empty;
          local::VideoNotes(owner,key,&empty);
          if (selected) prep_.reset();
        } else {
          const auto version=Fingerprint(path);
          auto trace=Trace(path+L".brightness",version);
          Require(RemoveOutput(trace,producer),"track_not_found");
          if (Tracks(Json{},trace).empty()) Require(DeleteFileW((path+L".brightness").c_str()));
          else SaveTrace(path,{{"action","trace"},{"new",trace},{"frames",true},{"sound",true},
                               {"path",std::filesystem::path(path+L".brightness").u8string()}},
                         std::atomic<bool>{false},{},version);
          if (producer==audioId) for (auto suffix:{L".events-0.jsonl",L".events-1.jsonl"})
            Require(DeleteFileW((path+suffix).c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
        }
        Require(DeleteFileW((path+L".analysis-partial").c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
        summaries_.erase(key);
      } else if (action=="redo" || action=="analyze" || prepare) {
        Require(!args.count(V("jobId")) && (prepare || !args.count(V("destination"))),"invalid_plan");
        auto token=wire::BeginJob(key,busy || preparing,prepare,frames || sound || !external.empty(),
                                  resume,args.count(V("asrDir"))!=0);
        Require(!sound || (model.enabled && model.installed));
        bool needNotes=false,needAudio=false;
        std::vector<Hook> hooks;
        for (const auto& hook:hooks_) if (external.count(hook.id)) {
          Require(!hook.code.empty(),"unsupported");
          if (!hook.InputsList().empty()) needNotes=true;
          if (hook.meta.at("audio")==true) needAudio=true;
          hooks.push_back(hook);
        }
        Require(hooks.size()==external.size());
        auto fingerprint=Fingerprint(path);
        std::string audioRevision;
        const auto dependencies=local::HostCore("videoDependencies",{{"sound",sound},{"audio",needAudio},
            {"reuse",reuseAudio || (action=="redo" && needAudio && !sound)},{"prepare",prepare},{"notes",needNotes}});
        Require(dependencies.at("sound")==sound,"missing_audio");
        if (dependencies.at("input")=="cached") {
          const auto file=path+L".brightness";
          audioRevision=FileVersion(file);
          auto prior=Trace(file,fingerprint);
          VerifyAudio(prior,fingerprint,audioRevision,FileVersion(file));
        }
        const bool requireNotes=dependencies.at("requireNotes").get<bool>();
        const bool prepared=requireNotes && ReadNotes(owner,key,fingerprint).is_object();
        if (requireNotes) Require(prepared,"missing_preparation");
        if (resume) CheckResume(PendingPlan(path),LocalPlan(frames,sound,external),hooks_,prepared,
                                !audioRevision.empty());
        std::shared_ptr<Preparation> task;
        std::string mailbox;
        if (prepare) {
          Require(supported && !config.revision.empty() &&
              wire::PlanField<std::string>(args,"destination")==target,"grant_changed");
          mailbox=wire::PlanField<std::string>(args,"asrDir");
          Preparation::Mailbox(mailbox);
          const auto pending=PendingPlan(path);
          task=std::make_shared<Preparation>(owner,config.revision,key,
              !pending.empty() && !CanRestore(pending,hooks_,false,Describe(owner,key,path).audioReusable));
        }
        // Authorize and sort all stages before any model call. The local stage
        // waits on this exact preparation, never a previous successful file.
        std::unique_ptr<Analysis> next;
        if (frames || sound || !hooks.empty()) {
          next=std::make_unique<Analysis>(key,path,root,frames,sound,std::move(hooks),resume,std::move(audioRevision),
            [task,owner,key,fingerprint,needNotes,path](const std::atomic<bool>& cancelled) {
              while (task && task->active && !cancelled) Sleep(50);
              Require(!cancelled && (!task || task->Status(false).empty()) && Fingerprint(path)==fingerprint);
              if (!needNotes) return Json{};
              auto notes=ReadNotes(owner,key,fingerprint);
              Require(notes.is_object());
              return notes;
            });
        }
        if (task) Preparation::Start(task,path,mailbox);
        prep_=std::move(task);
        analysis_=std::move(next);
        job_={owner,key,std::move(token)};
        keyedJob_=action=="analyze";
      } else if (action=="play" || action=="playPrepared" || action=="open") {
        auto grant=wire::Grant(args);
        Require(action!="playPrepared" || !grant.first.empty());
        Require(action!="play" || grant.first.empty());
        if (playback_) playback_->Close();
        auto next=std::make_shared<Offline>(owner,key);
        next->Show(parent,path,grant.first,grant.second);
        online_={};
        playback_=std::move(next);
        if (action=="open") return wire::Encode(playback_->session.Read());
      } else {
        Require(!same || !busy);
        if (same) analysis_.reset();
        if (action=="delete") {
          Require(!selected || !preparing);
          if (selected) prep_.reset();
          summaries_.erase(key);
          if (playback_ && playback_->key==key) playback_->Close();
          Require(pin.Close() && DeleteFileW(path.c_str()));
          const std::string empty;
          local::VideoNotes(owner,key,&empty);
          Require(DeleteFileW((path+L".background").c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
          Require(DeleteFileW(AudioPath(path).c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
        }
        for (auto suffix:{L".events-0.jsonl",L".events-1.jsonl"})
          Require(DeleteFileW((path+suffix).c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
        Require(DeleteFileW((path+L".analysis-partial").c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
        Require(DeleteFileW((path+L".brightness").c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
      }
    }
    Map result{{V("pageDownloads"),V(true)},{V("hooks"),V(List{V(Map{
      {V("id"),V(brightnessId)},{V("name"),V("画面亮度")},{V("version"),V("1.0.0")},
      {V("grant"),V("缩略图")},{V("bundled"),V(true)},{V("audio"),V(false)}})})}};
#ifdef PHUB_VIDEO_HOOKS
    result[V("extensions")]=V(true);
    for (const auto& hook:hooks_) {
      Map info{{V("bundled"),V(false)},{V("audio"),V(hook.meta.at("audio").get<bool>())}};
      for (auto field:{"name","id","version","grant"}) info[V(field)]=V(hook.meta.at(field).get<std::string>());
      std::get<List>(result.at(V("hooks"))).emplace_back(info);
    }
#endif
    result[V("mediaVersion")]=V(2);
    result[V("supportsAnalysisProgress")]=V(true);
    result[V("analysisExtensions")]=wire::Encode(wire::Catalog(supported,model.enabled!=0,hooks_));
    if (action=="analyze") result[V("jobId")]=V(job_.token);
    result[V("rigWatch")]=V(supported);
    List cards;
    const auto guest=local::LoadGuest(owner);
    for (const auto& role:guest.Roles())
      cards.emplace_back(Map{{V("id"),V(role.id)},{V("name"),V(role.name)}});
    result[V("watchRoles")]=V(std::move(cards));
    result[V("prepSupported")]=V(supported);
    if (supported) {
      const auto speech=phub_voice_state(root.c_str(),"VIDEO_ASR");
      result[V("speechCached")]=V(speech.installed!=0);
      if (speech.enabled) result[V("speechModel")]=V(Map{
          {V("installed"),V(speech.installed!=0)},{V("downloading"),V(speech.downloading!=0)},
          {V("failed"),V(speech.failed!=0)},{V("percent"),V(speech.percent)}});
      if (!config.revision.empty()) result[V("destination")]=V(target);
    }
    bool running=prep_ && prep_->active;
    const auto analysisProgress=analysis_ ? analysis_->progress.load() : -1;
    SYSTEM_POWER_STATUS power{};
    result[V("onPower")]=V(GetSystemPowerStatus(&power) && power.ACLineStatus==1);
    result[V("networkConstraint")]=V(true);
    result[V("analysisBusy")]=V(running || (analysisProgress>=0 && analysisProgress<100));
    if (prep_ && !running && prep_->Status(false).empty()) {
      summaries_.erase(prep_->key);
      prep_.reset();
    }
    if (model.enabled) result[V("audioModel")]=V(Map{
        {V("installed"),V(model.installed!=0)},{V("downloading"),V(model.downloading!=0)},
        {V("failed"),V(model.failed!=0)},{V("percent"),V(model.percent)}});
    List rows;
    {
      LiveAccess locks(records);
      Require(bool(locks));
      Record* target=nullptr;
      if (!localAction && action!="read") {
        target=Route(records,action,key);
        Require(target!=nullptr);
        if (action=="download" || action=="downloadUnmetered") {
          size_t used=0;
          for (const auto* record : records)
            for (const auto& job : record->jobs) if (job.state!=idle) ++used;
          Require(used<kMaxDownloads);
        }
      }
      for (auto* record : records)
        Require(TransferRow(record,record==target ? action : "read",key,result,rows));
    }
    const auto transferCount=rows.size();
    result[V("queueFull")]=V(transferCount>=kMaxDownloads);
    WIN32_FIND_DATAW entry{};
    auto search=FindFirstFileW((folder+L"\\*.mp4").c_str(),&entry);
    if (search!=INVALID_HANDLE_VALUE) {
      struct End { HANDLE search; ~End(){ FindClose(search); } } end{search};
      do {
        std::wstring name(entry.cFileName);
        if (name.size()!=20 || name.substr(16)!=L".mp4" ||
            name.find_first_not_of(L"0123456789abcdef")!=16) continue;
        std::string id(name.begin(),name.begin()+16);
        bool pending=false;
        for (size_t i=0;i<transferCount;++i)
          if (std::get<std::string>(std::get<Map>(rows[i]).at(V("id")))==id) pending=true;
        if (pending) continue;
        auto path=Clip(folder,id);
        web::Handle pin(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,
                                    FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
        auto bytes=Size(pin.Get());
        if (!bytes || bytes>=(uint64_t{1}<<40)) continue;
        bool split=HasAudio(path);
        if (split) {
          web::Handle audio(CreateFileW(AudioPath(path).c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,
                                       OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
          auto count=Size(audio.Get());
          if (!count || count>=(uint64_t{1}<<40)) continue;
          bytes+=count;
        }
        const auto& summary=Describe(owner,id,path);
        const bool preparingRow=running && prep_->key==id;
        // Sample status before Describe. A worker completing during this
        // enumeration must keep polling alive until its new revision is read.
        int progress=analysis_ && analysis_->key==id ? analysisProgress : 100;
        bool active=!preparingRow && progress>=0 && progress<100;
        List plugins;
        if (active) {
          if (analysis_->frames) plugins.emplace_back(brightnessId);
          for (const auto& hook:analysis_->Hooks()) plugins.emplace_back(hook.id);
        } else plugins=summary.plugins;
        Map row{{V("id"),V(id)},{V("title"),V("视频 · "+id.substr(0,8))},
          {V("active"),V(active)},{V("analyzing"),V(active)},{V("local"),V(true)},
          {V("bytes"),V(static_cast<int64_t>(bytes))},{V("percent"),V(active ? progress : 100)},
          {V("analysis"),V(summary.analyzed)},{V("tracks"),V(summary.tracks)},
          {V("watchReady"),V(supported && summary.watchReady)},
          {V("sound"),V(active ? analysis_->sound : summary.audio)},{V("resultSources"),V(summary.producers)},
          {V("plugins"),V(plugins)},{V("state"),V(active ? "分析中" : progress<0 ? "视频分析失败" :
            summary.failed ? "部分扩展分析失败" : split ? "已下载 · 音视频分轨" : "已下载")}};
        if (summary.audioReusable) row[V("audioReusable")]=V(true);
        if (job_.owner==owner && job_.id==id && (preparingRow || active) && !job_.token.empty())
          row[V("jobId")]=V(job_.token);
        if (!active && !preparingRow) {
          auto saved=wire::AnalysisJournal(PendingPlan(path));
          if (!saved.empty()) row[V("analysisJournal")]=V(std::move(saved));
        }
        auto prep=summary.prep;
        prep[V("occupied")]=V(running && prep_->key!=id);
        if (prep_ && prep_->key==id) prep[V(running ? "stage" : "error")]=V(prep_->Status(running));
        if (supported || prep.size()>1) row[V("prep")]=V(prep);
        rows.emplace_back(row);
      } while (FindNextFileW(search,&entry));
    }
    result[V("videos")]=V(rows);
    return V(result);
  }
};
}  // namespace phub::video
