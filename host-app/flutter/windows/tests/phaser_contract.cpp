#include "../helpers/phaser_package.h"
#include "../helpers/packages.h"
#include <cassert>
#include <cstdlib>
#include <string>

static int frames = 0;
static std::string audio;

// The VM is external. Exercise the actual DLL callbacks at its C ABI.
extern "C" PhGame* ph_open(const PhConfig* config, PhHost host, PhError*) {
  assert(config->abi == PH_ABI_VERSION);
  assert(config->width == (frames ? 360u : 800u));
  assert(config->height == (frames ? 640u : 600u));
  if (frames == 1) {
    assert(host.emit && config->host_json && std::string(config->host_json)==R"({"recentProgressV1":true,"lanV1":true})");
    host.emit(host.user,"recentProgress",R"({"frame":"p5","id":1})");
  } else assert(!host.emit && !config->host_json);
  size_t size = 0;
  auto code = host.read(host.user,false,"game.js",&size);
  assert(code && std::string(reinterpret_cast<char*>(code),size)==(frames ? "second":"first"));
  free(code);
  assert(!host.read(host.user,false,"../game.js",&size));
  assert(!host.read(host.user,true,"game.js",&size));
  host.audio(host.user,"extra.wav",1);
  assert(audio.empty());
  host.audio(host.user,frames ? "gong.wav" : "bell.wav",1);
  assert(audio==(frames ? "gong":"bell"));
  audio.clear();
  ++frames;
  return nullptr;
}

int main() {
  using namespace phub::packages;
  static_assert(Fit(1200,800,800,600).first==1066);
  static_assert(Fit(1200,800,360,640).first==450);
  assert(!Select(phaserGames,L"--app=../one"));
  assert(!Select(webGames,L"--app=one"));
  assert(Select(webGames,L"--app=web-a")->resource==101);
  assert(Select(webGames,L"--app=web-b")->resource==103);
  PhPackageHost host{nullptr,[](void*, const uint8_t* bytes, size_t n, double) {
    audio.assign(reinterpret_cast<const char*>(bytes),n);
  }};
  const auto* a = Select(phaserGames,L"--app=one");
  const auto* b = Select(phaserGames,L"--app=two");
  assert(a && b);
  ph_package_open(a->id,b->digest,&host,nullptr);
  assert(frames==0);
  ph_package_open(a->id,a->digest,&host,nullptr);
  ph_package_open_events(b->id,b->digest,&host,nullptr,[](void* ptr,const char* type,const char* payload) {
    assert(ptr && std::string(type)=="recentProgress" && std::string(payload)==R"({"frame":"p5","id":1})");
  });
  assert(frames==2);
}
