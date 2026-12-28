#include <windows.h>
#include <iostream>
#include "../runner/runtime_manager.h"

#ifdef PHUB_GODOT_BRIDGE
#include "../helpers/godot_status.h"
static bool CheckOrbit() {
  phub::GodotStatus page;
  page.Line("PHUB_FRAME 4.4.0");
  page.Line("PHUB_PUBLISH {}");
  page.Line(R"(PHUB_PUBLISH {"seq":1,"score":2,"paused":false,"actions":["invalid"],"phase":"playing"})");
  page.Line("PHUB_FRAME 4.4.1");
  if (page.Ready()) return false;
  page.Line(R"(PHUB_PUBLISH {"seq":1,"score":0,"paused":false,"actions":[],"phase":"playing"})");
  if (!page.Ready()) return false;
  page.Line(R"(PHUB_AGENT {"id":1,"v":1,"op":"init","data":{"version":1,"description":"点亮星环"}})");
  const auto update = R"(PHUB_AGENT {"id":2,"v":1,"op":"updateContext","data":{"score":0,"phase":"playing"}})";
  if (page.Line(update).find("\"ok\"")==std::string::npos || !page.HasContext()) return false;
  if (page.Line(update).find("invalid_argument")==std::string::npos) return false;
  page.Line(R"(PHUB_PUBLISH {"seq":2,"score":0,"paused":true,"actions":[],"phase":"playing"})");
  return !page.HasContext();
}
#endif

namespace {
bool Await(phub::RuntimeManager& manager, const std::string& state, DWORD timeout) {
  const auto deadline = GetTickCount64() + timeout;
  do {
    manager.Poll();
    const auto list = manager.Sessions();
    if (list.size() != 1 || list.front().state == "failed") return false;
    if (list.front().state == state) return true;
    Sleep(25);
  } while (GetTickCount64() < deadline);
  return false;
}
}  // namespace

// Run in the installed Windows directory. This executable never starts Flutter.
int main(int argc, char** argv) {
#ifdef PHUB_GODOT_BRIDGE
  if (!CheckOrbit()) return 20;
#endif
  phub::RuntimeManager manager;
  if (manager.Active() || manager.Open("../PHubWeb.exe") || manager.Control("x", 1, true)) return 1;
  if (argc != 2) return 2;
  const auto* opened = manager.Open(argv[1]);
  if (!opened || opened->state != "opening") return 3;
  const auto first = *opened;
  if (manager.Control(first.session, first.generation + 1, true)) return 4;
  if (!Await(manager, "ready", 32000)) return 5;
  auto* reused = manager.Open(argv[1]);
  if (!reused || reused->session != first.session || manager.Sessions().size() != 1) return 6;
  if (!manager.Control(first.session, first.generation, true) || !Await(manager, "closed", 5000)) return 7;
  if (manager.Active() || manager.Control(first.session, first.generation, true)) return 8;
  auto* next = manager.Open(argv[1]);
  if (!next || next->generation <= first.generation || manager.Control(first.session, first.generation, true)) return 9;
  if (!manager.Control(next->session, next->generation, true) || !Await(manager, "closed", 5000)) return 10;
  std::cout << "open, ready, reuse, close, stale generation and early close OK\n";
  return 0;
}
