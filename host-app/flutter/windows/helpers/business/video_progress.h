#pragma once
#include "../../../../plugins/phub_media/windows/codec.h"
#include <optional>

namespace phub::video::wire {
// Owned by the host's UI thread. A full read publishes phase transitions,
// completion, failures and refreshed track metadata.
struct AnalysisJob {
  std::string owner,id,token;

  template<class Preparation,class Analysis>
  std::optional<V> Progress(const std::string& account,const Map& args,Preparation* prep,
                            const Analysis* analysis) const {
    if (owner!=account || id.empty() || token.empty()) return {};
    const auto it=args.find(V("progressOnly"));
    const auto* request=it==args.end() ? nullptr : std::get_if<Map>(&it->second);
    if (!request) return {};
    const auto* video=Get<std::string>(*request,"id");
    const auto* job=Get<std::string>(*request,"jobId");
    const auto* preparing=Get<bool>(*request,"preparing");
    if (!video || !job || !preparing || *video!=id || *job!=token) return {};
    Map row;
    if (prep) {
      // Even an inactive preparation needs a full read to publish its
      // result before the local analysis takes over the same job ID.
      if (!*preparing || prep->key!=id || !prep->active) return {};
      auto stage=prep->Status(true);
      if (stage.empty() || !prep->active) return {};
      row.emplace(V("stage"),V(std::move(stage)));
    } else {
      if (*preparing || !analysis || analysis->key!=id) return {};
      const int percent=analysis->progress.load();
      if (percent<0 || percent>=100) return {};
      row.emplace(V("percent"),V(percent));
    }
    row.emplace(V("id"),V(id));
    row.emplace(V("jobId"),V(token));
    Map result;
    result.emplace(V("progress"),V(std::move(row)));
    return V(std::move(result));
  }
 private:
  template<class T> static const T* Get(const Map& map,const char* key) {
    const auto it=map.find(V(key));
    return it==map.end() ? nullptr : std::get_if<T>(&it->second);
  }
};
}  // namespace phub::video::wire
