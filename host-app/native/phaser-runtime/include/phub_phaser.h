#ifndef PHUB_PHASER_H
#define PHUB_PHASER_H
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
#define PH_ABI_VERSION 1
typedef struct PhGame PhGame;
typedef int32_t PhStatus;
enum {
  PH_OK = 0, PH_PENDING = 1, PH_INVALID = -1, PH_DENIED = -2,
  PH_LIMIT = -3, PH_TIMEOUT = -4, PH_INTERRUPTED = -5,
  PH_SCRIPT = -6, PH_RENDER = -7
};
typedef struct {
  PhStatus code;
  char message[1024];
} PhError;

// Zero-initialize optional limits and host_json for defaults. width/height
// are the logical canvas dimensions. OS insets are applied by the host.
typedef struct {
  uint32_t abi, width, height;
  const char *host_json;
  uint64_t heap_bytes, stack_bytes, image_bytes, canvas_bytes;
  uint32_t timeout_ms, max_jobs;
} PhConfig;

// Return malloc-owned bytes (freed by runtime) or NULL. engine=true reads
// environment.js, phaser.min.js, adapter.js, host.js from trusted resources.
// engine=false reads game.js and full paths from the verified package only.
// Callbacks run synchronously on the session thread. Do not reenter the VM.
typedef struct {
  void *user;
  uint8_t *(*read)(void *user, bool engine, const char *path, size_t *length);
  void (*emit)(void *user, const char *type, const char *json);
  void (*audio)(void *user, const char *path, double rate);
} PhHost;

enum { PH_DOWN = 1, PH_MOVE = 2, PH_UP = 3, PH_CANCEL = 4 };
typedef struct {
  int32_t action, pointer_id;
  double x, y;
} PhInput;
enum { PH_RGBA = 1, PH_BGRA = 2 }; // premultiplied
typedef struct {
  uint8_t *pixels;
  uint32_t width, height, rowBytes, format;
  uint64_t capacity, sequence;
} PhFrame;
typedef struct {
  const char *type, *json;
} PhMessage;

PhGame *ph_open(const PhConfig *config, PhHost host, PhError *error);
// PH_OK means a frame was written. PH_PENDING means no frame is ready.
PhStatus ph_step(PhGame *game, int64_t monotonic_us, const PhInput *events,
                 size_t count, PhFrame *frame);
#ifdef __ANDROID__
// JNI must keep a logical-size RGBA8 GLES3 window (8 stencil bits, no
// multisampling) current until ph_gl_detach, including during destruction.
// This presentation path requires a full clear on every Phaser render.
// Swap the window buffer only on PH_OK. Detach before destroying EGL.
bool ph_gl_attach(PhGame *game);
void ph_gl_detach(PhGame *game);
PhStatus ph_gl_step(PhGame *game, int64_t monotonic_us, const PhInput *events,
                    size_t count, uint64_t *sequence);
#endif
PhStatus ph_post(PhGame *game, const PhMessage *message);
void ph_visible(PhGame *game, bool visible);
const PhError *ph_error(const PhGame *game);
// Only ph_interrupt may be called off the session thread. Join callers
// before closing the session once, on its owning thread.
void ph_interrupt(PhGame *game);
void ph_close(PhGame *game);
#ifdef __cplusplus
}
#endif
#endif
