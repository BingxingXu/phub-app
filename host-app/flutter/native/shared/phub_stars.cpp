#include "phub_stars.h"
#if __has_include("../distribution/generated/Engines.h")
#include "../distribution/generated/Engines.h"
#endif

#if PH_EMBED_PHASER
#include <cstdlib>
#include <cstring>

namespace {
struct Resource {
  const char *owner;
  const char *path;
  const uint8_t *bytes;
  size_t size;
};

#include "stars_resources.inc"

const Resource *findResource(const char *owner, const char *path) {
  for (const auto &item : resources) {
    if (!std::strcmp(owner, item.owner) && std::strcmp(path, item.path) == 0) return &item;
  }
  return nullptr;
}

uint8_t *readResource(void *context, bool engine, const char *path, size_t *length) {
  auto stage = phStage(static_cast<PhStarsHost *>(context)->appID);
  if (!stage || !path) return nullptr;
  const auto *item = findResource(engine ? "" : stage->digest, path);
  if (!item) return nullptr;
  auto *data = static_cast<uint8_t *>(std::malloc(item->size));
  if (!data) return nullptr;
  std::memcpy(data, item->bytes, item->size);
  *length = item->size;
  return data;
}

void play(void *context, const char *path, double rate) {
  const auto *host = static_cast<PhStarsHost *>(context);
  if (!host || !host->audio || !path) return;
  auto stage = phStage(host->appID);
  if (!stage || !stage->permits(path)) return;
  const auto *wav = findResource(stage->digest, path);
  if (wav) host->audio(host->user, wav->bytes, wav->size, rate);
}
}  // namespace

PhGame *ph_stage_open(PhStarsHost *host, PhError *error, PhStageEmit emit) {
  auto stage = host ? phStage(host->appID) : nullptr;
  if (!stage) {
    if (error) *error = {PH_DENIED, "Unknown embedded package"};
    return nullptr;
  }
  PhConfig config{};
  config.abi = PH_ABI_VERSION;
  config.width = stage->width;
  config.height = stage->height;
  if (emit) config.host_json = host->lanV1
      ? R"({"recentProgressV1":true,"lanV1":true})" : R"({"recentProgressV1":true})";
  return ph_open(&config, {host, readResource, emit, play}, error);
}
#else
PhGame *ph_stage_open(PhStarsHost *, PhError *error, PhStageEmit) {
  if (error) *error = {PH_DENIED, "No embedded package"};
  return nullptr;
}
#endif

PhGame *ph_stars_open(PhStarsHost *host, PhError *error) {
  return ph_stage_open(host, error, nullptr);
}
