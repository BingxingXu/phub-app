#include "packages.h"
#include "../runner/phaser_window.h"

#include <shobjidl.h>
#include <shlobj.h>

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR arguments, int) {
  const auto* entry = phub::packages::Select(phub::packages::phaserGames,arguments);
  if (!entry) return 64;
  SetCurrentProcessExplicitAppUserModelID(entry->model);
  PhaserWindow game(*entry);
  game.SetQuitOnClose(true);
  if (!game.Open()) return 1;
  MSG msg{};
  while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
    TranslateMessage(&msg);
    DispatchMessageW(&msg);
  }
  game.Destroy();
  return game.Failed() ? 1 : 0;
}
