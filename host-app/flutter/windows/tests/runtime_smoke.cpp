#include <windows.h>
#include <iostream>
#include "../runner/runtime_manager.h"

#ifdef PHUB_GODOT_BRIDGE
#include "../helpers/godot_status.h"
#include "../../../native/rig-runtime/rig.h"

static bool CheckTransport() {
  struct Pipe {
    HANDLE read=nullptr,write=nullptr;
    bool Open() {
      DWORD mode=PIPE_NOWAIT;
      return CreatePipe(&read,&write,nullptr,65536) &&
             SetNamedPipeHandleState(write,&mode,nullptr,nullptr);
    }
    ~Pipe() {
      if (read) CloseHandle(read);
      if (write) CloseHandle(write);
    }
  } a,b;
  if (!a.Open() || !b.Open()) return false;
  using Endpoint=std::unique_ptr<void,decltype(&phub_godot_free)>;
  Endpoint host(phub_godot_open(reinterpret_cast<uintptr_t>(a.read),reinterpret_cast<uintptr_t>(b.write)),
                phub_godot_free);
  Endpoint game(phub_godot_open(reinterpret_cast<uintptr_t>(b.read),reinterpret_cast<uintptr_t>(a.write)),
                phub_godot_free);
  if (!host || !game) return false;
  uint8_t bytes[65536];
  auto receive=[&](const Endpoint& endpoint,const char* expected) {
    auto n=phub_godot_read(endpoint.get(),bytes,sizeof(bytes));
    return n>=0 && std::string(reinterpret_cast<char*>(bytes),static_cast<size_t>(n))==expected;
  };
  auto send=[](const Endpoint& endpoint,const std::string& input) {
    return phub_godot_write(endpoint.get(),reinterpret_cast<const uint8_t*>(input.data()),input.size())==0;
  };
  if (!receive(host,"") || !send(game,"PHUB_ENGINE 4.4.1\nPHUB_FRAME 4.4.1\n") ||
      !receive(host,"PHUB_ENGINE 4.4.1") || !receive(host,"PHUB_FRAME 4.4.1") ||
      !send(host,"pause\nresume\n") || !receive(game,"pause") || !receive(game,"resume")) return false;
  // More than one pipe's capacity, including a full frame and a suffix.
  // Polling the writer retries pending bytes without repeating the prefix.
  const auto large=std::string(65535,'x');
  if (!send(game,"prefix\n") || !send(game,large+"\n") || !send(game,"suffix\n") ||
      !receive(host,"prefix") || !receive(game,"") || !receive(host,large.c_str()) ||
      !receive(game,"") || !receive(host,"suffix")) return false;
  game.reset();
  if (GetFileType(a.write)!=FILE_TYPE_PIPE || !CloseHandle(a.write)) return false;
  a.write=nullptr;
  return phub_godot_read(host.get(),bytes,sizeof(bytes))<0;
}

static bool CheckOrbit() {
  phub::GodotStatus page;
  page.Line("PHUB_ENGINE 4.4.1");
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
  if (!CheckTransport()) return 21;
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
