#include "registration.h"

namespace phub::media {
std::shared_ptr<Bridge> Register(Registry registry, const std::string& manifest, Approved approved) {
  Require(registry.method && registry.video, "unavailable");
  Restrict(approved,manifest);
  auto bridge=std::make_shared<Bridge>(std::move(approved));
  for (const auto* method : {"getNetworkSupport","getVideoSupport","createNetworkSession",
                             "request","authorizeService","requestWithOptions","clearNetworkSession","cancelRequest"}) {
    registry.method(method,[bridge,method](const auto& args) { return bridge->Invoke(method,args); });
  }
  registry.video("media-sources",[bridge](HWND canvas, const RECT& rect, const std::string& src,
                                        const std::string& sources, const std::string& tracks,
                                        KeysForPlayback keys,bool muted,Player::Event notify) {
    Tracks pair;
    std::function<bool()> prepared;
    if (keys) {
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
      Require(sources.empty() && tracks.empty());
      pair=bridge->OpenSingle(src);
      prepared=ClearKeySource::Start(pair,std::move(keys));
#else
      throw Denied{"unavailable"};
#endif
    } else pair=bridge->OpenTracks(src,sources,tracks);
    auto player=std::make_unique<Player>(canvas,rect,std::move(pair.video),std::move(notify),
                                         std::move(pair.audio),false,std::move(prepared));
    // A new player starts unmuted. Require SetMute only for explicit mute
    // requests, including on implementations without a volume service.
    if (muted) player->Mute(true);
    return player;
  });
  return bridge;
}
}  // namespace phub::media
