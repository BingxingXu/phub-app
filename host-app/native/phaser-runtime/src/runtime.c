// One VM and one native graphics store per trusted session. No libc bindings,
// dynamic JS module loader, filesystem, networking or process-global context.
#include "phub_phaser.h"
#include "quickjs.h"
#include <math.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

extern void *ph_store_new(uint64_t, uint64_t);
extern void ph_store_drop(void *);
extern double ph_draw(void *, int, const char *, const char *, const float *);
extern int ph_load_image(void *, int, const uint8_t *, size_t);
extern void ph_metrics(void *, int, const char *, float *);
extern void ph_pixels(void *, int, bool, int, int, int, int, uint8_t *);
extern bool ph_present(void *, int, uint8_t *, bool, int, int, size_t);

#ifdef PH_WEBGL
#include "webgl.h"
#endif

struct PhGame {
#ifdef PH_WEBGL
  PhWebGL webgl;
#endif
  JSRuntime *rt;
  JSContext *ctx;
  void *store;
  PhHost host;
  PhConfig config;
  PhError error;
  atomic_bool interrupted;
  bool visible;
#ifdef __ANDROID__
  bool gl_attached;
#endif
  int64_t last_us, elapsed_us, deadline;
  uint64_t sequence;
  const char *stage;
};

static int64_t now_us(void) {
#ifdef _WIN32
  LARGE_INTEGER counter, frequency;
  QueryPerformanceFrequency(&frequency);
  QueryPerformanceCounter(&counter);
  // Scale only the remainder to avoid overflowing on long-running machines.
  return counter.QuadPart / frequency.QuadPart * 1000000 +
         counter.QuadPart % frequency.QuadPart * 1000000 / frequency.QuadPart;
#else
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
#endif
}

static PhStatus fail(PhGame *g, PhStatus code, const char *reason) {
  if (!g->error.code) {
    g->error.code = code;
    snprintf(g->error.message, sizeof g->error.message, "%s: %s",
             g->stage, reason ? reason : "failure");
  }
  return g->error.code;
}

static int interrupted(JSRuntime *rt, void *opaque) {
  PhGame *g = opaque;
  if (atomic_load(&g->interrupted))
    fail(g, PH_INTERRUPTED, "interrupted");
  else if (now_us() >= g->deadline)
    fail(g, PH_TIMEOUT, "execution timeout");
  return !!g->error.code;
}

static bool begin(PhGame *g, const char *stage) {
  g->stage = stage;
  g->deadline = now_us() + (int64_t)g->config.timeout_ms * 1000;
  JS_UpdateStackTop(g->rt);
  return !interrupted(g->rt, g);
}

static bool valid_path(const char *path) {
  if (!*path || strlen(path) > 512 || strpbrk(path, "\\:%?#"))
    return false;
  const char *start = path;
  for (const char *p = path;; p++) {
    if (!*p || *p == '/') {
      if (p == start || (p - start == 1 && *start == '.') ||
          (p - start == 2 && !memcmp(start, "..", 2)))
        return false;
      if (!*p) return true;
      start = p + 1;
    } else if ((unsigned char)*p < 32) return false;
  }
}

static uint8_t *read_asset(PhGame *g, bool engine, const char *path, size_t *n) {
  uint8_t *bytes = valid_path(path) ?
      g->host.read(g->host.user, engine, path, n) : NULL;
  if (!bytes || *n > 16 * 1024 * 1024) {
    fail(g, bytes ? PH_LIMIT : PH_DENIED, path);
    free(bytes);
    return NULL;
  }
  return bytes;
}

static JSValue emit(JSContext *ctx, JSValueConst self, int argc,
                    JSValueConst *args) {
  PhGame *g = JS_GetContextOpaque(ctx);
  if (argc < 2 || !JS_IsString(args[0]) || !JS_IsString(args[1]))
    return JS_ThrowTypeError(ctx, "host arguments");
  size_t n = 0;
  const char *type = JS_ToCString(ctx, args[0]);
  const char *json = JS_ToCStringLen(ctx, &n, args[1]);
  if (type && json && !interrupted(g->rt, g) && g->host.emit) {
    if (n > 256 * 1024) fail(g, PH_LIMIT, "host message size");
    else g->host.emit(g->host.user, type, json);
  }
  JS_FreeCString(ctx, type);
  JS_FreeCString(ctx, json);
  return type && json ? JS_UNDEFINED : JS_EXCEPTION;
}

