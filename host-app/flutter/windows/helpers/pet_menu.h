#pragma once
#include <windows.h>

namespace phub::pet {
constexpr UINT kShow = 0x7241, kHide = 0x7242, kReset = 0x7243;
constexpr wchar_t kRequest[] = L"PHub.DesktopPet.Command";
inline HMENU Options() {
  HMENU menu = CreatePopupMenu();
  AppendMenuW(menu, MF_STRING, kShow, L"显示桌宠");
  AppendMenuW(menu, MF_STRING, kHide, L"隐藏桌宠");
  AppendMenuW(menu, MF_STRING, kReset, L"重置桌宠位置");
  return menu;
}
inline void Install(HWND window) {
  HMENU bar = GetMenu(window);
  if (!bar) bar = CreateMenu();
  AppendMenuW(bar, MF_POPUP, reinterpret_cast<UINT_PTR>(Options()), L"角色陪伴");
  SetMenu(window, bar);
  DrawMenuBar(window);
}
inline bool IsCommand(WPARAM code) { return code >= kShow && code <= kReset; }
// Host polls only its own live helper windows. No external target handle or model is accepted.
inline bool Forward(HWND window, UINT message, WPARAM code) {
  if (message != WM_COMMAND || !IsCommand(code)) return false;
  SetPropW(window, kRequest, reinterpret_cast<HANDLE>(code));
  return true;
}
}  // namespace phub::pet
