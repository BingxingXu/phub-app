#pragma once
#include "player.h"
#include "clear_key_source.h"

namespace phub::media {
// Registration boundary for a native Lynx window. Its worker queue invokes
// the method handlers and delivers the result to the page's LynxCallback.
// The video factory runs on the window thread and owns no Dart objects.
using Handler = std::function<std::string(const std::vector<std::string>&)>;
using VideoFactory = std::function<std::unique_ptr<Player>(
    HWND, const RECT&, const std::string&, const std::string&, const std::string&, KeysForPlayback,
    bool, Player::Event)>;
struct Registry {
  std::function<void(const std::string&, Handler)> method;
  std::function<void(const std::string&, VideoFactory)> video;
};
std::shared_ptr<Bridge> Register(Registry registry, const std::string& verified_manifest, Approved approved);
}  // namespace phub::media
