#pragma once
#include "video_player.h"
#include "video_online.h"
#include "video_preview.h"
#include <flutter/standard_method_codec.h>

namespace phub::video {
namespace wire {
inline std::pair<std::string,std::string> Grant(const Map& args) {
  if (!args.count(V("roleId")) && !args.count(V("destination"))) return {};
  auto role=Field(args,"roleId"),dest=Field(args,"destination");
  Require(!role.empty() && !dest.empty());
  return {role,dest};
}
inline V PlayerAction(Offline& player,const std::string& owner,const std::string& action,const Map& args) {
  const auto& session=std::get<Map>(args.at(V("session")));
  const bool read=action=="events";
  Require(player.owner==owner && player.session.Valid(Field(session,"id"),Number(session,"generation"),read),
          "stale_session");
  if (read) {
    auto after=Number(args,"after");
    Require(after>=0);
    return Encode(player.session.Read(after));
  }
  if (action=="watch") {
    auto grant=Grant(args);
    player.Watch(grant.first,grant.second);
  } else if (action=="close") player.Close();
  else {
    Require(action=="command");
    const auto op=Field(args,"op");
    double value=0;
    if (op=="seek") value=static_cast<double>(Number(args,"positionMs"));
    if (op=="volume" || op=="speed") {
      auto real=std::get_if<double>(&args.at(V("value")));
      value=real ? *real : static_cast<double>(Number(args,"value"));
    }
    player.Command(op,value);
  }
  return Encode(player.session.Read());
}
inline Json Catalog(bool prep,bool audio,const std::vector<Hook>& hooks) {
  Json list=Json::array();
  auto add=[&](const std::string& id,const std::string& name,const std::string& grant,
               bool enabled,bool sound,const Json& outputs) {
    list.push_back({{"id",id},{"name",name},{"version",id==lightId ? "1.0.0" : "1"},
       {"digest",id==lightId ? brightnessId : id},{"bundled",true},{"enabled",enabled},{"grant",grant},
       {"inputs",Json::array()},{"outputs",outputs},{"audio",sound},{"requires",Json::array()}});
  };
  add(prepId,"AI 备课","语音识别、关键帧、对白、视频资料及模型调用",prep,false,Json::array({
    Output("dialogue","segment","对白"),Output("scene.description","segment","画面描述"),
    Output("scene.summary","summary","分段摘要")}));
  add(audioId,"声音分析","本机音轨",audio,true,Json::array({Output("activity","curve","声音活动"),
    Output("voice","curve","人声"),Output("whisper","curve","低语")}));
  add(lightId,"画面亮度","缩略图",true,false,Json::array({Output("brightness","curve","画面亮度")}));
  for (const auto& hook:hooks) {
    auto info=hook.meta;
    info["id"]=hook.ProducerId();
    info["digest"]=hook.id;
    info["enabled"]=!hook.code.empty();
    info["bundled"]=false;
    info["inputs"]=hook.InputsList();
    info["outputs"]=Json::array({hook.OutputSpec()});
    info["requires"]=Json::array();
    if (!info["inputs"].empty()) info["requires"].push_back(prepId);
    if (info["audio"]==true) info["requires"].push_back(audioId);
    list.push_back(std::move(info));
  }
  return list;
}
}  // namespace wire
}  // namespace phub::video
