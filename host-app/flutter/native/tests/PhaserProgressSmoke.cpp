// Link with the Mac runtime and run in host-app/native/phaser-runtime.
#include "../shared/phaser_progress.h"
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>

namespace {
constexpr char scene[] = R"JS(
  const canvas = document.createElement('canvas');
  canvas.width = 96;
  canvas.height = 64;
  const ctx = canvas.getContext('2d');
  ctx.fillStyle = '#00ff00';
  ctx.fillRect(0,0,96,64);
  __phPresent(canvas);
  phub.game.ready();
  phub.game.ready();
  Promise.all([
    phub.agent.setRecentProgress({percent:0}),
    phub.agent.setRecentProgress({current:2,total:9})
  ]).then(() => phub.agent.setRecentProgress({clear:true}))
    .then(() => tt.setStorageSync('ack', true));
)JS";

phub::PhaserProgress progress;
phub::PhaserFocus focus;
int ready = 0;
bool saved = false;
uint8_t* readAsset(void*, bool engine, const char* name, size_t* size) {
  if (!engine) {
    assert(!std::strcmp(name,"game.js"));
    *size = sizeof(scene)-1;
    return reinterpret_cast<uint8_t*>(strdup(scene));
  }
  std::ifstream stream("out/engine/" + std::string(name), std::ios::binary);
  assert(stream);
  std::string data(std::istreambuf_iterator<char>(stream), {});
  *size = data.size();
  auto bytes = static_cast<uint8_t*>(std::malloc(*size));
  std::memcpy(bytes,data.data(),*size);
  return bytes;
}
void receive(void*, const char* type, const char* json) {
  if (!std::strcmp(type,"ready")) ++ready;
  else if (!std::strcmp(type,"recentProgress")) assert(progress.Receive(focus, json));
  else if (!std::strcmp(type,"storage")) saved = std::strstr(json,"ack") != nullptr;
  else assert(false);
}
}
int main() {
  PhConfig config{};
  config.abi = PH_ABI_VERSION;
  config.width = 96;
  config.height = 64;
  config.host_json = R"({"recentProgressV1":true,"storageGranted":true})";
  PhError error{};
  auto* game = ph_open(&config,{nullptr,readAsset,receive,nullptr},&error);
  if (!game) std::fprintf(stderr,"%s\n",error.message);
  assert(game && ready==1);
  uint8_t pixels[96*64*4]{};
  PhFrame frame{pixels,96,64,96*4,PH_RGBA,sizeof(pixels),0};
  assert(ph_step(game,0,nullptr,0,&frame)==PH_OK && pixels[1]==255);
  std::vector<std::string> reports;
  auto store = [&](const auto& value){ reports.push_back(value.Text()); return true; };
  progress.Flush(game,focus,store);
  progress.Flush(game,focus,store);
  assert(saved && reports==std::vector<std::string>({"r2/9","c"}));
  ph_close(game);
  puts("PASS Phaser scoreless first frame, coalesced progress, receipts and clear");
}
