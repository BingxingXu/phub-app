#pragma once
#include "godot_status.h"
#include "business/game_work.h"
#include <algorithm>
#include <utility>

namespace phub {
// Non-activating controls keep the game in the foreground. Only the runner
// receives button presses. The pipe never carries a consent or model command.
class GodotPilot {
  using Json = nlohmann::json;
  enum class Consent { none, companion, decision };
  HWND bar_ = nullptr, game_ = nullptr;
  std::wstring caption_, first_, second_, bubble_;
  int click_ = 0, down_ = 0, width_ = 0, height_ = 0, row_ = 0;
  bool listening_ = false, waiting_ = false;
  Consent consent_ = Consent::none;
  uint64_t expires_ = 0, pauseUntil_ = 0, silentUntil_ = 0;
  std::string owner_, app_, title_, silent_;
  local::GameGrant grant_;
  local::CompanionAccess access_;
  std::shared_ptr<local::RigSearch> search_ = std::make_shared<local::RigSearch>();
  local::GamePolicy policy_;
  std::unique_ptr<local::GameWork> work_;

  bool Active() const {
    return game_ && IsWindowVisible(game_) && !IsIconic(game_) && GetForegroundWindow()==game_;
  }
  int Hit(LPARAM l) const {
    int x=static_cast<short>(LOWORD(l)), y=static_cast<short>(HIWORD(l));
    if (x<0 || x>=width_ || y<height_-row_ || y>=height_) return 0;
    return second_.empty() || x<width_/2 ? 1 : 2;
  }
  static LRESULT CALLBACK Proc(HWND hwnd, UINT message, WPARAM w, LPARAM l) {
    if (message==WM_NCCREATE) {
      auto* init=reinterpret_cast<CREATESTRUCTW*>(l);
      SetWindowLongPtrW(hwnd,GWLP_USERDATA,reinterpret_cast<LONG_PTR>(init->lpCreateParams));
    }
    auto* self=reinterpret_cast<GodotPilot*>(GetWindowLongPtrW(hwnd,GWLP_USERDATA));
    if (self) switch (message) {
      case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
      case WM_LBUTTONDOWN:
        self->down_=self->Active() && (GetAsyncKeyState(VK_LBUTTON)&0x8000) ? self->Hit(l) : 0;
        return 0;
      case WM_LBUTTONUP:
        if (self->Active() && self->down_ && self->down_==self->Hit(l)) self->click_=self->down_;
        self->down_=0;
        return 0;
      case WM_PAINT: {
        PAINTSTRUCT ps{};
        HDC dc=BeginPaint(hwnd,&ps);
        auto old=SelectObject(dc,GetStockObject(DEFAULT_GUI_FONT));
        SetBkMode(dc,TRANSPARENT);
        SetTextColor(dc,GetSysColor(COLOR_WINDOWTEXT));
        RECT rect{0,0,self->width_,self->height_};
        FillRect(dc,&rect,GetSysColorBrush(COLOR_WINDOW));
        rect.bottom-=self->row_;
        if (!self->caption_.empty()) {
          RECT text=rect;
          InflateRect(&text,-6,-4);
          DrawTextW(dc,self->caption_.c_str(),-1,&text,DT_CENTER|DT_WORDBREAK|DT_END_ELLIPSIS|DT_NOPREFIX);
        }
        rect.top=rect.bottom;
        rect.bottom=self->height_;
        if (!self->second_.empty()) rect.right/=2;
        auto button=[dc](RECT area,const std::wstring& label) {
          DrawFrameControl(dc,&area,DFC_BUTTON,DFCS_BUTTONPUSH|DFCS_FLAT);
          DrawTextW(dc,label.c_str(),-1,&area,DT_CENTER|DT_VCENTER|DT_SINGLELINE|DT_NOPREFIX);
        };
        button(rect,self->first_);
        if (!self->second_.empty()) {
          rect.left=rect.right;
          rect.right=self->width_;
          button(rect,self->second_);
        }
        SelectObject(dc,old);
        EndPaint(hwnd,&ps);
        return 0;
      }
    }
    return DefWindowProcW(hwnd,message,w,l);
  }
  void Show(std::wstring caption,std::wstring first,std::wstring second={}) {
    if (!bar_) {
      WNDCLASSW type{};
      type.hInstance=GetModuleHandleW(nullptr);
      type.lpfnWndProc=Proc;
      type.lpszClassName=L"PHubGodotConsent";
      type.hCursor=LoadCursorW(nullptr,MAKEINTRESOURCEW(32649));
      RegisterClassW(&type);
      bar_=CreateWindowExW(WS_EX_TOOLWINDOW|WS_EX_NOACTIVATE|WS_EX_TOPMOST,type.lpszClassName,
          L"PHub",WS_POPUP,0,0,0,0,nullptr,nullptr,type.hInstance,this);
      if (!bar_) return;
    }
    RECT rect{};
    POINT origin{};
    if (!GetClientRect(game_,&rect) || !ClientToScreen(game_,&origin)) return;
    const auto dpi=GetDpiForWindow(game_);
    int row=MulDiv(32,dpi,96);
    int width=std::min<int>(rect.right,MulDiv(caption.empty() ? (second.empty()?84:172) : 324,dpi,96));
    int height=row*(caption.empty()?1:3);
    if (width<140 && !second.empty()) { ShowWindow(bar_,SW_HIDE); return; }
    if (caption!=caption_ || first!=first_ || second!=second_ || width!=width_ || height!=height_) {
      down_=0;
      caption_=std::move(caption); first_=std::move(first); second_=std::move(second);
      width_=width; height_=height; row_=row;
      InvalidateRect(bar_,nullptr,FALSE);
    }
    SetWindowPos(bar_,HWND_TOPMOST,origin.x+(rect.right-width)/2,origin.y,width,height,
                 SWP_NOACTIVATE|SWP_SHOWWINDOW);
  }
  void Revoke() {
    if (work_) {
      work_->Cancel();
      if (work_->done) work_.reset();
    }
    if (bar_) ShowWindow(bar_,SW_HIDE);
    listening_=waiting_=false;
    consent_=Consent::none;
    grant_={};
    silent_.clear();
    bubble_.clear();
    down_=click_=0;
  }
  void Say(std::wstring message) {
    bubble_=std::move(message);
    expires_=GetTickCount64()+8000;
  }
  std::string Event(const std::string& event,const Json& context,bool silent) {
    if (!Active() || !listening_ || waiting_ || consent_!=Consent::none || click_ || !local::CompanionCurrent(access_)) return "inactive";
    const auto now=GetTickCount64();
    if (silent) {
      silent_=event;
      silentUntil_=now+30000;
      return "stored";
    }
    auto job=std::make_unique<local::GameWork>();
    auto status=job->Begin(policy_,owner_,Active() && listening_,work_!=nullptr,false,20000,&access_);
    if (status!="accepted") return status;
    Json input{{"task","companion"},{"event",event},{"context",GodotStatus::GameContext(context)}};
    if (now<silentUntil_ && !silent_.empty()) input["previous"]=silent_;
    job->Start(owner_,title_,grant_,std::move(input),search_);
    work_=std::move(job);
    silent_.clear();
    return "accepted";
  }
  std::string Finish(GodotStatus& page,bool success) {
    std::string command;
    if (work_) {
      if (!success) work_->Cancel();
      else if (work_->Finish(owner_,waiting_ && page.AwaitingChoice() && Active()) && !work_->failure)
        command=page.Commit(work_->result,Active());
      if (work_->done) work_.reset();
    }
    waiting_=false;
    if (command.empty()) page.Disarm();
    if (command.empty()) Say(L"本次未执行操作");
    return command+"resume\n";
  }
  std::string Update(GodotStatus& page) {
    const auto now=GetTickCount64();
    const auto click=std::exchange(click_,0);
    if (now>=expires_) bubble_.clear();
    const auto observation=page.TakeObservation();
    if (listening_ && !click && !waiting_ && !observation.empty()) Event(observation,page.Context(),false);
    if (waiting_) {
      if (click || !page.Armed() || (!work_ && now>=pauseUntil_)) return Finish(page,false);
      if (!work_ && page.AwaitingChoice()) {
        auto job=std::make_unique<local::GameWork>();
        if (job->Begin(policy_,owner_,Active() && page.AwaitingChoice(),false,true,60000,&access_)!="accepted")
          return Finish(page,false);
        job->Start(owner_,title_,grant_.LocalStep(listening_),page.Decision(),search_);
        work_=std::move(job);
      }
      if (work_ && (work_->done || now>=work_->deadline)) return Finish(page,work_->done.load());
      Show(L"正在选择本次操作",L"取消帮玩");
      return {};
    }
    if (work_) {
      if (!work_->done && now>=work_->deadline) work_->Cancel();
      if (work_->done) {
        auto job=std::move(work_);
        if (job->Finish(owner_,listening_ && Active() && !click))
          Say(job->failure ? L"本次陪玩未完成" : local::Wide(job->result));
      }
    }
    if (consent_!=Consent::none && click) {
      auto consent=std::exchange(consent_,Consent::none);
      if (click==2) {
        if (consent==Consent::companion) {
          listening_=true;
          Say(L"陪玩已开启，切出游戏自动停止");
        } else if (!work_ && Active()) {
          const auto timeout=page.Arm();
          if (!timeout) return {};
          waiting_=true;
          pauseUntil_=now+timeout;
          Show(L"等待游戏暂停",L"取消帮玩");
          return "pause\n";
        }
      }
    } else if (click==1) {
      if (listening_) Revoke();
      else {
        grant_=local::GameGrant::Companion(owner_,app_);
        consent_=Consent::companion;
      }
    } else if (click==2 && !work_ && page.CanChoose()) consent_=Consent::decision;
    if (consent_==Consent::companion)
      Show(std::wstring(L"允许角色根据本局公开事件陪玩？")+grant_.Disclosure(),L"取消",L"允许陪玩");
    else if (consent_==Consent::decision)
      Show(listening_ ? L"允许当前陪玩角色使用本地模型执行一步操作？" :
                        L"允许本地模型根据当前公开局面选择并执行一步操作？",L"取消",L"允许一步");
    else Show(bubble_,listening_ ? L"停止陪玩" : L"陪玩",!work_ && page.CanChoose() ? L"帮玩一步" : L"");
    return {};
  }
 public:
  GodotPilot(std::string owner,std::string app,std::string title)
      : owner_(std::move(owner)), app_(std::move(app)), title_(std::move(title)) {}
  ~GodotPilot() {
    Revoke();
    if (bar_) DestroyWindow(bar_);
  }
  std::string Line(GodotStatus& page,const std::string& line) {
    auto reply=page.Line(line,[this](const std::string& event,const Json& context,bool silent) {
      return Event(event,context,silent);
    });
    if (page.Paused() && !waiting_) Revoke();
    return reply;
  }
  std::string Tick(HWND game,GodotStatus& page) {
    game_=game;
    if (!Active() || !page.Ready() || (page.Paused() && !waiting_)) {
      auto command=waiting_ ? Finish(page,false) : std::string{};
      Revoke();
      return command;
    }
    try {
      const auto current=local::CompanionSettings(owner_);
      if (!access_.Matches(current)) {
        auto command=waiting_ ? Finish(page,false) : std::string{};
        Revoke();
        access_=current;
        if (!current.allowed || !command.empty()) return command;
      }
      return Update(page);
    } catch (...) {
      if (waiting_) return Finish(page,false);
      Revoke();
      Say(L"当前无法启动陪玩");
      return {};
    }
  }
};
}  // namespace phub
