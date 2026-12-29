#pragma once
// Include before any other Windows headers in both helper processes.
#include <winsock2.h>
#include <windows.h>
#include "lan_room.h"
#include "lan_session.h"
#include "packages.h"

namespace phub {
constexpr UINT kLanPrompt = WM_APP + 51;

struct WindowLan {
  explicit WindowLan(const packages::Game& game) : channel(room, Identity(game)) {}
  static std::string Identity(const packages::Game& game) {
    const auto project = packages::MarketProject(game.id);
    return project.empty() ? game.id : project;
  }

  // Show the native prompt on the UI thread, outside WebView and VM callbacks.
  void Prompt(HWND window, const wchar_t* title) {
    if (!channel.Asking()) return;
    const std::wstring question = std::wstring(L"允许《") + title +
        L"》在本次游戏中通过局域网或 Tailscale 查找房间、连接玩家并交换游戏数据吗？\n\n"
        L"其他玩家可能看到你的局域网地址。请只与信任的玩家联机。";
    channel.Answer(window && window == GetForegroundWindow() && !IsIconic(window) &&
        MessageBoxW(window, question.c_str(), L"PHub · 局域网联机",
                    MB_YESNO | MB_DEFBUTTON2 | MB_ICONQUESTION) == IDYES);
  }

  template<class Send>
  void Tick(HWND window, Send send) {
    channel.Tick([window] { return PostMessageW(window, kLanPrompt, 0, 0) != FALSE; },send);
  }

  LanRoom room;
  LanSession<LanRoom> channel;
};
}  // namespace phub
