#pragma once
#include <stddef.h>
#include <stdint.h>
typedef ptrdiff_t (*RigExchange)(void *, const uint8_t *, size_t, uint8_t *, size_t);
extern "C" ptrdiff_t phub_rig_run(const uint8_t *, size_t, void *, RigExchange, uint8_t *, size_t);
constexpr size_t RigLimit = 512 * 1024;
extern "C" ptrdiff_t phub_rig_coach(const uint8_t *, size_t, uint8_t *, size_t);
extern "C" ptrdiff_t phub_rig_image(const uint8_t *, size_t, uint8_t *, size_t);
struct SkillSession;
extern "C" SkillSession *phub_skill_start(const uint8_t *, size_t);
extern "C" ptrdiff_t phub_skill_step(SkillSession *, const uint8_t *, size_t, uint8_t *, size_t);
extern "C" void phub_skill_free(SkillSession *);
