#pragma once
#include "watch_clock.h"
#include <cstring>

namespace phub::video {
// One Rig invocation per turn. The only outbound operation permitted here
// is a nonstreaming model request. Credentials stay in the Windows host.
class WatchAgentTurn : public WatchClock::Reply {
  virtual std::string Model(const Json& body)=0;
  static ptrdiff_t Exchange(void* context,const uint8_t* data,size_t size,uint8_t* output,size_t capacity) {
    auto& turn=*static_cast<WatchAgentTurn*>(context);
    try {
      if (turn.cancelled) return -1;
      auto request=Json::parse(data,data+size);
      if (request.at("op")!="model") return -1;
      const auto& messages=request.at("body").at("messages");
      if (!messages.is_array() || messages.empty() || !turn.Current()) return -1;
      auto response=turn.Model({{"messages",messages},{"stream",false},{"tools",Json::array()}});
      if (turn.cancelled || response.size()>capacity) return -1;
      std::memcpy(output,response.data(),response.size());
      return static_cast<ptrdiff_t>(response.size());
    } catch (...) { return -1; }
  }
 public:
  template<class Rig>
  void Run(const Json& request,Rig rig) noexcept {
    try {
      if (!cancelled) {
        auto input=request.dump();
        std::vector<uint8_t> buffer(512*1024);
        auto size=rig(reinterpret_cast<const uint8_t*>(input.data()),input.size(),this,
                      Exchange,buffer.data(),buffer.size());
        if (size<=0 || static_cast<size_t>(size)>buffer.size()) failed=true;
        else if (!cancelled) {
          Json reply=Json::parse(buffer.begin(),buffer.begin()+size);
          const auto& text=reply.at("text").get_ref<const std::string&>();
          if (text.find('\0')!=std::string::npos) failed=true;
          else if (Current() && reply.at("bullet").get<bool>()) answer=Limited(text,100);
        }
      }
    } catch (...) { failed=true; }
    finished=true;
  }
};
}  // namespace phub::video
