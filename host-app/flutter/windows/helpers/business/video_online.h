#pragma once
#include "../media/policy.h"
#include "../../../../plugins/phub_media/windows/codec.h"
#include "../../../../plugins/phub_media/windows/playback_request.h"
#include <cstring>

namespace phub::video::wire {
// Flutter only receives identifiers, playback state and compact events. The
// connection to a child window is resolved against the active account anew.
class Online {
  std::string account_,source_,session_;
  using Op=PlaybackOp;
  using Json=nlohmann::json;
  static Json Decode(const PlaybackReply& reply) {
    using media::Require;
    Require(reply.status!=PlaybackStatus::invalid);
    Require(reply.status!=PlaybackStatus::failed,"video_error");
    Require(reply.status==PlaybackStatus::success && reply.size && reply.size<=sizeof(reply.data),"stale_session");
    return Json::parse(reply.data,reply.data+reply.size);
  }
 public:
  bool Bound() const { return !session_.empty(); }
  static void Inspect(const PlaybackReply& result,Map& row) {
    if (result.status!=PlaybackStatus::success) return;
    const auto id=Decode(result).at("authorizedSourceId").get<std::string>();
    if (id.size()==48 && id.find_first_not_of("0123456789abcdef")==id.npos)
      row[V("authorizedSourceId")]=V(id);
  }
  template<class Exchange>
  V Open(const std::string& owner,const Map& args,const std::string& id,Exchange exchange) {
    using media::Require;
    Require(!args.count(V("id")) && !args.count(V("roleId")) && !args.count(V("destination")));
    const auto source=Field(args,"authorizedSourceId");
    PlaybackRequest request{};
    Require(source.size()==sizeof(request.source) && source.find_first_not_of("0123456789abcdef")==source.npos);
    Require(id.size()==sizeof(request.session));
    request.op=Op::attach;
    std::memcpy(request.source,source.data(),sizeof(request.source));
    std::memcpy(request.session,id.data(),sizeof(request.session));
    auto reply=Decode(exchange(request));
    Require(reply.at("session").at("id")==id,"stale_session");
    account_=owner;
    source_=source;
    session_=id;
    return Encode(reply);
  }
  template<class Exchange>
  V Action(const std::string& owner,const std::string& action,const Map& args,Exchange exchange) {
    using media::Require;
    const auto& token=std::get<Map>(args.at(V("session")));
    Require(Bound() && owner==account_ && session_==Field(token,"id"),"stale_session");
    Require(action!="watch","unsupported");
    Require(!args.count(V("roleId")) && !args.count(V("destination")) && !args.count(V("authorizedSourceId")));
    PlaybackRequest request{};
    std::memcpy(request.source,source_.data(),sizeof(request.source));
    std::memcpy(request.session,session_.data(),sizeof(request.session));
    request.generation=Number(token,"generation");
    if (action=="events") {
      request.op=Op::events;
      request.after=Number(args,"after");
      Require(request.after>=0);
    } else if (action=="close") request.op=Op::detach;
    else {
      Require(action=="command");
      const auto op=Field(args,"op");
      if (op=="play") request.op=Op::play;
      else if (op=="pause") request.op=Op::pause;
      else if (op=="seek") {
        request.op=Op::seek;
        request.value=static_cast<double>(Number(args,"positionMs"));
      } else if (op=="volume" || op=="speed") {
        request.op=op=="volume" ? Op::volume : Op::speed;
        auto real=std::get_if<double>(&args.at(V("value")));
        request.value=real ? *real : static_cast<double>(Number(args,"value"));
      } else Require(false);
    }
    auto result=Decode(exchange(request));
    Require(result.at("session").at("id")==session_,"stale_session");
    if (action=="close") *this={};
    return Encode(result);
  }
};
}  // namespace phub::video::wire
