#pragma once
#include "video_plan.h"

namespace phub::video::wire {
inline int64_t Duration(const Json& notes,const Json& trace) {
  if (trace.contains("duration")) return trace.at("duration").get<int64_t>();
  if (notes.contains("duration")) return notes.at("duration").get<int64_t>();
  int64_t result=0;
  for (auto name:{"narration","dialogue","summaries"})
    if (notes.contains(name) && !notes.at(name).empty())
      result=std::max(result,notes.at(name).back().at(1).get<int64_t>());
  return result;
}
inline V Inspect(const std::string& action,const Map& args,const Json& notes,const Json& trace) {
  const auto duration=Duration(notes,trace);
  const auto tracks=Tracks(notes,trace);
  if (action=="listTracks") {
    Json rows=Json::array();
    for (const auto& track:tracks) rows.push_back(track.Describe());
    return Encode({{"durationMs",duration},{"tracks",std::move(rows)}});
  }
  using media::Require;
  Require(action=="preview");
  const auto& producer=PlanField<std::string>(args,"producer");
  const auto& id=PlanField<std::string>(args,"trackId");
  const auto* digest=args.count(V("digest")) ? &PlanField<std::string>(args,"digest") : nullptr;
  Require(!producer.empty() && !id.empty() && (!digest || !digest->empty()));
  auto number=[&](const char* name) -> int64_t {
    const auto it=args.find(V(name));
    Require(it!=args.end());
    if (const auto* value32=std::get_if<int32_t>(&it->second)) return *value32;
    const auto* value64=std::get_if<int64_t>(&it->second);
    Require(value64!=nullptr);
    return *value64;
  };
  const auto start=number("startMs"),end=number("endMs"),limit=number("limit");
  const auto offset=args.count(V("offset")) ? number("offset") : 0;
  Require(limit>=1 && limit<=64 && start>=0 && start<end && end<=duration+1 &&
          offset>=0 && offset<=2147483647);
  for (const auto& track:tracks) {
    if (track.spec.at("id")!=id ||
        (track.source.at("extension")!=producer && track.source.at("digest")!=producer)) continue;
    Require(!digest || track.source.at("digest")==*digest,"track_not_found");
    return Encode(track.Page(start,end,static_cast<size_t>(offset),static_cast<size_t>(limit)));
  }
  throw media::Denied{"track_not_found"};
}
}  // namespace phub::video::wire
