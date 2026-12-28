#pragma once
#include "video_watch.h"
#include "../media/player.h"
#include <commctrl.h>
#include <bcrypt.h>
#include <flutter/standard_method_codec.h>

namespace phub::video {
// The application owns the player so a profile switch also stops local
// playback. The native window is a rendering surface, not an external app.
class Offline {
  Framework framework_;
  HWND window_=nullptr;
  std::unique_ptr<media::Player> player_;
  bool playing_=false;
  HWND caption_=nullptr;
  std::unique_ptr<VideoWatch> watch_;
  std::wstring last_;
  void Suspend(bool seek=false) {
    if (watch_) watch_->Cancel(seek);
    if (caption_ && !last_.empty()) {
      SetWindowTextW(caption_,L"");
      last_.clear();
    }
  }
  void UpdateCaption() {
    if (!watch_ || !playing_ || IsIconic(window_) || GetForegroundWindow()!=window_) {
      Suspend();
      return;
    }
    auto text=local::Wide(watch_->Tick(player_->Position()));
    if (text!=last_) { SetWindowTextW(caption_,text.c_str()); last_=std::move(text); }
  }
  void Layout(RECT& rect) {
    if (!caption_) return;
    LONG height=std::min(78L,rect.bottom/3);
    rect.bottom-=height;
    MoveWindow(caption_,0,rect.bottom,rect.right,height,TRUE);
  }
  static LRESULT CALLBACK Proc(HWND hwnd,UINT msg,WPARAM key,LPARAM data,UINT_PTR,DWORD_PTR context) {
    auto* self=reinterpret_cast<Offline*>(context);
    try {
      if (msg==WM_DESTROY) {
        KillTimer(hwnd,1);
        self->watch_.reset();
        self->player_.reset();
        self->window_=nullptr;
        RemoveWindowSubclass(hwnd,Proc,1);
      } else if ((msg==WM_ACTIVATE && LOWORD(key)==WA_INACTIVE) ||
                 (msg==WM_POWERBROADCAST && key==PBT_APMSUSPEND) ||
                 (msg==WM_SIZE && key==SIZE_MINIMIZED)) {
        self->Suspend();
      } else if (self->player_ && msg==WM_SIZE && key!=SIZE_MINIMIZED) {
        RECT bounds{};
        if (GetClientRect(hwnd,&bounds)) {
          self->Layout(bounds);
          self->player_->SetBounds(bounds);
        }
      } else if (self->player_ && self->caption_ && msg==WM_TIMER && key==1) {
        // MFPlay can briefly have no position while a seek is pending.
        try { self->UpdateCaption(); } catch (const media::Denied&) {}
      } else if (self->player_ && msg==WM_KEYDOWN) {
        if (key==VK_ESCAPE) PostMessageW(hwnd,WM_CLOSE,0,0);
        if (key==VK_SPACE && !(data&(1L<<30))) {
          if (self->playing_) self->player_->Pause();
          else self->player_->Play();
        }
        if (key==VK_LEFT || key==VK_RIGHT) {
          self->Suspend(true);
          auto at=self->player_->Position()+(key==VK_LEFT ? -5000 : 5000);
          self->player_->Seek(std::max<int64_t>(0,at));
        }
      }
    } catch (...) { PostMessageW(hwnd,WM_CLOSE,0,0); }
    return DefSubclassProc(hwnd,msg,key,data);
  }
  static media::Fetch Local(const std::wstring& path) {
    auto file=std::make_shared<web::Handle>(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,
                                                      OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    auto total=Size(file->Get());
    media::Require(total>0 && total<(uint64_t{1}<<40));
    return [file,total](uint64_t offset,uint32_t count) {
      media::Require(offset<total && count && count<=1024*1024);
      LARGE_INTEGER pos{};
      pos.QuadPart=static_cast<LONGLONG>(offset);
      std::string bytes(static_cast<size_t>(std::min<uint64_t>(total-offset,count)),'\0');
      DWORD n=0;
      media::Require(SetFilePointerEx(file->Get(),pos,nullptr,FILE_BEGIN) &&
          ReadFile(file->Get(),bytes.data(),static_cast<DWORD>(bytes.size()),&n,nullptr) && n==bytes.size());
      return media::Range{std::move(bytes),total};
    };
  }
 public:
  void Show(HWND parent,const std::wstring& path,std::unique_ptr<VideoWatch> watch) {
    auto video=Local(path);
    auto sound=HasAudio(path) ? Local(AudioPath(path)) : media::Fetch{};
    window_=CreateWindowExW(0,L"STATIC",L"PHub · 空格播放或暂停 · 左右键跳转 · Esc 关闭",
        WS_OVERLAPPEDWINDOW|WS_CLIPCHILDREN,CW_USEDEFAULT,CW_USEDEFAULT,840,520,
        parent,nullptr,GetModuleHandleW(nullptr),nullptr);
    media::Require(window_ && SetWindowSubclass(window_,Proc,1,reinterpret_cast<DWORD_PTR>(this)));
    RECT rect{};
    media::Require(GetClientRect(window_,&rect));
    if (watch) {
      watch_=std::move(watch);
      caption_=CreateWindowExW(0,L"STATIC",L"",WS_CHILD|WS_VISIBLE|SS_CENTER|SS_NOPREFIX,
          0,0,0,0,window_,nullptr,GetModuleHandleW(nullptr),nullptr);
      media::Require(caption_!=nullptr);
      Layout(rect);
    }
    player_=std::make_unique<media::Player>(window_,rect,std::move(video),[this](const char* event) {
      try {
        std::string name(event);
        if (name=="loaded") player_->Play();
        if (name=="play" && caption_) media::Require(SetTimer(window_,1,330,nullptr)!=0);
        if (name=="seeked" || name=="pause" || name=="ended" || name=="error") Suspend(name=="seeked");
        if (name=="play" || name=="pause") playing_=name=="play";
        if (name=="ended" || name=="error") PostMessageW(window_,WM_CLOSE,0,0);
      } catch (...) { PostMessageW(window_,WM_CLOSE,0,0); }
    },std::move(sound),caption_!=nullptr);
    ShowWindow(window_,SW_SHOW);
    SetForegroundWindow(window_);
  }
  ~Offline() {
    player_.reset();
    if (window_) DestroyWindow(window_);
  }
};

class Library {
  using V=flutter::EncodableValue;
  using Map=flutter::EncodableMap;
  using List=flutter::EncodableList;
  std::unique_ptr<Offline> playback_;
  std::unique_ptr<Analysis> analysis_;
  std::shared_ptr<Preparation> prep_;
  std::vector<Hook> hooks_;
#ifdef PHUB_VIDEO_HOOKS
  bool loaded_=false;
  void LoadHooks(const std::string& owner) {
    if (loaded_) return;
    std::vector<Hook> hooks;
    for (const auto& item:local::VideoHooks(owner)) {
      auto hook=Hook::Read(item.second);
      Require(hook.id==item.first);
      hooks.push_back(std::move(hook));
    }
    hooks_=std::move(hooks);
    loaded_=true;
  }
#endif
  std::map<std::string,Map> summaries_;
  Map Summary(const std::string& owner,const std::string& id) {
    if (summaries_.count(id)) return summaries_.at(id);
    Map result;
    try {
      auto raw=local::VideoNotes(owner,id);
      if (!raw.empty()) {
        auto notes=Json::parse(raw);
        ValidateNotes(notes);
        List preview;
        const auto& lines=notes.at("narration");
        for (const auto& line:lines) {
          preview.emplace_back(Map{{V("ms"),V(line[0].get<int>())},{V("text"),V(line[2].get<std::string>())}});
          if (preview.size()==3) break;
        }
        result={{V("ready"),V(true)},{V("preview"),V(preview)},
            {V("lines"),V(static_cast<int>(lines.size()))},{V("dialogue"),V(static_cast<int>(notes.at("dialogue").size()))}};
        for (auto field:{"seconds","tokens"})
          if (notes.contains(field)) result[V(field)]=V(notes.at(field).get<int64_t>());
      }
    } catch (...) { return {{V("error"),V("无法读取解说")}}; }
    summaries_[id]=result;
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
  static V Preview(const Json& curve,int64_t duration=0) {
    const auto values=curve.get<std::vector<double>>();
    size_t step=(values.size()+159)/160;
    List preview;
    int dark=0;
    for (size_t i=0;i<values.size();i+=step) {
      auto end=std::min(i+step,values.size());
      double sum=0;
      for (size_t j=i;j<end;++j) {
        sum+=values[j];
        if (values[j]<0.2) ++dark;
      }
      preview.emplace_back(sum/static_cast<double>(end-i));
    }
    if (!duration) return V(preview);
    return V(Map{{V("values"),V(preview)},{V("samples"),V(static_cast<int>(values.size()))},
                 {V("dark"),V(dark)},{V("duration"),V(duration)}});
  }
 public:
#ifdef PHUB_VIDEO_HOOKS
  void Install(const std::string& owner,const std::string& code) {
    auto hook=Hook::Read(code);
    local::VideoHooks(owner,hook.id,code);
    loaded_=false;
  }
  void Uninstall(const std::string& owner,const std::string& id) {
    Require(!id.empty() && id!=brightnessId);
    if (analysis_) {
      const auto& used=analysis_->Hooks();
      if (std::any_of(used.begin(),used.end(),[&](const Hook& h){return h.id==id;})) analysis_.reset();
    }
    local::VideoHooks(owner,id);
    loaded_=false;
  }
#endif
  void CancelPreparation() { if (prep_) prep_->Cancel(); }
  ~Library() { Close(); }
  void Close() {
    CancelPreparation();
    prep_.reset();
    summaries_.clear();
    hooks_.clear();
#ifdef PHUB_VIDEO_HOOKS
    loaded_=false;
#endif
    playback_.reset();
    analysis_.reset();
  }
  V Handle(HWND parent,const std::string& owner,const std::vector<Record*>& records,const std::string& action,const std::string& key,
           const std::string& root,bool frames,bool sound,const std::set<std::string>& external,bool resume,const std::string& destination,const std::string& asrDir={}) {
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
    auto target=config.address+" · "+config.model;
    const bool preparing=prep_ && prep_->active;
    const bool selected=prep_ && prep_->key==key;
    const bool localAction=action=="prepare" || action=="cancelPrep" || action=="deletePrep" ||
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
      if (action=="cancelPrep") {
        Require(selected);
        CancelPreparation();
      } else if (action=="prepare") {
        Require(!preparing && !busy && supported && !config.revision.empty() && destination==target);
        auto task=std::make_shared<Preparation>(owner,config.revision,key);
        Preparation::Start(task,path,asrDir);
        prep_=std::move(task);
      } else if (action=="deletePrep") {
        Require(!selected || !preparing);
        playback_.reset();
        const std::string empty;
        local::VideoNotes(owner,key,&empty);
        summaries_.erase(key);
        if (selected) prep_.reset();
      } else if (action=="cancelAnalysis") {
        Require(same);
        analysis_.reset();
      } else if (action=="redo") {
        Require(!busy && !preparing && (frames || sound || !external.empty()) && (!sound || model.installed));
        std::vector<Hook> hooks;
        for (const auto& hook:hooks_) if (external.count(hook.id)) {
          Require(sound || hook.meta.at("audio")==false);
          hooks.push_back(hook);
        }
        Require(hooks.size()==external.size());
        analysis_=std::make_unique<Analysis>(key,path,root,frames,sound,std::move(hooks),resume);
      } else if (action=="play" || action=="playPrepared") {
        Require(!busy && !preparing);
        std::unique_ptr<VideoWatch> watch;
        if (action=="playPrepared") {
          Require(supported && !config.revision.empty() && destination==target);
          auto notes=Json::parse(local::VideoNotes(owner,key));
          ValidateNotes(notes);
          auto guest=local::LoadGuest(owner);
          const auto& card=guest.Get(local::kBuiltin);
          auto persona="你是"+card.name+"。\n"+card.persona;
          watch=std::make_unique<VideoWatch>(owner,config.revision,std::move(persona),std::move(notes));
        }
        playback_.reset();
        auto next=std::make_unique<Offline>();
        next->Show(parent,path,std::move(watch));
        playback_=std::move(next);
      } else {
        Require(!same || !busy);
        if (same) analysis_.reset();
        if (action=="delete") {
          Require(!selected || !preparing);
          if (selected) prep_.reset();
          summaries_.erase(key);
          playback_.reset();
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
    result[V("rigWatch")]=V(true);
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
        auto trace=Trace(path+L".brightness");
        bool analyzed=trace.is_object();
        int progress=analysis_ && analysis_->key==id ? analysis_->progress.load() : 100;
        bool active=progress>=0 && progress<100;
        List plugins;
        bool hasFrames=analyzed && !trace.at("values").empty();
        bool hasAudio=analyzed && trace.contains("audioCurves");
        if (active ? analysis_->frames : hasFrames) plugins.emplace_back(brightnessId);
        List extra;
        if (active) for (const auto& hook:analysis_->Hooks()) plugins.emplace_back(hook.id);
        if (analyzed && trace.contains("extensions")) {
          for (const auto& curve:trace.at("extensions")) {
            if (!active) plugins.emplace_back(curve.at("id").get<std::string>());
            extra.emplace_back(Map{{V("id"),V(curve.at("id").get<std::string>())},
              {V("name"),V(curve.at("name").get<std::string>())},{V("values"),Preview(curve.at("values"))}});
          }
        }
        Map row{{V("extensionCurves"),V(extra)},{V("id"),V(id)},{V("title"),V("视频 · "+id.substr(0,8))},
          {V("active"),V(active)},{V("analyzing"),V(active)},{V("local"),V(true)},
          {V("bytes"),V(static_cast<int64_t>(bytes))},{V("percent"),V(active ? progress : 100)},
          {V("analysis"),V(analyzed)},{V("tracks"),V((hasFrames ? 1 : 0)+(hasAudio ? 3 : 0)+static_cast<int>(extra.size()))},{V("sound"),V(active ? analysis_->sound : hasAudio)},
          {V("plugins"),V(plugins)},{V("state"),V(active ? "分析中" : progress<0 ? "视频分析失败" : split ? "已下载 · 音视频分轨" : "已下载")}};
        if (analyzed && progress==100 && trace.contains("failedHooks")) {
          row[V("state")]=V("部分扩展分析失败");
          for (const auto& failed:trace.at("failedHooks"))
            std::get<List>(row.at(V("plugins"))).emplace_back(failed.get<std::string>());
        }
        if (!active) {
          char buffer[2114]{};
          auto file=std::filesystem::path(path).u8string();
          auto audio=std::filesystem::path(split ? AudioPath(path) : path).u8string();
          if (phub_analysis_plan(file.c_str(),audio.c_str(),buffer,sizeof(buffer))) {
            std::string plan(buffer);
            List selectedHooks;
            for (size_t i=1;i<plan.size();i+=64) selectedHooks.emplace_back(plan.substr(i,64));
            row[V("pendingAnalysis")]=V(Map{{V("sound"),V(plan[0]=='1')},{V("plugins"),V(selectedHooks)}});
          }
        }
        if (hasFrames) row[V("brightness")]=Preview(trace.at("values"),trace.at("duration").get<int64_t>());
        if (hasAudio) {
          List curves;
          for (const auto& curve:trace.at("audioCurves")) curves.emplace_back(Preview(curve));
          row[V("audioCurves")]=V(curves);
        }
        auto prep=Summary(owner,id);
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
