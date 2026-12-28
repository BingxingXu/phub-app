#include "registration.h"

namespace phub::media {
std::shared_ptr<Bridge> Register(Registry registry, const std::string& manifest, Approved approved) {
  Require(registry.method && registry.video, "unavailable");
  Restrict(approved,manifest);
  auto bridge=std::make_shared<Bridge>(std::move(approved));
  for (const auto* method : {"getNetworkSupport","getVideoSupport","createNetworkSession",
                             "requestWithOptions","clearNetworkSession","cancelRequest"}) {
    registry.method(method,[bridge,method](const auto& args) { return bridge->Invoke(method,args); });
  }
  registry.video("media-sources",[bridge](HWND canvas, const RECT& rect, const std::string& src,
                                        const std::string& sources, const std::string& tracks, bool muted, Player::Event notify) {
    auto pair=bridge->OpenTracks(src,sources,tracks);
    auto player=std::make_unique<Player>(canvas,rect,std::move(pair.video),std::move(notify),std::move(pair.audio));
    player->Mute(muted);
    return player;
  });
  return bridge;
}
}  // namespace phub::media
