// This runs in the DLL so every callback allocation uses QuickJS's CRT.
#include "phaser_package.h"
#include <cstdlib>
#include <cstring>

namespace {
struct Asset {
  int slot;
  const char* path;
  const uint8_t* bytes;
  size_t size;
  bool audio;
};
struct Entry {
  const char* id;
  const char* digest;
  uint32_t width, height;
};
#include "phaser_resources.inc"

const Asset* Find(int slot, const char* path) {
  for (const auto& item : assets)
    if (item.slot == slot && std::strcmp(item.path,path) == 0) return &item;
  return nullptr;
}

template<int Slot>
PhGame* Open(PhPackageHost* host, PhError* error, PhPackageEmit emit) {
  PhConfig config{};
  config.abi = PH_ABI_VERSION;
  config.width = entries[Slot].width;
  config.height = entries[Slot].height;
  PhHost callbacks{};
  callbacks.user = host;
  callbacks.emit = emit;
  if (emit) config.host_json = R"({"recentProgressV1":true,"lanV1":true})";
  callbacks.read = [](void*, bool engine, const char* path, size_t* length) -> uint8_t* {
    const auto* item = Find(engine ? -1 : Slot,path);
    if (!item) return nullptr;
    auto* data = static_cast<uint8_t*>(std::malloc(item->size));
    if (!data) return nullptr;
    std::memcpy(data,item->bytes,item->size);
    *length = item->size;
    return data;
  };
  callbacks.audio = [](void* ptr, const char* path, double rate) {
    const auto* host = static_cast<PhPackageHost*>(ptr);
    const auto* item = Find(Slot,path);
    if (item && item->audio && host && host->audio)
      host->audio(host->user,item->bytes,item->size,rate);
  };
  return ph_open(&config,callbacks,error);
}
}  // namespace

extern "C" PhGame* ph_package_open(const char* id, const char* digest, PhPackageHost* host, PhError* error) {
  return ph_package_open_events(id,digest,host,error,nullptr);
}

extern "C" PhGame* ph_package_open_events(const char* id, const char* digest, PhPackageHost* host,
                                           PhError* error, PhPackageEmit emit) {
  if (!id || !digest) return nullptr;
#include "phaser_dispatch.inc"
  return nullptr;
}

// Original ABI, for installed helpers calling the default embedded entry.
extern "C" PhGame* ph_stars_open(PhPackageHost* host, PhError* error) {
  return ph_package_open(entries[0].id,entries[0].digest,host,error);
}
