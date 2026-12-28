#include "registration.h"
#include "../video_transfer.h"
#include <iostream>

int main() {
  using namespace phub::media;
  try {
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
    Require(methods.size()==6 && bool(video));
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
