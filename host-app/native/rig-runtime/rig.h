#pragma once
#include <stddef.h>
#include <stdint.h>
typedef ptrdiff_t (*RigExchange)(void *, const uint8_t *, size_t, uint8_t *, size_t);
extern "C" ptrdiff_t phub_rig_run(const uint8_t *, size_t, void *, RigExchange, uint8_t *, size_t);
extern "C" ptrdiff_t phub_provider(const uint8_t *, size_t, uint8_t *, size_t);
extern "C" char *phub_task_call(const uint8_t *, size_t);
extern "C" void phub_task_free(char *);
// Trusted local paths only. Success bits: 1 written, 2 commit events, 4 clear journal.
extern "C" int phub_video_output(const uint8_t *, size_t, void *, int (*)(void *));
// Synchronous model file verification. Return 1 only for a full, uncancelled match.
extern "C" int phub_model_verify(const uint8_t *, size_t, void *, int (*)(void *));
// Synchronous. Only trusted host adapters supply model access and the static
// phub_llama_v2 table. Callback runs on the caller thread and may be null for local.
extern "C" ptrdiff_t phub_game_run(const uint8_t *, size_t, const void *, void *, RigExchange, uint8_t *, size_t);
// Per game, single consumer. The host keeps pipe descriptors alive until free.
// read returns one line (without LF), 0 if pending, negative on closure/error.
extern "C" void *phub_godot_open(uintptr_t, uintptr_t);
extern "C" ptrdiff_t phub_godot_read(void *, uint8_t *, size_t);
extern "C" int phub_godot_write(void *, const uint8_t *, size_t);
extern "C" void phub_godot_free(void *);
extern "C" ptrdiff_t phub_godot_poll(uint8_t *, size_t);
extern "C" int phub_godot_command(const uint8_t *, size_t);
extern "C" void phub_godot_reset();
constexpr size_t RigLimit = 512 * 1024;
extern "C" ptrdiff_t phub_rig_coach(const uint8_t *, size_t, uint8_t *, size_t);
extern "C" ptrdiff_t phub_rig_image(const uint8_t *, size_t, uint8_t *, size_t);
struct SkillSession;
extern "C" SkillSession *phub_skill_start(const uint8_t *, size_t);
extern "C" ptrdiff_t phub_skill_step(SkillSession *, const uint8_t *, size_t, uint8_t *, size_t);
extern "C" void phub_skill_free(SkillSession *);
