#include "registration.h"
#include "../video_transfer.h"
#include <iostream>

namespace {
using namespace phub::video;
LRESULT CALLBACK MailboxWindow(HWND hwnd,UINT message,WPARAM w,LPARAM l) {
  if (message==kVideoControl) {
    auto* child=reinterpret_cast<Transfer*>(GetWindowLongPtrW(hwnd,GWLP_USERDATA));
    return child->Receive(w,[](const PlaybackRequest& request) {
      PlaybackReply reply{};
      if (request.op==PlaybackOp::seek && request.value==4000 && request.epoch==23)
        reply.status=PlaybackStatus::success;
      return reply;
    }) ? 1 : 0;
  }
  return DefWindowProcW(hwnd,message,w,l);
}
void CheckControl() {
  using phub::media::Require;
  Transfer parent,child;
  HANDLE other=nullptr;
  auto process=GetCurrentProcess();
  auto raw=parent.Create();
  Require(raw && DuplicateHandle(process,raw,process,&other,0,FALSE,DUPLICATE_SAME_ACCESS));
  Require(SetEnvironmentVariableW(L"PHUB_VIDEO",std::to_wstring(reinterpret_cast<uintptr_t>(other)).c_str()) &&
          child.Attach());
  WNDCLASSW wc{};
  wc.lpfnWndProc=MailboxWindow;
  wc.hInstance=GetModuleHandleW(nullptr);
  wc.lpszClassName=L"PHub.Media.TransferTest";
  Require(RegisterClassW(&wc)!=0);
  auto hwnd=CreateWindowW(wc.lpszClassName,L"",0,0,0,0,0,HWND_MESSAGE,nullptr,wc.hInstance,nullptr);
  Require(hwnd!=nullptr);
  SetWindowLongPtrW(hwnd,GWLP_USERDATA,reinterpret_cast<LONG_PTR>(&child));
  Require(!SendMessageW(hwnd,kVideoControl,1,0));
  PlaybackRequest request{};
  request.epoch=23;
  request.op=PlaybackOp::seek;
  request.value=4000;
  Require(parent.Exchange(hwnd,request).status==PlaybackStatus::success);
  Require(!SendMessageW(hwnd,kVideoControl,1,0));
  DestroyWindow(hwnd);
  Require(parent.Exchange(hwnd,request).status==PlaybackStatus::stale);
}
}  // namespace

int main() {
  using namespace phub::media;
  try {
    CheckControl();
    {
      using namespace phub::video;
      Record state{};
      Access lock(&state);
      Require(bool(lock) && !Access(&state));
      state.candidate=47;
      Require(!Command(state,"download",Key(48)));
      Require(Command(state,"download",Key(47)) && state.jobs[0].state==starting);
      state.candidate=48;
      Require(!Command(state,"pause",Key(48)) && Command(state,"pause",Key(47)));
      Require(Command(state,"resume",Key(47)) && state.jobs[0].state==starting);
      Require(Command(state,"downloadUnmetered",Key(48)) && !Command(state,"download",Key(48)));
      Require(state.jobs[1].state==starting && state.jobs[1].order>state.jobs[0].order);
      Require(state.jobs[1].unmetered && !state.jobs[0].unmetered);
      state.jobs[1].state=waitingNetwork;
      Require(Command(state,"pause",Key(48)) && state.jobs[0].state==starting);
      Require(Command(state,"resume",Key(48)) && state.jobs[1].unmetered);
      for (size_t i=2;i<kMaxDownloads;++i) {
        state.candidate=47+i;
        Require(Command(state,"download",Key(state.candidate)));
      }
      state.candidate=99;
      Require(!Candidate(state) && !Command(state,"download",Key(99)));
      state.jobs[0].state=publishing;
      Require(!Command(state,"discard",Key(47)));
      state.jobs[0].state=failed;
      Require(Command(state,"discard",Key(47)) && state.jobs[0].state==discarding);
    }
    std::map<std::string,Handler> methods;
    VideoFactory video;
    Registry registry{
      [&](const std::string& name, Handler handler) { methods.emplace(name,std::move(handler)); },
      [&](const std::string& name, VideoFactory factory) {
        Require(name=="media-sources"); video=std::move(factory);
      }
    };
    auto bridge=Register(registry,"{}",Approved{});
    Require(methods.size()==8 && methods.count("request") && methods.count("authorizeService") && bool(video));
    Require(methods.at("getNetworkSupport")({}).find("\"capabilities\":{}")!=std::string::npos);
    Require(methods.at("getVideoSupport")({}).find("unavailable")!=std::string::npos);
    const auto id=NewHandle();
    WithSecretLock(id,[&] {
      Require(ReadSecret(id).empty());
      WriteSecret(id,"synthetic");
      auto restored=ReadSecret(id);
      EraseSecret(id);
      Require(restored=="synthetic" && ReadSecret(id).empty());
    });
    bridge->Close();
    std::cout<<"Native registration and DPAPI smoke PASS"<<std::endl;
    return 0;
  } catch (...) {
    std::cerr<<"Native media smoke failed"<<std::endl;
    return 1;
  }
}
