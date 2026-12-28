// Built only for the interpreter. No native pointer or host function enters JS.
#include "quickjs.h"
#include <string.h>

#include "bootstrap.inc"
static char bytes[2097153];
static JSContext *ctx;
static JSValue methods, analyze;
char *hook_buffer(void) { return bytes; }

static int drain(void) {
    JSContext *pending;
    int status;
    do {
        status = JS_ExecutePendingJob(JS_GetRuntime(ctx), &pending);
    } while (status > 0);
    return status == 0;
}

static int load(int size, int general) {
    if (ctx || size <= 0 || size >= (int)sizeof(bytes)) return 0;
    bytes[size] = 0;
    JSRuntime *rt = JS_NewRuntime();
    if (!rt) return 0;
    JS_SetMemoryLimit(rt, 16 * 1024 * 1024);
    ctx = JS_NewContext(rt);
    if (!ctx) return 0;
    JSValue driver = JS_UNDEFINED;
    if (general) {
        driver = JS_Eval(ctx, service_driver, sizeof(service_driver)-1, "runtime.js", JS_EVAL_TYPE_GLOBAL);
        if (!JS_IsFunction(ctx, driver)) return 0;
    }
    JSValue code = JS_Eval(ctx, bytes, size, "service.js",
                           JS_EVAL_TYPE_MODULE | JS_EVAL_FLAG_COMPILE_ONLY);
    if (JS_IsException(code)) return 0;
    JSModuleDef *mod = JS_VALUE_GET_PTR(code);
    JSValue evaluated = JS_EvalFunction(ctx, code);
    if (JS_IsException(evaluated) || !drain() ||
        JS_PromiseState(ctx, evaluated) != JS_PROMISE_FULFILLED) return 0;
    JSValue ns = JS_GetModuleNamespace(ctx, mod);
    if (JS_IsException(ns)) return 0;
    JSValue create = JS_GetPropertyStr(ctx, ns, "createService");
    if (!JS_IsFunction(ctx, create)) return 0;
    if (general) {
        analyze = JS_Call(ctx, driver, JS_UNDEFINED, 1, &ns);
        methods = JS_UNDEFINED;
        return JS_IsFunction(ctx, analyze);
    }
    JSValue empty = JS_NewObjectProto(ctx, JS_NULL);
    if (JS_IsException(empty)) return 0;
    JSValue service = JS_Call(ctx, create, JS_UNDEFINED, 1, &empty);
    if (!JS_IsObject(service)) return 0;
    methods = JS_GetPropertyStr(ctx, service, "methods");
    if (!JS_IsObject(methods)) return 0;
    analyze = JS_GetPropertyStr(ctx, methods, "analyze");
    return JS_IsFunction(ctx, analyze);
}

int hook_load(int size) { return size <= 262144 && load(size, 0); }
int service_load(int size) { return load(size, 1); }

static int sample(int size, int general) {
    if (!ctx || size <= 0 || size > 65536) return 0;
    bytes[size] = 0;
    JSValue args = JS_ParseJSON(ctx, bytes, size, "sample");
    if (JS_IsException(args)) return 0;
    JSValue reply = JS_Call(ctx, analyze, methods, 1, &args);
    JS_FreeValue(ctx, args);
    if (general) {
        if (JS_IsException(reply)) return 0;
        JS_FreeValue(ctx, reply);
        if (!drain()) return 0;
        reply = JS_Call(ctx, analyze, JS_UNDEFINED, 0, NULL);
    }
    if (!JS_IsObject(reply)) return 0;
    JSValue json = JS_JSONStringify(ctx, reply, JS_UNDEFINED, JS_UNDEFINED);
    JS_FreeValue(ctx, reply);
    if (!JS_IsString(json)) return 0;
    size_t n = 0;
    const char *text = JS_ToCStringLen(ctx, &n, json);
    if (!text || !n || n > 65536) return 0;
    memcpy(bytes, text, n);
    JS_FreeCString(ctx, text);
    JS_FreeValue(ctx, json);
    return (int)n;
}

int hook_sample(int size) { return sample(size, 0); }
int service_step(int size) { return sample(size, 1); }