static uint32_t little32(const uint8_t *p) {
  return p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

// WAVs may contain LIST, JUNK or extended fmt chunks before the samples.
static double wav_seconds(const uint8_t *data, size_t len) {
  if (len < 12 || memcmp(data, "RIFF", 4) || memcmp(data + 8, "WAVE", 4)) return 0;
  uint32_t rate = 0, bytes = 0;
  for (size_t pos = 12; pos + 8 <= len;) {
    const uint8_t *chunk = data + pos;
    size_t size = little32(chunk + 4);
    if (size > len - pos - 8) return 0;
    if (!memcmp(chunk, "fmt ", 4) && size >= 16) rate = little32(chunk + 16);
    if (!memcmp(chunk, "data", 4)) bytes = size;
    pos += 8 + size + (size & 1);
  }
  return rate ? (double)bytes / rate : 0;
}

#ifdef PH_WEBGL
static JSValue webgl_call(JSContext *ctx, JSValueConst self, int argc, JSValueConst *argv) {
  PhGame *g = JS_GetContextOpaque(ctx);
  if (argc < 2 || argc > 10 || !JS_IsString(argv[0]))
    return JS_ThrowTypeError(ctx, "WebGL arguments");
  double args[8] = {0};
  for (int i = 2; i < argc; i++) {
    double v;
    if (JS_ToFloat64(ctx, &v, argv[i])) return JS_EXCEPTION;
    if (!isfinite(v)) v = 0;
    if (v == 4294967295.) v = -1;
    if (v < INT32_MIN || v > INT32_MAX)
      return JS_ThrowRangeError(ctx, "WebGL number out of range");
    args[i - 2] = v;
  }
  const char *op = JS_ToCString(ctx, argv[0]);
  if (!op) return JS_EXCEPTION;
  const char *str = NULL;
  size_t len = 0;
  uint8_t *data = NULL;
  if (JS_IsString(argv[1])) str = JS_ToCString(ctx, argv[1]);
  else data = JS_GetArrayBuffer(ctx, &len, argv[1]);
  JSValue result = JS_EXCEPTION;
  if (str || data) {
    if (!strcmp(op, "begin")) {
      result = JS_NewBool(ctx, webgl_open(&g->webgl, g->config.width, g->config.height));
    } else {
      result = gl_dispatch(ctx, &g->webgl, g->store, op, str ? str : "", data, len, args);
    }
  }
  if (str) JS_FreeCString(ctx, str);
  JS_FreeCString(ctx, op);
  return result;
}
#endif

static JSValue bridge(JSContext *ctx, JSValueConst self, int argc,
                      JSValueConst *argv) {
  PhGame *g = JS_GetContextOpaque(ctx);
  if (argc < 3) return JS_ThrowTypeError(ctx, "canvas arguments");
  int id;
  if (JS_ToInt32(ctx, &id, argv[0])) return JS_EXCEPTION;
  size_t len = 0;
  const char *op = JS_ToCString(ctx, argv[1]);
  const char *text = JS_ToCStringLen(ctx, &len, argv[2]);
  JSValue ret = JS_UNDEFINED;
  if (!op || !text) {
    ret = JS_EXCEPTION;
  } else if (len != strlen(text)) {
    fail(g, PH_DENIED, "embedded NUL");
  } else if (!strcmp(op, "log")) {
    fprintf(stderr, "Phaser: %.4096s\n", text);
  } else if (!strcmp(op, "sound")) {
    double rate = 1;
    if (argc < 4 || JS_ToFloat64(ctx, &rate, argv[3]) || !isfinite(rate) ||
        !valid_path(text)) fail(g, PH_DENIED, text);
    else if (g->visible && g->host.audio && !interrupted(g->rt, g))
      g->host.audio(g->host.user, text, rate);
  } else if (!strcmp(op, "image") || !strcmp(op, "read") ||
             !strcmp(op, "bytes") || !strcmp(op, "wav")) {
    bool image = !strcmp(op, "image");
    bool inline_image = image && !strncmp(text, "data:image/", 11);
    if (inline_image && len > 16 * 1024 * 1024) {
      fail(g, PH_LIMIT, "inline image");
      goto done;
    }
    uint8_t *data = inline_image ? (uint8_t *)text : read_asset(g, false, text, &len);
    if (data) {
      if (image) {
        int size = ph_load_image(g->store, id, data, len);
        if (size < 0) fail(g, PH_LIMIT, text);
        else if (!size) fail(g, PH_RENDER, text);
        ret = JS_NewInt32(ctx, size);
      } else if (!strcmp(op, "bytes")) {
        ret = JS_NewArrayBufferCopy(ctx, data, len);
      } else if (!strcmp(op, "read")) {
        ret = JS_NewStringLen(ctx, (char *)data, len);
      } else {
        double seconds = wav_seconds(data, len);
        if (seconds <= 0) fail(g, PH_DENIED, text);
        else ret = JS_NewFloat64(ctx, seconds);
      }
      if (!inline_image) free(data);
    }
  } else if (!strcmp(op, "metrics")) {
    float metrics[12] = {0};
    ph_metrics(g->store, id, text, metrics);
    ret = JS_NewArray(ctx);
    if (!JS_IsException(ret)) {
      for (unsigned i = 0; i < 12; i++) {
        if (JS_SetPropertyUint32(ctx, ret, i, JS_NewFloat64(ctx, metrics[i])) < 0) {
          JS_FreeValue(ctx, ret);
          ret = JS_EXCEPTION;
          break;
        }
      }
    }
  } else if (!strcmp(op, "pixels")) {
    int p[4] = {0};
    if (argc != 8) {
      ret = JS_ThrowRangeError(ctx, "pixel arguments");
      goto done;
    }
    for (int i = 0; i < 4; i++)
      if (JS_ToInt32(ctx, p + i, argv[i + 3])) {
        ret = JS_EXCEPTION;
        goto done;
      }
    uint8_t *buffer = JS_GetArrayBuffer(ctx, &len, argv[7]);
    if (!buffer || p[2] < 1 || p[3] < 1 || p[2] > 4096 || p[3] > 4096 ||
        len != 4u * p[2] * p[3])
      ret = JS_ThrowRangeError(ctx, "pixel buffer");
    else
      ph_pixels(g->store, id, *text == 'w', p[0], p[1], p[2], p[3], buffer);
  } else {
    float values[9] = {0};
    for (int i = 3; i < argc && i < 12; i++) {
      double v;
      if (JS_ToFloat64(ctx, &v, argv[i])) {
        ret = JS_EXCEPTION;
        goto done;
      }
      values[i - 3] = isfinite((float)v) ? v : 0;
    }
    double value = ph_draw(g->store, id, op, text, values);
    if (value < 0 && !strcmp(op, "resize")) fail(g, PH_LIMIT, "canvas dimensions or budget");
    ret = JS_NewFloat64(ctx, value);
  }
done:
  JS_FreeCString(ctx, op);
  JS_FreeCString(ctx, text);
  if (g->error.code && !JS_IsException(ret)) {
    JS_FreeValue(ctx, ret);
    return JS_ThrowInternalError(ctx, "%s", g->error.message);
  }
  return ret;
}

static bool check(PhGame *g, JSValue val) {
  JSContext *ctx = g->ctx;
  if (!JS_IsException(val)) {
    JS_FreeValue(ctx, val);
    return !g->error.code;
  }
  JSValue ex = JS_GetException(ctx);
  const char *msg = JS_ToCString(ctx, ex);
  PhStatus code = !msg || strstr(msg, "out of memory") || strstr(msg, "stack overflow")
      ? PH_LIMIT : PH_SCRIPT;
  fail(g, code, msg);
  JS_FreeCString(ctx, msg);
  JS_FreeValue(ctx, ex);
  return false;
}

static bool drain(PhGame *g) {
  JSContext *job;
  for (uint32_t n = 0; JS_IsJobPending(g->rt); n++) {
    if (interrupted(g->rt, g)) return false;
    if (n >= g->config.max_jobs) {
      fail(g, PH_TIMEOUT, "microtask budget");
      return false;
    }
    if (JS_ExecutePendingJob(g->rt, &job) < 0) return check(g, JS_EXCEPTION);
  }
  return !interrupted(g->rt, g);
}

static bool script(PhGame *g, const char *name, bool engine) {
  if (!begin(g, name)) return false;
  size_t len = 0;
  uint8_t *src = read_asset(g, engine, name, &len);
  if (!src) return false;
  // QuickJS can mask an allocation failure with a later parser error.
  // Reject sources larger than the configured VM budget before compiling.
  if (g->config.heap_bytes && len > g->config.heap_bytes) {
    free(src);
    fail(g, PH_LIMIT, "script exceeds heap budget");
    return false;
  }
  char *terminated = realloc(src, len + 1);
  if (!terminated) {
    free(src);
    fail(g, PH_LIMIT, "script allocation");
    return false;
  }
  terminated[len] = 0; // QuickJS requires an extra sentinel after input_len.
  JSValue result = JS_Eval(g->ctx, terminated, len, name, JS_EVAL_TYPE_GLOBAL);
  free(terminated);
  return check(g, result) && drain(g);
}

static bool invoke(PhGame *g, const char *name, int argc, JSValue args[], int *result) {
  JSContext *ctx = g->ctx;
  JSValue global = JS_GetGlobalObject(ctx);
  JSValue fn = JS_GetPropertyStr(ctx, global, name);
  JSValue val = JS_Call(ctx, fn, global, argc, args);
  JS_FreeValue(ctx, fn);
  JS_FreeValue(ctx, global);
  for (int i = 0; i < argc; i++) JS_FreeValue(ctx, args[i]);
  if (result && !JS_IsException(val) && JS_ToInt32(ctx, result, val)) {
    JS_FreeValue(ctx, val);
    return check(g, JS_EXCEPTION);
  }
  return check(g, val);
}

PhGame *ph_open(const PhConfig *config, PhHost host, PhError *error) {
  if (error) *error = (PhError){0};
  if (!config || !host.read || config->abi != PH_ABI_VERSION ||
      !config->width || !config->height || config->width > 4096 || config->height > 4096) {
    if (error) *error = (PhError){PH_INVALID, "open: invalid config or ABI"};
    return NULL;
  }
  PhGame *g = calloc(1, sizeof *g);
  if (!g) {
    if (error) *error = (PhError){PH_LIMIT, "open: allocation failed"};
    return NULL;
  }
  atomic_init(&g->interrupted, false);
  g->stage = "open";
  g->host = host;
  g->config = *config;
  g->visible = true;
  g->last_us = -1;
  if (!config->max_jobs) g->config.max_jobs = 1024;
  if (!config->timeout_ms) g->config.timeout_ms = 2000;
  g->rt = JS_NewRuntime();
  if (!g->rt) goto failed;
  JS_SetMemoryLimit(g->rt, config->heap_bytes ? config->heap_bytes : 128 * 1024 * 1024);
  JS_SetMaxStackSize(g->rt, config->stack_bytes ? config->stack_bytes : 768 * 1024);
  JSContext *ctx = g->ctx = JS_NewContext(g->rt);
  if (!ctx) goto failed;
  JS_SetContextOpaque(ctx, g);
  JS_SetInterruptHandler(g->rt, interrupted, g);
  g->store = ph_store_new(config->image_bytes ? config->image_bytes : 64 * 1024 * 1024,
                          config->canvas_bytes ? config->canvas_bytes : 64 * 1024 * 1024);
  JSValue global = JS_GetGlobalObject(ctx);
  JSValue stage = JS_NewObject(ctx);
  JS_SetPropertyStr(ctx, stage, "width", JS_NewInt32(ctx, config->width));
  JS_SetPropertyStr(ctx, stage, "height", JS_NewInt32(ctx, config->height));
  JS_SetPropertyStr(ctx, global, "__phStage", stage);
  JS_SetPropertyStr(ctx, global, "__phBoot", JS_NewString(ctx,
                    config->host_json ? config->host_json : "{}"));
#ifdef PH_WEBGL
  JS_SetPropertyStr(ctx, global, "__phGL", JS_NewCFunction(ctx, webgl_call, "__phGL", 2));
#endif
  JS_SetPropertyStr(ctx, global, "nativeCall", JS_NewCFunction(ctx, bridge, "nativeCall", 3));
  JS_SetPropertyStr(ctx, global, "__phEmit", JS_NewCFunction(ctx, emit, "__phEmit", 2));
  JS_FreeValue(ctx, global);
  if (script(g, "environment.js", true) && script(g, "phaser.min.js", true) &&
      script(g, "adapter.js", true) && script(g, "host.js", true) &&
      script(g, "game.js", false)) return g;
failed:
  if (!g->error.code) fail(g, PH_LIMIT, "VM allocation failed");
  if (error) *error = g->error;
  ph_close(g);
  return NULL;
}

static bool input(PhGame *g, PhInput event) {
  JSValue args[] = {JS_NewInt32(g->ctx, event.action), JS_NewInt32(g->ctx, event.pointer_id),
                    JS_NewFloat64(g->ctx, event.x), JS_NewFloat64(g->ctx, event.y)};
  return invoke(g, "__phInput", 4, args, NULL);
}

static PhStatus advance(PhGame *g, int64_t us, const PhInput *events,
                        size_t count, int *id) {
  if ((count && !events) || count > 256 || us < 0 || us < g->last_us) return PH_INVALID;
  if (!begin(g, "step")) return g->error.code;
  if (!g->visible) return PH_PENDING;
  if (g->last_us >= 0) {
    int64_t delta = us - g->last_us;
    if (delta > INT64_MAX - g->elapsed_us) return PH_INVALID;
    g->elapsed_us += delta;
  }
  g->last_us = us;
  for (size_t i = 0; i < count; i++) {
    if (events[i].action < PH_DOWN || events[i].action > PH_CANCEL ||
        !isfinite(events[i].x) || !isfinite(events[i].y)) return PH_INVALID;
    if (!input(g, events[i])) return g->error.code;
  }
  JSValue ms = JS_NewFloat64(g->ctx, g->elapsed_us / 1000.);
  if (!invoke(g, "advance", 1, &ms, id) || !drain(g)) return g->error.code;
  return *id ? PH_OK : PH_PENDING;
}

PhStatus ph_step(PhGame *g, int64_t us, const PhInput *events,
                 size_t count, PhFrame *frame) {
  if (!g || !frame || !frame->pixels ||
      frame->width != g->config.width || frame->height != g->config.height ||
      frame->rowBytes < 4 * frame->width ||
      frame->capacity < (uint64_t)frame->rowBytes * frame->height ||
      (frame->format != PH_RGBA && frame->format != PH_BGRA)) return PH_INVALID;
#ifdef __ANDROID__
  if (g->gl_attached) return PH_INVALID;
#endif
  int id = 0;
  PhStatus status = advance(g, us, events, count, &id);
  if (status != PH_OK) return status;
#ifdef PH_WEBGL
  if (g->webgl.context) {
    if (!g->webgl.rendered) return PH_PENDING;
    g->webgl.rendered = false;
    for (unsigned y = 0; y < frame->height; y++) {
      uint8_t *row = frame->pixels + (size_t)y * frame->rowBytes;
      glReadPixels(0, frame->height - y - 1, frame->width, 1, GL_RGBA, GL_UNSIGNED_BYTE, row);
      if (frame->format == PH_BGRA) for (unsigned x = 0; x < frame->width * 4; x += 4) {
        uint8_t r = row[x]; row[x] = row[x + 2]; row[x + 2] = r;
      }
    }
    frame->sequence = ++g->sequence;
    return PH_OK;
  }
#endif
  if (!ph_present(g->store, id, frame->pixels, frame->format == PH_BGRA,
                  frame->width, frame->height, frame->rowBytes))
    return fail(g, PH_RENDER, "invalid screen canvas");
  frame->sequence = ++g->sequence;
  return PH_OK;
}

#ifdef __ANDROID__
extern bool ph_store_gl_attach(void *, int, int);
extern void ph_store_gl_detach(void *);
extern int ph_store_gl_present(void *, int, int, int);

// The EGL window adapter borrows these objects. The game retains its
// pbuffer, shaders, textures and context across pause / Surface recreation.
bool ph_webgl_target(PhGame *g, void **display, void **config, void **context, void **buffer) {
#ifdef PH_WEBGL
  if (g && g->webgl.context) {
    *display = g->webgl.display;
    *config = g->webgl.config;
    *context = g->webgl.context;
    *buffer = g->webgl.buffer;
    return true;
  }
#endif
  return false;
}

bool ph_gl_attach(PhGame *g) {
  if (!g || g->gl_attached || g->error.code) return false;
#ifdef PH_WEBGL
  if (g->webgl.context) {
    g->gl_attached = eglGetCurrentContext() == g->webgl.context;
    return g->gl_attached;
  }
#endif
  g->gl_attached = ph_store_gl_attach(g->store, g->config.width, g->config.height);
  return g->gl_attached;
}

void ph_gl_detach(PhGame *g) {
  if (!g || !g->gl_attached) return;
#ifdef PH_WEBGL
  if (g->webgl.context) {
    g->gl_attached = false;
    g->webgl.rendered = false;
    return;
  }
#endif
  ph_store_gl_detach(g->store);
  g->gl_attached = false;
}

PhStatus ph_gl_step(PhGame *g, int64_t us, const PhInput *events,
                    size_t count, uint64_t *sequence) {
  if (!g || !g->gl_attached || !sequence) return PH_INVALID;
  int id = 0;
  PhStatus status = advance(g, us, events, count, &id);
  if (status != PH_OK) return status;
#ifdef PH_WEBGL
  if (g->webgl.context) {
    if (!g->webgl.rendered) return PH_PENDING;
    g->webgl.rendered = false;
    *sequence = ++g->sequence;
    return PH_OK;
  }
#endif
  int result = ph_store_gl_present(g->store, id, g->config.width, g->config.height);
  if (result < 0) return fail(g, PH_RENDER, "invalid GPU canvas");
  if (!result) return PH_PENDING;
  *sequence = ++g->sequence;
  return PH_OK;
}
#endif

PhStatus ph_post(PhGame *g, const PhMessage *message) {
  if (!g || !message || !message->type || !message->json) return PH_INVALID;
  if (!begin(g, "post")) return g->error.code;
  if (strlen(message->json) > 256 * 1024) return fail(g, PH_LIMIT, "host message size");
  if (!strcmp(message->type, "viewport")) {
    JSValue json = JS_NewString(g->ctx, message->json);
    if (invoke(g, "__phViewport", 1, &json, NULL)) drain(g);
  } else {
    JSValue args[] = {JS_NewString(g->ctx, message->type), JS_NewString(g->ctx, message->json)};
    if (invoke(g, "__phPost", 2, args, NULL)) drain(g);
  }
  return g->error.code;
}

void ph_visible(PhGame *g, bool visible) {
  if (!g || g->visible == visible || !begin(g, "visibility")) return;
  if (!visible && !input(g, (PhInput){.action = PH_CANCEL})) return;
  g->last_us = -1;
  g->visible = visible;
  ph_post(g, &(PhMessage){visible ? "show" : "hide", "{}"});
}

const PhError *ph_error(const PhGame *g) { return g ? &g->error : NULL; }

void ph_interrupt(PhGame *g) {
  if (g) atomic_store(&g->interrupted, true);
}

void ph_close(PhGame *g) {
  if (!g) return;
  ph_interrupt(g);
#ifdef __ANDROID__
  ph_gl_detach(g);
#endif
#ifdef PH_WEBGL
  webgl_close(&g->webgl);
#endif
  if (g->ctx) JS_FreeContext(g->ctx);
  if (g->rt) JS_FreeRuntime(g->rt);
  if (g->store) ph_store_drop(g->store);
  free(g);
}
