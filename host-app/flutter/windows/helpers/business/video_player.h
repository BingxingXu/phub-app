#pragma once
#include "video_watch.h"
#include "../media/player.h"
#include "../../../../plugins/phub_media/windows/session.h"
#include <commctrl.h>
#include <bcrypt.h>

namespace phub::video {
inline std::string NewHandle() {
  uint64_t data[2]{};
  Require(BCryptGenRandom(nullptr,reinterpret_cast<PUCHAR>(data),sizeof(data),
                          BCRYPT_USE_SYSTEM_PREFERRED_RNG)==0);
  return Key(data[0])+Key(data[1]);
}
inline Json ReadNotes(const std::string& owner,const std::string& key,const std::string& fingerprint) {
  auto data=local::VideoNotes(owner,key);
  if (data.empty()) return {};
  auto notes=Json::parse(data);
  if (notes.contains("fingerprint") && notes.at("fingerprint")!=fingerprint) return {};
  ValidateNotes(notes);
  return notes;
}
inline std::string Destination(const local::CustomModel& config) {
  return config.address+" · "+config.model;
}

// All MFPlay callbacks and window messages arrive on the creating STA.
// A closed native window retains only its bounded final event history.
class Offline : public std::enable_shared_from_this<Offline> {
  Framework framework_;
  HWND window_=nullptr,caption_=nullptr;
  HMENU roles_=nullptr;
  std::vector<std::pair<std::string,std::string>> choices_;
  std::unique_ptr<media::Player> player_;
  bool ready_=false,seeking_=false,buffering_=false,wanted_=true,terminal_=false;
  std::shared_ptr<const WatchProfile> choosing_;
  std::unique_ptr<VideoWatch> watch_;
  std::wstring path_,last_;
  void Suspend(bool seek=false) {
    if (watch_) watch_->Cancel(seek);
    if (caption_ && !last_.empty()) {
      SetWindowTextW(caption_,L"");
      last_.clear();
    }
  }
  void UpdateCaption() {
    if (!watch_ || !session.playing || !Foreground() || seeking_ || buffering_ || choosing_) {
      Suspend();
      return;
    }
    auto text=local::Wide(watch_->Tick(session.position,session.duration));
    if (text!=last_) { SetWindowTextW(caption_,text.c_str()); last_=std::move(text); }
  }
  void Layout() {
    RECT rect{};
    if (!window_ || !GetClientRect(window_,&rect) || !rect.right || !rect.bottom) return;
    if (watch_) {
      LONG height=std::min(78L,rect.bottom/3);
      rect.bottom-=height;
      MoveWindow(caption_,0,rect.bottom,rect.right,height,TRUE);
    }
    ShowWindow(caption_,watch_ ? SW_SHOWNOACTIVATE : SW_HIDE);
    if (player_) player_->SetBounds(rect);
  }
  void Menu() {
    choices_.clear();
    while (GetMenuItemCount(roles_)>0) DeleteMenu(roles_,0,MF_BYPOSITION);
    AppendMenuW(roles_,MF_STRING|(!watch_ ? MF_CHECKED : 0),1,L"关闭陪看");
    const auto guest=local::LoadGuest(owner);
    for (const auto& role:guest.Roles()) {
      choices_.emplace_back(role.id,role.name);
      auto name=local::Wide(role.name);
      std::replace(name.begin(),name.end(),L'&',L'＆');
      AppendMenuW(roles_,MF_STRING|(session.role==role.id ? MF_CHECKED : 0),choices_.size()+1,name.c_str());
    }
  }
  void Pick(size_t index) {
    if (choosing_) return;
    if (!index) return Watch({},{});
    if (index>choices_.size()) return;
    auto choice=choices_[index-1];
    auto grant=std::make_shared<WatchProfile>(local::LoadGuest(owner).Get(choice.first));
    Require(choice.second==grant->name,"role_unavailable");
    auto config=local::CustomModel::Load(owner);
    auto dest=Destination(config);
    Require(!config.revision.empty());
    auto prompt=local::Wide("邀请 "+choice.second+" 陪看？\n将角色资料、标题、播放位置、近期对白、画面描述、分析轨道和近期回应发送至 "+
                            dest+"。服务商可能按用量计费。");
    // The modal dialog pumps messages. Recheck lifetime and authorization after it closes.
    auto before=session.Read().at("session");
    Suspend();
    choosing_=grant;
    int accepted=MessageBoxW(window_,prompt.c_str(),L"确认 AI 陪看",MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2);
    if (choosing_!=grant) return;
    choosing_.reset();
    if (accepted==IDYES && !session.closed && before==session.Read().at("session") && Foreground()) {
      Require(local::CustomModel::Load(owner).revision==config.revision);
      Watch(choice.first,dest,grant.get());
    }
  }
  bool Clock() {
    if (!ready_ || seeking_ || !player_) return false;
    try {
      session.position=std::min(session.duration,player_->Position());
      return true;
    } catch (const media::Denied&) { return false; }
  }
  void Event(const std::string& name) {
    if (!player_ || session.closed || terminal_) return;
    if (name=="loaded") {
      session.duration=player_->Duration();
      ready_=true;
      session.Emit("ready");
      if (wanted_) player_->Play(); else session.Emit("paused");
    } else if (name=="play") {
      session.Emit("playing");
    } else if (name=="pausing" || name=="pause") {
      Clock();
      Suspend();
      if (name=="pausing" || session.playing) session.Emit("paused",true);
    } else if (name=="seeking") {
      seeking_=true;
      Suspend(true);
      session.Emit("buffering",true);
    } else if (name=="seeked") {
      seeking_=false;
      Suspend(true);
      Clock();
      session.Emit("seeked");
    } else if (name=="buffering" || name=="buffered") {
      buffering_=name=="buffering";
      if (buffering_) Suspend();
      session.Emit(buffering_ ? "buffering" : session.playing ? "playing" : "paused");
    } else if (name=="ended" || name=="error") {
      Suspend(true);
      if (name=="ended") session.position=session.duration;
      terminal_=true;
      session.Emit(name,true,name=="error" ? "video_error" : "");
      PostMessageW(window_,WM_CLOSE,0,0);
    }
  }
  static LRESULT CALLBACK Proc(HWND hwnd,UINT msg,WPARAM key,LPARAM data,UINT_PTR,DWORD_PTR context) {
    auto* self=reinterpret_cast<Offline*>(context);
    auto hold=self->weak_from_this().lock();
    try {
      if (msg==WM_DESTROY) {
        self->Suspend(true);
        KillTimer(hwnd,1);
        self->watch_.reset();
        self->player_.reset();
        self->window_=nullptr;
        self->session.Emit("closed",!self->terminal_);
        RemoveWindowSubclass(hwnd,Proc,1);
      } else if ((msg==WM_ACTIVATE && LOWORD(key)==WA_INACTIVE) ||
                 (msg==WM_POWERBROADCAST && key==PBT_APMSUSPEND) ||
                 (msg==WM_SIZE && key==SIZE_MINIMIZED)) {
        self->Suspend();
      } else if (self->player_ && msg==WM_SIZE && key!=SIZE_MINIMIZED) {
        self->Layout();
      } else if (msg==WM_INITMENUPOPUP && reinterpret_cast<HMENU>(key)==self->roles_) {
        try { self->Menu(); } catch (...) { self->choices_.clear(); }
      } else if (msg==WM_COMMAND && !data && LOWORD(key)>0) {
        try { self->Pick(LOWORD(key)-1); }
        catch (...) {
          if (self->window_) MessageBoxW(hwnd,L"请检查角色、分析结果和模型设置。",L"无法开启陪看",MB_OK);
        }
        return 0;
      } else if (self->player_ && msg==WM_TIMER && key==1) {
        if (self->session.playing && !self->seeking_ && !self->buffering_) {
          auto prior=self->session.position;
          if (self->Clock()) {
            if (prior!=self->session.position) self->session.Emit("progress");
            self->UpdateCaption();
          } else self->Suspend();
        }
      } else if (self->player_ && msg==WM_KEYDOWN) {
        if (key==VK_ESCAPE) PostMessageW(hwnd,WM_CLOSE,0,0);
        if (key==VK_SPACE && !(data&(1L<<30))) self->Command(self->session.playing ? "pause" : "play",0);
        if ((key==VK_LEFT || key==VK_RIGHT) && self->ready_) {
          auto at=self->session.position+(key==VK_LEFT ? -5000 : 5000);
          self->Command("seek",static_cast<double>(std::clamp<int64_t>(at,0,self->session.duration)));
        }
      }
    } catch (...) {
      self->terminal_=true;
      self->session.Emit("error",true,"video_error");
      PostMessageW(hwnd,WM_CLOSE,0,0);
    }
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
  const std::string owner,key;
  Session session{NewHandle()};
  Offline(std::string account,std::string id):owner(std::move(account)),key(std::move(id)) {}
  bool Foreground() const { return window_ && !IsIconic(window_) && GetForegroundWindow()==window_; }
  void Command(const std::string& op,double value) {
    Require(player_ && !session.closed && !terminal_);
    if (op=="play" || op=="pause") {
      wanted_=op=="play";
      if (!ready_) { if (!wanted_) session.Emit("paused",true); return; }
      if (wanted_) player_->Play(); else player_->Pause();
      return;
    }
    Require(ready_ && std::isfinite(value));
    if (op=="seek") {
      Require(value>=0 && value<=session.duration && std::floor(value)==value);
      player_->Seek(static_cast<int64_t>(value));
    } else if (op=="speed") {
      Require(value>=0.25 && value<=4);
      player_->Speed(static_cast<float>(value));
    } else if (op=="volume") {
      Require(value>=0 && value<=1);
      player_->Volume(static_cast<float>(value));
    } else Require(false);
  }
  void RevokeRole(const std::string& role) {
    choices_.clear();
    if (choosing_ && choosing_->id==role) choosing_.reset();
    if (!session.closed && session.role==role) Watch({},{});
  }
  void Watch(const std::string& role,const std::string& dest,const WatchProfile* grant=nullptr) {
    Require(!session.closed && (!terminal_ || role.empty()) && role.empty()==dest.empty());
    std::unique_ptr<VideoWatch> next;
    if (!role.empty()) {
      Require(phub_video_prep_enabled() && (!local::LoginConfigured() || local::RestoreAccount().owner==owner));
      auto config=local::CustomModel::Load(owner);
      Require(!config.revision.empty() && Destination(config)==dest,"grant_changed");
      auto guest=local::LoadGuest(owner);
      const auto& installed=guest.Roles();
      const auto card=std::find_if(installed.begin(),installed.end(),[&](const local::Role& r){ return r.id==role; });
      Require(card!=installed.end() && (!grant || grant->Matches(*card)),"role_unavailable");
      auto fingerprint=Fingerprint(path_);
      auto notes=ReadNotes(owner,key,fingerprint);
      auto trace=Trace(path_+L".brightness",fingerprint);
      if (!notes.is_object()) {
        auto tracks=Tracks(notes,trace);
        Require(std::any_of(tracks.begin(),tracks.end(),[](const Track& t){return !t.rows->empty();}),"no_tracks");
        notes={{"dialogue",Json::array()},{"narration",Json::array()}};
      }
      notes["analysis"]=std::move(trace);
      next=std::make_unique<VideoWatch>(owner,config.revision,*card,std::move(notes));
    }
    Suspend(true);
    watch_=std::move(next);
    session.role=role;
    session.Emit("watch",true);
    Layout();
  }
  void Show(HWND parent,const std::wstring& path,const std::string& role,const std::string& destination) {
    path_=path;
    auto video=Local(path);
    auto sound=HasAudio(path) ? Local(AudioPath(path)) : media::Fetch{};
    window_=CreateWindowExW(0,L"STATIC",L"PHub · 空格播放或暂停 · 左右键跳转 · Esc 关闭",
        WS_OVERLAPPEDWINDOW|WS_CLIPCHILDREN,CW_USEDEFAULT,CW_USEDEFAULT,840,520,
        parent,nullptr,GetModuleHandleW(nullptr),nullptr);
    Require(window_ && SetWindowSubclass(window_,Proc,1,reinterpret_cast<DWORD_PTR>(this)));
    auto menu=CreateMenu();
    roles_=CreatePopupMenu();
    Require(menu && roles_ && AppendMenuW(menu,MF_POPUP,reinterpret_cast<UINT_PTR>(roles_),L"AI 陪看(&W)") &&
            SetMenu(window_,menu));
    RECT rect{};
    Require(GetClientRect(window_,&rect));
    caption_=CreateWindowExW(0,L"STATIC",L"",WS_CHILD|SS_CENTER|SS_NOPREFIX,
        0,0,0,0,window_,nullptr,GetModuleHandleW(nullptr),nullptr);
    Require(caption_!=nullptr);
    player_=std::make_unique<media::Player>(window_,rect,std::move(video),[this](const char* event) {
      try { Event(event); } catch (...) { Event("error"); }
    },std::move(sound),true);
    if (!role.empty() || !destination.empty()) Watch(role,destination);
    Require(SetTimer(window_,1,250,nullptr)!=0);
    ShowWindow(window_,SW_SHOW);
    SetForegroundWindow(window_);
  }
  void Close() { if (window_) DestroyWindow(window_); }
  ~Offline() { Close(); }
};
}  // namespace phub::video
