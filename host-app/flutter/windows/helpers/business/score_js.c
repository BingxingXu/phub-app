// This translation unit is compiled with the same C ABI as the pinned QuickJS.
#define PHUB_WORKER_ONLY 1
#include "quickjs.h"
#include "score_source.h"
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <limits.h>

typedef struct {
  const PhScript *profile;
  JSRuntime *rt;
  JSContext *ctx;
} ScoreWorker;

static JSValue evaluate(ScoreWorker *worker, const char *source) {
  return JS_Eval(worker->ctx, source, strlen(source), "service", JS_EVAL_TYPE_GLOBAL);
}

void ph_score_close(ScoreWorker *worker) {
  if (!worker) return;
  if (worker->ctx) {
    JS_FreeValue(worker->ctx, evaluate(worker, "service.stop()"));
    JS_FreeContext(worker->ctx);
  }
  if (worker->rt) JS_FreeRuntime(worker->rt);
  free(worker);
}

ScoreWorker *ph_score_create(const PhScript *profile, const char *script) {
  if (!profile || !profile->id || !script || !*script) return NULL;
  ScoreWorker *worker = calloc(1, sizeof(*worker));
  if (!worker) return NULL;
  worker->profile = profile;
  worker->rt = JS_NewRuntime();
  if (worker->rt) {
    JS_SetMemoryLimit(worker->rt, 4 * 1024 * 1024);
    JS_SetMaxStackSize(worker->rt, 256 * 1024);
    worker->ctx = JS_NewContext(worker->rt);
    if (worker->ctx) {
      JSValue value = evaluate(worker, script);
      int ok = !JS_IsException(value);
      JS_FreeValue(worker->ctx, value);
      if (ok) return worker;
    }
  }
  ph_score_close(worker);
  return NULL;
}

int ph_score_state(ScoreWorker *worker, int next, int expected, int *score, int *revision) {
  if (!worker || expected < 0 || (next != -1 &&
      (next < worker->profile->minimum || next > worker->profile->maximum))) return 0;
  char call[256];
  const PhScript *profile = worker->profile;
  if (next == -1) snprintf(call, sizeof(call), "service.%s()", profile->read);
  else snprintf(call, sizeof(call), "service.%s({%s:%d,expectedRevision:%d})",
                profile->write, profile->key, next, expected);
  JSContext *ctx = worker->ctx;
  JSValue state = evaluate(worker, call);
  if (JS_IsException(state)) return 0;
  JSValue points = JS_GetPropertyStr(ctx, state, worker->profile->key);
  JSValue version = JS_GetPropertyStr(ctx, state, "revision");
  JSValue ready = JS_GetPropertyStr(ctx, state, "ready");
  // JS_ToInt32 alone truncates fractions and wraps overflowing numbers.
  double value, sequence;
  int ok = JS_IsBool(ready) && JS_ToBool(ctx, ready) == 1 &&
           JS_IsNumber(points) && !JS_ToFloat64(ctx, &value, points) &&
           value >= profile->minimum && value <= profile->maximum && value == (int)value &&
           JS_IsNumber(version) && !JS_ToFloat64(ctx, &sequence, version) &&
           sequence >= 0 && sequence <= INT_MAX && sequence == (int)sequence &&
           (next == -1 ? sequence == expected : value == next && sequence == (double)expected + 1);
  if (ok) {
    *score = (int)value;
    *revision = (int)sequence;
  }
  JS_FreeValue(ctx, ready);
  JS_FreeValue(ctx, version);
  JS_FreeValue(ctx, points);
  JS_FreeValue(ctx, state);
  return ok;
}
