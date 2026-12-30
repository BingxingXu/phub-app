#pragma once
#include "clear_key_source.h"
#include <nlohmann/json.hpp>

namespace phub::media {
// A levels transaction never changes the authorization declared on the element.
// Both slots are scoped to the mounted player and cleared on revocation/stop.
class QualityLicense {
  KeysForPlayback selected_,previous_;
 public:
  static KeysForPlayback Resolve(const nlohmann::json& request,bool licensed) {
    Require(request.contains("clearKey")==licensed);
    if (!licensed) return {};
    Require(!request.contains("mediaSources") && !request.contains("mediaTracks"));
    const auto& pair=request.at("clearKey");
    Require(pair.is_object() && pair.size()==2 && pair.contains("kid") && pair.contains("key") &&
            pair.at("kid").is_string() && pair.at("key").is_string());
    auto keys=std::make_shared<PlaybackKeys>();
    keys->kid=pair.at("kid").get<std::string>();
    keys->key=pair.at("key").get<std::string>();
    ClearKeyBinding level;
    level.Update(request.at("src").get<std::string>(),true,std::move(keys));
    return level.Get();
  }
  KeysForPlayback Current(const ClearKeyBinding& declared) const {
    auto initial=declared.Get();
    Require(!selected_ || initial);
    return selected_ ? selected_ : initial;
  }
  void Begin(KeysForPlayback next) {
    previous_=std::move(selected_);
    selected_=std::move(next);
  }
  void Rollback() { selected_=std::move(previous_); }
  void Commit() { previous_.reset(); }
  void Clear() { selected_.reset(); previous_.reset(); }
};
}  // namespace phub::media
