/*
 * phub MiniService native runtime (QuickJS + JNI).
 *
 * JNI contract (wave 1 shared interfaces, section A):
 *   package  com.mydeepdesign.phub
 *   class    HostQuickJs
 *   library  phub_service_runtime
 *
 *   nativeCreate(instanceName, heapBytes, stackBytes, execSliceMs, restricted): Long
 *   nativeLoad(handle, fd, length, sha256Hex): String
 *   nativeDispatch(handle, requestJson): String
 *   nativePump(handle, timeoutMs): String
 *   nativeInterrupt(handle), nativeClose(handle), nativeDestroy(handle)
 *   nativeVersion(): String
 *
 * Security properties enforced here:
 *   - the service code arrives as a read-only file descriptor plus an exact
 *     byte length and SHA-256; a path is never accepted and the digest is
 *     verified before the source is compiled or evaluated;
 *   - the descriptor is read at most `length` bytes, and `length` is capped at
 *     2 MiB (the package limit);
 *   - all JNI strings are converted explicitly between UTF-16 and UTF-8, and
 *     every wire payload is capped at 64 KiB of UTF-8;
 *   - JS heap is capped (default 16 MiB), native stack is capped (default
 *     512 KiB), and a monotonic deadline driven interrupt handler stops any
 *     single JavaScript slice at execSliceMs (default 100 ms);
 *   - only the QuickJS engine core is linked. quickjs-libc (the `os` and `std`
 *     modules) is not compiled into this library at all, and no module loader
 *     is registered. `import` fails.
 *
 * The service ABI (installed by the bootstrap below) follows design section 8:
 * the evaluated service exports `createService(ctx)`, which returns
 * `{ onStart?, methods, onStop? }`. `ctx` exposes emit/log/timers/ble/storage
 * host ports. Async method results may settle after nativeDispatch returns;
 * nativePump drains the job queue and returns the outbound host-port commands
 * (including deferred responses) as a JSON array of JSON strings.
 *
 * See README.md for the command/event envelope used by nativePump.
 */

#include <jni.h>

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "quickjs.h"

#define PHUB_LOG_TAG "PhubServiceRuntime"
#define PHUB_LOGV(...) __android_log_print(ANDROID_LOG_VERBOSE, PHUB_LOG_TAG, __VA_ARGS__)
#define PHUB_LOGW(...) __android_log_print(ANDROID_LOG_WARN, PHUB_LOG_TAG, __VA_ARGS__)
#define PHUB_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, PHUB_LOG_TAG, __VA_ARGS__)

#define PHUB_INSTANCE_MAGIC 0x50485542u /* "PHUB" */

/* 64 KiB is the shared service wire limit (shared/contracts/miniservice.ts). */
#define PHUB_MAX_MESSAGE_BYTES (64u * 1024u)
/* Service packages are limited to 2 MiB (MAX_SERVICE_PACKAGE_BYTES). */
#define PHUB_MAX_CODE_BYTES (2u * 1024u * 1024u)

#define PHUB_DEFAULT_HEAP_BYTES (16 * 1024 * 1024)
#define PHUB_DEFAULT_STACK_BYTES (512 * 1024)
#define PHUB_DEFAULT_EXEC_SLICE_MS 100
#define PHUB_EXEC_BUDGET_PER_SECOND_MS 500
#define PHUB_MAX_WORKERS_PER_HOST 2

#define PHUB_MAX_INSTANCE_NAME 64
#define PHUB_MAX_METHOD_NAME 128
#define PHUB_MAX_PENDING_INVOKES 16
#define PHUB_MAX_OUTBOUND_COMMANDS 64
#define PHUB_MAX_OUTBOUND_BYTES (256u * 1024u)
#define PHUB_MAX_PUMP_TIMEOUT_MS 30000
#define PHUB_MAX_PENDING_AGE_MS 30000
#define PHUB_MAX_ERROR_MESSAGE 400

/* ------------------------------------------------------------------------- */
/* Small utilities                                                           */
/* ------------------------------------------------------------------------- */

static int64_t phub_now_ms(void)
{
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return 0;
    return (int64_t)ts.tv_sec * 1000 + (int64_t)(ts.tv_nsec / 1000000);
}

typedef struct PhubBuf {
    char *data;
    size_t len;
    size_t cap;
} PhubBuf;

static void phub_buf_init(PhubBuf *buf)
{
    buf->data = NULL;
    buf->len = 0;
    buf->cap = 0;
}

static void phub_buf_free(PhubBuf *buf)
{
    free(buf->data);
    buf->data = NULL;
    buf->len = 0;
    buf->cap = 0;
}

static bool phub_buf_reserve(PhubBuf *buf, size_t extra)
{
    size_t need;
    size_t cap;
    char *next;

    if (extra > SIZE_MAX - buf->len - 1)
        return false;
    need = buf->len + extra + 1;
    if (need <= buf->cap)
        return true;
    cap = buf->cap ? buf->cap : 256;
    while (cap < need) {
        if (cap > SIZE_MAX / 2)
            return false;
        cap *= 2;
    }
    next = (char *)realloc(buf->data, cap);
    if (next == NULL)
        return false;
    buf->data = next;
    buf->cap = cap;
    return true;
}

static bool phub_buf_putn(PhubBuf *buf, const char *text, size_t len)
{
    if (!phub_buf_reserve(buf, len))
        return false;
    if (len > 0)
        memcpy(buf->data + buf->len, text, len);
    buf->len += len;
    buf->data[buf->len] = '\0';
    return true;
}

static bool phub_buf_puts(PhubBuf *buf, const char *text)
{
    return phub_buf_putn(buf, text, strlen(text));
}

static bool phub_buf_putc(PhubBuf *buf, char c)
{
    return phub_buf_putn(buf, &c, 1);
}

/* Escape a UTF-8 string for inclusion in a JSON string literal. */
static bool phub_buf_json_string(PhubBuf *buf, const char *text)
{
    const unsigned char *p = (const unsigned char *)(text ? text : "");
    char escaped[7];

    if (!phub_buf_putc(buf, '"'))
        return false;
    while (*p != '\0') {
        unsigned char c = *p++;
        switch (c) {
        case '"':
            if (!phub_buf_puts(buf, "\\\""))
                return false;
            break;
        case '\\':
            if (!phub_buf_puts(buf, "\\\\"))
                return false;
            break;
        case '\b':
            if (!phub_buf_puts(buf, "\\b"))
                return false;
            break;
        case '\f':
            if (!phub_buf_puts(buf, "\\f"))
                return false;
            break;
        case '\n':
            if (!phub_buf_puts(buf, "\\n"))
                return false;
            break;
        case '\r':
            if (!phub_buf_puts(buf, "\\r"))
                return false;
            break;
        case '\t':
            if (!phub_buf_puts(buf, "\\t"))
                return false;
            break;
        default:
            if (c < 0x20) {
                snprintf(escaped, sizeof(escaped), "\\u%04x", (unsigned)c);
                if (!phub_buf_puts(buf, escaped))
                    return false;
            } else if (!phub_buf_putc(buf, (char)c)) {
                return false;
            }
            break;
        }
    }
    return phub_buf_putc(buf, '"');
}

/* ------------------------------------------------------------------------- */
/* UTF-8 / UTF-16 conversion                                                 */
/* ------------------------------------------------------------------------- */

static size_t phub_utf8_encode(uint32_t code, char out[4])
{
    if (code <= 0x7f) {
        out[0] = (char)code;
        return 1;
    }
    if (code <= 0x7ff) {
        out[0] = (char)(0xc0 | (code >> 6));
        out[1] = (char)(0x80 | (code & 0x3f));
        return 2;
    }
    if (code <= 0xffff) {
        out[0] = (char)(0xe0 | (code >> 12));
        out[1] = (char)(0x80 | ((code >> 6) & 0x3f));
        out[2] = (char)(0x80 | (code & 0x3f));
        return 3;
    }
    out[0] = (char)(0xf0 | (code >> 18));
    out[1] = (char)(0x80 | ((code >> 12) & 0x3f));
    out[2] = (char)(0x80 | ((code >> 6) & 0x3f));
    out[3] = (char)(0x80 | (code & 0x3f));
    return 4;
}

/*
 * Convert a Java string (UTF-16, possibly containing surrogate pairs) to
 * malloc'd UTF-8. JNI's GetStringUTFChars uses modified UTF-8 (CESU-8), which
 * is not valid input for QuickJS, so the conversion is done explicitly here.
 */
static char *phub_jstring_to_utf8(JNIEnv *env, jstring value, size_t *out_len)
{
    jsize units_len;
    const jchar *units;
    char *out;
    size_t cap;
    size_t len = 0;
    jsize i;

    if (value == NULL)
        return NULL;
    units_len = (*env)->GetStringLength(env, value);
    if (units_len < 0)
        return NULL;
    units = (*env)->GetStringChars(env, value, NULL);
    if (units == NULL)
        return NULL;
    cap = (size_t)units_len * 3 + 1;
    out = (char *)malloc(cap);
    if (out == NULL) {
        (*env)->ReleaseStringChars(env, value, units);
        return NULL;
    }
    for (i = 0; i < units_len; i++) {
        uint32_t code = (uint32_t)units[i];
        if (code >= 0xd800 && code <= 0xdbff && (i + 1) < units_len) {
            uint32_t low = (uint32_t)units[i + 1];
            if (low >= 0xdc00 && low <= 0xdfff) {
                code = 0x10000u + ((code - 0xd800u) << 10) + (low - 0xdc00u);
                i++;
            } else {
                code = 0xfffd;
            }
        } else if (code >= 0xdc00 && code <= 0xdfff) {
            code = 0xfffd;
        }
        len += phub_utf8_encode(code, out + len);
    }
    out[len] = '\0';
    (*env)->ReleaseStringChars(env, value, units);
    if (out_len != NULL)
        *out_len = len;
    return out;
}

/* Decode one UTF-8 code point; invalid input becomes U+FFFD. */
static uint32_t phub_utf8_decode(const unsigned char **cursor)
{
    const unsigned char *p = *cursor;
    uint32_t code;
    int extra;
    int i;

    if (*p < 0x80) {
        *cursor = p + 1;
        return *p;
    }
    if ((*p & 0xe0) == 0xc0) {
        code = *p & 0x1f;
        extra = 1;
    } else if ((*p & 0xf0) == 0xe0) {
        code = *p & 0x0f;
        extra = 2;
    } else if ((*p & 0xf8) == 0xf0) {
        code = *p & 0x07;
        extra = 3;
    } else {
        *cursor = p + 1;
        return 0xfffd;
    }
    p++;
    for (i = 0; i < extra; i++) {
        if ((p[i] & 0xc0) != 0x80) {
            *cursor = p + i;
            return 0xfffd;
        }
        code = (code << 6) | (p[i] & 0x3f);
    }
    *cursor = p + extra;
    if (extra == 2 && (code < 0x800 || (code >= 0xd800 && code <= 0xdfff)))
        return 0xfffd;
    if (extra == 3 && (code < 0x10000 || code > 0x10ffff))
        return 0xfffd;
    return code;
}

/* Convert malloc'd UTF-8 to a Java string, replacing invalid bytes. */
static jstring phub_utf8_to_jstring(JNIEnv *env, const char *text, size_t len)
{
    /* A zero length denotes a NUL-terminated string for literal replies. */
    if (text == NULL)
        return NULL;
    if (len == 0)
        len = strlen(text);
    const unsigned char *cursor = (const unsigned char *)text;
    const unsigned char *end = cursor + len;
    jchar *units;
    size_t units_len = 0;
    size_t i = 0;
    jstring result;

    /* Worst case: one UTF-16 unit per byte. */
    if (len > (size_t)INT32_MAX / 2)
        return NULL;
    units = (jchar *)malloc((len * 2 + 1) * sizeof(jchar));
    if (units == NULL)
        return NULL;
    while (cursor < end) {
        uint32_t code = phub_utf8_decode(&cursor);
        if (code >= 0x10000) {
            code -= 0x10000;
            units[units_len++] = (jchar)(0xd800 + (code >> 10));
            units[units_len++] = (jchar)(0xdc00 + (code & 0x3ff));
        } else {
            units[units_len++] = (jchar)code;
        }
    }
    result = (*env)->NewString(env, units, (jsize)units_len);
    free(units);
    (void)i;
    return result;
}

/* ------------------------------------------------------------------------- */
/* Validation helpers                                                        */
/* ------------------------------------------------------------------------- */

static bool phub_is_hex_lower(char c)
{
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
}

static bool phub_is_uuid(const char *text)
{
    size_t i;
    if (text == NULL || strlen(text) != 36)
        return false;
    for (i = 0; i < 36; i++) {
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            if (text[i] != '-')
                return false;
        } else if (!phub_is_hex_lower(text[i])) {
            return false;
        }
    }
    return true;
}

static const char *phub_zero_uuid(void)
{
    return "00000000-0000-0000-0000-000000000000";
}

static const char *phub_safe_uuid_or_zero(const char *text)
{
    return phub_is_uuid(text) ? text : phub_zero_uuid();
}

static const char *const PHUB_SERVICE_ERROR_CODES[] = {
    "unavailable",
    "host_incompatible",
    "login_required",
    "service_not_declared",
    "permission_denied",
    "consent_required",
    "service_not_installed",
    "installation_invalid",
    "version_mismatch",
    "version_conflict",
    "service_unavailable",
    "service_revoked",
    "policy_expired",
    "device_mismatch",
    "device_busy",
    "control_required",
    "control_busy",
    "bluetooth_off",
    "invalid_params",
    "method_not_found",
    "timeout",
    "cancelled",
    "session_closed",
    "runtime_failed",
    "resource_exhausted",
    "device_rejected",
    "device_timeout",
    "stop_unconfirmed",
};

static bool phub_is_service_error_code(const char *code)
{
    size_t i;
    if (code == NULL)
        return false;
    for (i = 0; i < sizeof(PHUB_SERVICE_ERROR_CODES) / sizeof(PHUB_SERVICE_ERROR_CODES[0]); i++) {
        if (strcmp(code, PHUB_SERVICE_ERROR_CODES[i]) == 0)
            return true;
    }
    return false;
}

static bool phub_is_valid_instance_name(const char *name)
{
    size_t i;
    size_t len;
    if (name == NULL)
        return false;
    len = strlen(name);
    if (len == 0 || len > PHUB_MAX_INSTANCE_NAME)
        return false;
    for (i = 0; i < len; i++) {
        char c = name[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_' || c == '.';
        if (!ok)
            return false;
    }
    return true;
}

/* ------------------------------------------------------------------------- */
/* SHA-256 (self-contained; used to verify the service source)               */
/* ------------------------------------------------------------------------- */

typedef struct PhubSha256 {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t data[64];
    size_t datalen;
} PhubSha256;

static const uint32_t PHUB_SHA256_K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u,
    0x923f82a4u, 0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u,
    0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u,
    0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
    0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au,
    0x5b9cca4fu, 0x682e6ff3u, 0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
};

#define PHUB_ROTR32(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

static void phub_sha256_transform(PhubSha256 *ctx, const uint8_t block[64])
{
    uint32_t w[64];
    uint32_t a, b, c, d, e, f, g, h;
    uint32_t t1, t2;
    int i;

    for (i = 0; i < 16; i++) {
        w[i] = ((uint32_t)block[i * 4] << 24) | ((uint32_t)block[i * 4 + 1] << 16) |
               ((uint32_t)block[i * 4 + 2] << 8) | (uint32_t)block[i * 4 + 3];
    }
    for (i = 16; i < 64; i++) {
        uint32_t s0 = PHUB_ROTR32(w[i - 15], 7) ^ PHUB_ROTR32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = PHUB_ROTR32(w[i - 2], 17) ^ PHUB_ROTR32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    a = ctx->state[0];
    b = ctx->state[1];
    c = ctx->state[2];
    d = ctx->state[3];
    e = ctx->state[4];
    f = ctx->state[5];
    g = ctx->state[6];
    h = ctx->state[7];

    for (i = 0; i < 64; i++) {
        uint32_t s1 = PHUB_ROTR32(e, 6) ^ PHUB_ROTR32(e, 11) ^ PHUB_ROTR32(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t s0 = PHUB_ROTR32(a, 2) ^ PHUB_ROTR32(a, 13) ^ PHUB_ROTR32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);

        t1 = h + s1 + ch + PHUB_SHA256_K[i] + w[i];
        t2 = s0 + maj;
        h = g;
        g = f;
        f = e;
        e = d + t1;
        d = c;
        c = b;
        b = a;
        a = t1 + t2;
    }

    ctx->state[0] += a;
    ctx->state[1] += b;
    ctx->state[2] += c;
    ctx->state[3] += d;
    ctx->state[4] += e;
    ctx->state[5] += f;
    ctx->state[6] += g;
    ctx->state[7] += h;
}

static void phub_sha256_init(PhubSha256 *ctx)
{
    ctx->datalen = 0;
    ctx->bitlen = 0;
    ctx->state[0] = 0x6a09e667u;
    ctx->state[1] = 0xbb67ae85u;
    ctx->state[2] = 0x3c6ef372u;
    ctx->state[3] = 0xa54ff53au;
    ctx->state[4] = 0x510e527fu;
    ctx->state[5] = 0x9b05688cu;
    ctx->state[6] = 0x1f83d9abu;
    ctx->state[7] = 0x5be0cd19u;
}

static void phub_sha256_update(PhubSha256 *ctx, const uint8_t *data, size_t len)
{
    size_t i;

    for (i = 0; i < len; i++) {
        ctx->data[ctx->datalen++] = data[i];
        if (ctx->datalen == 64) {
            phub_sha256_transform(ctx, ctx->data);
            ctx->bitlen += 512;
            ctx->datalen = 0;
        }
    }
}

static void phub_sha256_final(PhubSha256 *ctx, uint8_t digest[32])
{
    size_t i = ctx->datalen;

    ctx->data[i++] = 0x80;
    if (i > 56) {
        while (i < 64)
            ctx->data[i++] = 0;
        phub_sha256_transform(ctx, ctx->data);
        i = 0;
    }
    while (i < 56)
        ctx->data[i++] = 0;
    ctx->bitlen += (uint64_t)ctx->datalen * 8;
    for (int shift = 56; shift >= 0; shift -= 8)
        ctx->data[i++] = (uint8_t)(ctx->bitlen >> shift);
    phub_sha256_transform(ctx, ctx->data);

    for (i = 0; i < 8; i++) {
        digest[i * 4] = (uint8_t)(ctx->state[i] >> 24);
        digest[i * 4 + 1] = (uint8_t)(ctx->state[i] >> 16);
        digest[i * 4 + 2] = (uint8_t)(ctx->state[i] >> 8);
        digest[i * 4 + 3] = (uint8_t)(ctx->state[i]);
    }
}

static void phub_sha256_hex(const uint8_t *data, size_t len, char out[65])
{
    static const char hex[] = "0123456789abcdef";
    PhubSha256 ctx;
    uint8_t digest[32];
    size_t i;

    phub_sha256_init(&ctx);
    phub_sha256_update(&ctx, data, len);
    phub_sha256_final(&ctx, digest);
    for (i = 0; i < 32; i++) {
        out[i * 2] = hex[digest[i] >> 4];
        out[i * 2 + 1] = hex[digest[i] & 0x0f];
    }
    out[64] = '\0';
}

static bool phub_constant_time_equals(const char *a, const char *b, size_t len)
{
    unsigned char diff = 0;
    size_t i;
    for (i = 0; i < len; i++)
        diff |= (unsigned char)(a[i] ^ b[i]);
    return diff == 0;
}

/* ------------------------------------------------------------------------- */
/* Instance state                                                            */
/* ------------------------------------------------------------------------- */

typedef struct PhubPendingInvoke {
    JSValue promise;
    JSValue request_id;
    JSValue session_id;
    int64_t created_ms;
    bool active;
} PhubPendingInvoke;

typedef struct PhubInstanceTag {
    uint32_t magic;
    char instance_name[PHUB_MAX_INSTANCE_NAME + 1];
    int heap_bytes;
    int stack_bytes;
    int exec_slice_ms;
    bool restricted;

    JSRuntime *rt;
    JSContext *ctx;
    JSValue promise_resolve;
    JSValue service_exports;
    bool service_started;
    bool closed;

    /* Lifecycle. `destroyed` is read under `lock`; entry points refuse to
     * touch the runtime once it is set. `refs` is guarded by the registry lock
     * so a JNI call may hold the instance across a concurrent nativeDestroy. */
    bool destroyed;
    int refs;

    pthread_mutex_t lock;

    /* Interrupt state is read from JS on the instance thread and written by
     * nativeInterrupt() from any thread. */
    volatile int interrupt_requested;
    volatile int64_t deadline_ms;
    volatile int deadline_hit;
    int unhandled_rejections;

    int64_t budget_window_ms;
    int64_t budget_used_ms;

    char **outbound;
    int outbound_count;
    int outbound_capacity;
    size_t outbound_bytes;
    int outbound_overflow;

    PhubPendingInvoke pending[PHUB_MAX_PENDING_INVOKES];
    int pending_count;

    /* Trusted caller stamped by nativeDispatch before __phubInvoke. Host-port
     * commands that omit an identity are filled from these values; a value the
     * bootstrap captured for its own async scope is preserved. */
    char current_session_id[64];
    char current_request_id[128];
} PhubInstance;

static void phub_instance_teardown(PhubInstance *instance);

static pthread_mutex_t phub_registry_lock = PTHREAD_MUTEX_INITIALIZER;
static struct PhubInstanceTag *phub_registry[PHUB_MAX_WORKERS_PER_HOST];

static bool phub_registry_add(PhubInstance *instance)
{
    int i;
    bool added = false;
    pthread_mutex_lock(&phub_registry_lock);
    for (i = 0; i < PHUB_MAX_WORKERS_PER_HOST; i++) {
        if (phub_registry[i] == NULL) {
            phub_registry[i] = instance;
            added = true;
            break;
        }
    }
    pthread_mutex_unlock(&phub_registry_lock);
    return added;
}

static void phub_registry_remove(PhubInstance *instance)
{
    int i;
    pthread_mutex_lock(&phub_registry_lock);
    for (i = 0; i < PHUB_MAX_WORKERS_PER_HOST; i++) {
        if (phub_registry[i] == instance)
            phub_registry[i] = NULL;
    }
    pthread_mutex_unlock(&phub_registry_lock);
}

/*
 * Takes a reference on the instance registered under `handle`. The caller must
 * pair it with phub_instance_release(). Returns NULL for an unknown handle, so
 * a stale handle can never dereference freed memory.
 */
static PhubInstance *phub_instance_acquire(jlong handle)
{
    PhubInstance *instance;
    int i;
    if (handle == 0)
        return NULL;
    instance = (PhubInstance *)(intptr_t)handle;
    pthread_mutex_lock(&phub_registry_lock);
    for (i = 0; i < PHUB_MAX_WORKERS_PER_HOST; i++) {
        if (phub_registry[i] == instance) {
            instance->refs += 1;
            pthread_mutex_unlock(&phub_registry_lock);
            return instance;
        }
    }
    pthread_mutex_unlock(&phub_registry_lock);
    return NULL;
}

static void phub_instance_release(PhubInstance *instance)
{
    bool last;
    if (instance == NULL)
        return;
    pthread_mutex_lock(&phub_registry_lock);
    instance->refs -= 1;
    last = instance->refs <= 0;
    pthread_mutex_unlock(&phub_registry_lock);
    if (last)
        phub_instance_teardown(instance);
}

/*
 * Removes the instance from the registry and marks it destroyed so new JNI
 * calls fail fast. The runtime itself is freed by the last phub_instance_release
 * (the owner reference below), which may be after an in-flight dispatch, pump or
 * Binder callback has returned.
 */
static void phub_instance_destroy(PhubInstance *instance)
{
    if (instance == NULL)
        return;
    phub_registry_remove(instance);
    pthread_mutex_lock(&instance->lock);
    instance->destroyed = true;
    instance->closed = true;
    pthread_mutex_unlock(&instance->lock);
    phub_instance_release(instance);
}

/* ------------------------------------------------------------------------- */
/* Outbound host-port command queue                                          */
/* ------------------------------------------------------------------------- */

static void phub_outbound_clear(PhubInstance *instance)
{
    int i;
    for (i = 0; i < instance->outbound_count; i++)
        free(instance->outbound[i]);
    free(instance->outbound);
    instance->outbound = NULL;
    instance->outbound_count = 0;
    instance->outbound_capacity = 0;
    instance->outbound_bytes = 0;
    instance->outbound_overflow = 0;
}

static bool phub_outbound_push(PhubInstance *instance, const char *json, size_t len)
{
    char *copy;
    char **next;

    if (json == NULL || len == 0 || len > PHUB_MAX_MESSAGE_BYTES) {
        instance->outbound_overflow += 1;
        return false;
    }
    if (instance->outbound_count >= PHUB_MAX_OUTBOUND_COMMANDS ||
        instance->outbound_bytes + len > PHUB_MAX_OUTBOUND_BYTES) {
        instance->outbound_overflow += 1;
        return false;
    }
    if (instance->outbound_count == instance->outbound_capacity) {
        int capacity = instance->outbound_capacity ? instance->outbound_capacity * 2 : 8;
        if (capacity > PHUB_MAX_OUTBOUND_COMMANDS)
            capacity = PHUB_MAX_OUTBOUND_COMMANDS;
        next = (char **)realloc(instance->outbound, (size_t)capacity * sizeof(char *));
        if (next == NULL) {
            instance->outbound_overflow += 1;
            return false;
        }
        instance->outbound = next;
        instance->outbound_capacity = capacity;
    }
    copy = (char *)malloc(len + 1);
    if (copy == NULL) {
        instance->outbound_overflow += 1;
        return false;
    }
    memcpy(copy, json, len);
    copy[len] = '\0';
    instance->outbound[instance->outbound_count++] = copy;
    instance->outbound_bytes += len;
    return true;
}

/* ------------------------------------------------------------------------- */
/* JS helpers                                                                */
/* ------------------------------------------------------------------------- */

static void phub_js_set_error(JSContext *ctx, const char *code, const char *message)
{
    JSValue error = JS_NewError(ctx);
    if (JS_IsException(error)) {
        JS_ThrowInternalError(ctx, "%s", message != NULL ? message : "runtime error");
        return;
    }
    JS_DefinePropertyValueStr(ctx, error, "code", JS_NewString(ctx, code), JS_PROP_C_W_E);
    JS_DefinePropertyValueStr(ctx, error, "message", JS_NewString(ctx, message), JS_PROP_C_W_E);
    JS_Throw(ctx, error);
}

static void phub_truncate_utf8(char *text, size_t max_len)
{
    size_t len = strlen(text);
    if (len <= max_len)
        return;
    len = max_len;
    while (len > 0 && (((unsigned char)text[len]) & 0xc0) == 0x80)
        len--;
    text[len] = '\0';
}

/* Convert any JS value to malloc'd UTF-8 (used for error messages). */
static char *phub_js_value_to_utf8(JSContext *ctx, JSValueConst value, size_t *out_len)
{
    const char *text;
    size_t len;
    char *copy;

    text = JS_ToCStringLen(ctx, &len, value);
    if (text == NULL)
        return NULL;
    copy = (char *)malloc(len + 1);
    if (copy != NULL) {
        memcpy(copy, text, len);
        copy[len] = '\0';
        if (out_len != NULL)
            *out_len = len;
    }
    JS_FreeCString(ctx, text);
    return copy;
}

/*
 * Extract a UUID string value, or NULL when it is absent/invalid. Callers use
 * this to keep the pending request/session identity on async failures instead
 * of collapsing to the zero UUID (which the broker drops).
 */
static char *phub_js_uuid_text(JSContext *ctx, JSValueConst value)
{
    char *text;
    if (!JS_IsString(value))
        return NULL;
    text = phub_js_value_to_utf8(ctx, value, NULL);
    if (text == NULL) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return NULL;
    }
    if (!phub_is_uuid(text)) {
        free(text);
        return NULL;
    }
    return text;
}

/*
 * Extract code/message/retryable from a thrown value or rejection reason
 * without losing ownership. Falls back to runtime_failed.
 */
static void phub_js_describe_value(JSContext *ctx, JSValueConst value,
                                   char *code, size_t code_size,
                                   char *message, size_t message_size,
                                   int *retryable)
{
    char *text = NULL;
    size_t text_len = 0;
    JSValue code_value;
    JSValue message_value;

    snprintf(code, code_size, "runtime_failed");
    message[0] = '\0';
    if (retryable != NULL)
        *retryable = 0;

    if (JS_IsObject(value)) {
        code_value = JS_GetPropertyStr(ctx, value, "code");
        if (JS_IsString(code_value)) {
            text = phub_js_value_to_utf8(ctx, code_value, &text_len);
            if (text != NULL && phub_is_service_error_code(text))
                snprintf(code, code_size, "%s", text);
            free(text);
            text = NULL;
        }
        JS_FreeValue(ctx, code_value);

        message_value = JS_GetPropertyStr(ctx, value, "message");
        if (JS_IsString(message_value)) {
            text = phub_js_value_to_utf8(ctx, message_value, &text_len);
            if (text != NULL)
                snprintf(message, message_size, "%s", text);
            free(text);
            text = NULL;
        }
        JS_FreeValue(ctx, message_value);

        if (retryable != NULL) {
            JSValue retry_value = JS_GetPropertyStr(ctx, value, "retryable");
            int truth = JS_ToBool(ctx, retry_value);
            if (truth > 0)
                *retryable = 1;
            JS_FreeValue(ctx, retry_value);
        }
    }

    if (message[0] == '\0') {
        text = phub_js_value_to_utf8(ctx, value, &text_len);
        if (text != NULL)
            snprintf(message, message_size, "%s", text);
        free(text);
    }
    if (message[0] == '\0')
        snprintf(message, message_size, "JavaScript runtime error");
    phub_truncate_utf8(message, PHUB_MAX_ERROR_MESSAGE);
}

/*
 * Clear the pending JS exception and turn it into a stable error code and
 * message. Deadline/interrupt flags take precedence over the thrown value.
 */
static void phub_js_take_exception(PhubInstance *instance, char *code, size_t code_size,
                                   char *message, size_t message_size)
{
    JSContext *ctx = instance->ctx;
    JSValue exception = JS_GetException(ctx);
    int retryable = 0;

    if (JS_IsException(exception) || JS_IsUndefined(exception) || JS_IsNull(exception)) {
        JS_FreeValue(ctx, exception);
        snprintf(code, code_size, "runtime_failed");
        snprintf(message, message_size, "JavaScript exception without a value");
        return;
    }

    phub_js_describe_value(ctx, exception, code, code_size, message, message_size, &retryable);
    JS_FreeValue(ctx, exception);

    if (strstr(message, "out of memory") != NULL) {
        snprintf(code, code_size, "resource_exhausted");
        snprintf(message, message_size, "JavaScript heap limit exceeded");
    } else if (__atomic_load_n(&instance->deadline_hit, __ATOMIC_ACQUIRE)) {
        snprintf(code, code_size, "timeout");
        snprintf(message, message_size, "JavaScript execution exceeded the %d ms slice",
                 instance->exec_slice_ms);
    } else if (__atomic_load_n(&instance->interrupt_requested, __ATOMIC_ACQUIRE)) {
        snprintf(code, code_size, "cancelled");
        snprintf(message, message_size, "JavaScript execution was interrupted");
    }
}

/* JSON.stringify with an output size limit. */
static char *phub_js_stringify(JSContext *ctx, JSValueConst value, size_t limit,
                               bool *too_large, bool *failed)
{
    JSValue json;
    const char *text;
    size_t len;
    char *copy = NULL;

    if (too_large != NULL)
        *too_large = false;
    if (failed != NULL)
        *failed = false;

    json = JS_JSONStringify(ctx, value, JS_UNDEFINED, JS_UNDEFINED);
    if (JS_IsException(json)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        if (failed != NULL)
            *failed = true;
        return NULL;
    }
    if (!JS_IsString(json)) {
        JS_FreeValue(ctx, json);
        if (failed != NULL)
            *failed = true;
        return NULL;
    }
    text = JS_ToCStringLen(ctx, &len, json);
    if (text == NULL) {
        JS_FreeValue(ctx, json);
        if (failed != NULL)
            *failed = true;
        return NULL;
    }
    if (len > limit) {
        if (too_large != NULL)
            *too_large = true;
    } else {
        copy = (char *)malloc(len + 1);
        if (copy != NULL) {
            memcpy(copy, text, len);
            copy[len] = '\0';
        } else if (failed != NULL) {
            *failed = true;
        }
    }
    JS_FreeCString(ctx, text);
    JS_FreeValue(ctx, json);
    return copy;
}

/* Manual JSON error response, usable even when the JS context is gone. */
static char *phub_error_response(const char *request_id, const char *session_id,
                                 const char *code, const char *message, int retryable)
{
    PhubBuf buf;
    phub_buf_init(&buf);
    if (!phub_buf_puts(&buf, "{\"requestId\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, phub_safe_uuid_or_zero(request_id)))
        goto fail;
    if (!phub_buf_puts(&buf, ",\"sessionId\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, phub_safe_uuid_or_zero(session_id)))
        goto fail;
    if (!phub_buf_puts(&buf, ",\"ok\":false,\"error\":{\"code\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, phub_is_service_error_code(code) ? code : "runtime_failed"))
        goto fail;
    if (!phub_buf_puts(&buf, ",\"message\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, message != NULL ? message : "runtime error"))
        goto fail;
    if (!phub_buf_puts(&buf, retryable ? ",\"retryable\":true}}" : ",\"retryable\":false}}"))
        goto fail;
    return buf.data;
fail:
    phub_buf_free(&buf);
    return NULL;
}

/* Response envelope for nativeLoad(): {ok:true} or {ok:false,error:{...}}. */
static char *phub_load_error_response(const char *code, const char *message)
{
    PhubBuf buf;
    phub_buf_init(&buf);
    if (!phub_buf_puts(&buf, "{\"ok\":false,\"error\":{\"code\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, phub_is_service_error_code(code) ? code : "runtime_failed"))
        goto fail;
    if (!phub_buf_puts(&buf, ",\"message\":"))
        goto fail;
    if (!phub_buf_json_string(&buf, message != NULL ? message : "load failed"))
        goto fail;
    if (!phub_buf_puts(&buf, "}}"))
        goto fail;
    return buf.data;
fail:
    phub_buf_free(&buf);
    return NULL;
}

/*
 * Successful ServiceWireResponse. Takes ownership of `result` (may be
 * JS_UNDEFINED). `limit` leaves room for the pump wrapper when a deferred
 * response is queued as a host-port command.
 */
static char *phub_success_response(PhubInstance *instance, JSValueConst request_id,
                                   JSValueConst session_id, JSValue result, size_t limit)
{
    JSContext *ctx = instance->ctx;
    JSValue object;
    char *json = NULL;
    char *request_text = phub_js_uuid_text(ctx, request_id);
    char *session_text = phub_js_uuid_text(ctx, session_id);
    bool too_large = false;
    bool failed = false;

    object = JS_NewObject(ctx);
    if (JS_IsException(object)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        JS_FreeValue(ctx, result);
        free(request_text);
        free(session_text);
        return phub_error_response(NULL, NULL, "resource_exhausted",
                                   "out of memory while building the response", 1);
    }
    JS_SetPropertyStr(ctx, object, "requestId", JS_DupValue(ctx, request_id));
    JS_SetPropertyStr(ctx, object, "sessionId", JS_DupValue(ctx, session_id));
    JS_SetPropertyStr(ctx, object, "ok", JS_NewBool(ctx, 1));
    JS_SetPropertyStr(ctx, object, "result", JS_IsUndefined(result) ? JS_NULL : result);

    json = phub_js_stringify(ctx, object, limit, &too_large, &failed);
    JS_FreeValue(ctx, object);

    if (json == NULL) {
        if (too_large) {
            json = phub_error_response(request_text, session_text, "resource_exhausted",
                                       "service response exceeds the message size limit", 0);
        } else {
            json = phub_error_response(request_text, session_text, "runtime_failed",
                                       "service result is not JSON serializable", 0);
        }
    }
    free(request_text);
    free(session_text);
    return json;
}

/* ------------------------------------------------------------------------- */
/* JS bootstrap                                                              */
/* ------------------------------------------------------------------------- */

/*
 * Installs the `__host` port surface and the service lifecycle. Kept in
 * ES2015 syntax (no optional chaining, no top-level await, no import).
 */
static const char PHUB_BOOTSTRAP_SOURCE[] =
    "(function () {\n"
    "  'use strict';\n"
    "  var restricted = globalThis.__phubRestricted; delete globalThis.__phubRestricted;\n"
    "  var nativeCall = globalThis.__phubNativeCall;\n"
    "  var nativeNow = globalThis.__phubNow;\n"
    "  if (typeof nativeCall !== 'function' || typeof nativeNow !== 'function') {\n"
    "    throw new Error('phub native bridge is not installed');\n"
    "  }\n"
    "  try { delete globalThis.__phubNativeCall; } catch (e) {}\n"
    "  try { delete globalThis.__phubNow; } catch (e) {}\n"
    "\n"
    "  var MAX_TIMERS = 16;\n"
    "  var MIN_TIMER_MS = 100;\n"
    "  var MAX_LOG_CHARS = 4096;\n"
    "  var hostSeq = 0;\n"
    "  var timerSeq = 0;\n"
    "  var eventSeq = 0;\n"
    "  var timerCount = 0;\n"
    "  var pendingHost = Object.create(null);\n"
    "  var subscriptions = Object.create(null);\n"
    "  var timers = Object.create(null);\n"
    "  var service = null;\n"
    "  var currentOwner = null;\n"
    "  var nativeThen = Promise.prototype.then;\n"
    "\n"
    "  function withOwner(owner, fn) {\n"
    "    var previous = currentOwner;\n"
    "    currentOwner = owner;\n"
    "    try { return fn(); } finally { currentOwner = previous; }\n"
    "  }\n"
    "  /*\n"
    "   * Attach the invoke identity to continuations of a host promise so an async\n"
    "   * continuation from session A cannot be stamped with session B's request.\n"
    "   * The promise stays a real Promise (QuickJS promise state is used natively).\n"
    "   */\n"
    "  function scopedPromise(owner, promise) {\n"
    "    try {\n"
    "      Object.defineProperty(promise, 'then', {\n"
    "        configurable: true,\n"
    "        writable: true,\n"
    "        value: function (onFulfilled, onRejected) {\n"
    "          var chained = nativeThen.call(promise,\n"
    "            typeof onFulfilled === 'function'\n"
    "              ? function (value) {\n"
    "                  return withOwner(owner, function () { return onFulfilled(value); });\n"
    "                }\n"
    "              : undefined,\n"
    "            typeof onRejected === 'function'\n"
    "              ? function (error) {\n"
    "                  return withOwner(owner, function () { return onRejected(error); });\n"
    "                }\n"
    "              : undefined);\n"
    "          return scopedPromise(owner, chained);\n"
    "        }\n"
    "      });\n"
    "    } catch (e) {}\n"
    "    return promise;\n"
    "  }\n"
    "\n"
    "  function fail(code, message) {\n"
    "    var error = new Error(message);\n"
    "    error.code = code;\n"
    "    return error;\n"
    "  }\n"
    "  function isFiniteNumber(value) {\n"
    "    return typeof value === 'number' && isFinite(value);\n"
    "  }\n"
    "  function isoNow() {\n"
    "    try { return new Date().toISOString(); }\n"
    "    catch (e) { return '1970-01-01T00:00:00.000Z'; }\n"
    "  }\n"
    "  function safeString(value, limit) {\n"
    "    var text;\n"
    "    try { text = String(value); } catch (e) { text = '[unprintable]'; }\n"
    "    if (typeof limit === 'number' && text.length > limit) text = text.slice(0, limit);\n"
    "    return text;\n"
    "  }\n"
    "  function send(command) {\n"
    "    var json;\n"
    "    if (currentOwner !== null) {\n"
    "      if (typeof currentOwner.sessionId === 'string' && currentOwner.sessionId.length > 0)\n"
    "        command.sessionId = currentOwner.sessionId;\n"
    "      if (typeof currentOwner.requestId === 'string' && currentOwner.requestId.length > 0)\n"
    "        command.callRequestId = currentOwner.requestId;\n"
    "    }\n"
    "    try { json = JSON.stringify(command); }\n"
    "    catch (e) {\n"
    "      throw fail('invalid_params', 'value is not JSON serializable: ' +\n"
    "        safeString(e && e.message ? e.message : e, 200));\n"
    "    }\n"
    "    nativeCall(json);\n"
    "  }\n"
    "  function log(level, message) {\n"
    "    if (typeof level !== 'string') { message = level; level = 'info'; }\n"
    "    if (level.length === 0) level = 'info';\n"
    "    send({\n"
    "      port: 'log',\n"
    "      level: safeString(level, 32),\n"
    "      message: safeString(message === undefined ? '' : message, MAX_LOG_CHARS)\n"
    "    });\n"
    "  }\n"
    "  function emit(name, data) {\n"
    "    if (typeof name !== 'string' || name.length === 0)\n"
    "      throw fail('invalid_params', 'emit requires a non-empty event name');\n"
    "    eventSeq += 1;\n"
    "    send({\n"
    "      port: 'event',\n"
    "      name: name,\n"
    "      seq: eventSeq,\n"
    "      emittedAt: isoNow(),\n"
    "      data: data === undefined ? null : data\n"
    "    });\n"
    "  }\n"
    "  function hostRequest(port, op, payload) {\n"
    "    hostSeq += 1;\n"
    "    var requestId = 'host-' + hostSeq;\n"
    "    var owner = currentOwner;\n"
    "    return scopedPromise(owner, new Promise(function (resolve, reject) {\n"
    "      pendingHost[requestId] = { resolve: resolve, reject: reject };\n"
    "      try {\n"
    "        send({ port: port, op: op, requestId: requestId,\n"
    "               payload: payload === undefined ? null : payload });\n"
    "      } catch (e) {\n"
    "        delete pendingHost[requestId];\n"
    "        reject(e);\n"
    "      }\n"
    "    }));\n"
    "  }\n"
    "  function scheduleTimer(callback, delayMs, repeat) {\n"
    "    if (typeof callback !== 'function')\n"
    "      throw new TypeError('timer callback must be a function');\n"
    "    if (!isFiniteNumber(delayMs))\n"
    "      throw new TypeError('timer delay must be a finite number');\n"
    "    if (timerCount >= MAX_TIMERS)\n"
    "      throw fail('resource_exhausted', 'timer limit reached (16)');\n"
    "    var delay = Math.floor(delayMs);\n"
    "    if (delay < MIN_TIMER_MS) delay = MIN_TIMER_MS;\n"
    "    timerSeq += 1;\n"
    "    var id = 't' + timerSeq;\n"
    "    var base = 0;\n"
    "    try { base = nativeNow(); } catch (e) { base = 0; }\n"
    "    var owner = currentOwner;\n"
    "    timers[id] = { id: id, due: base + delay,\n"
    "      interval: repeat === true ? delay : 0,\n"
    "      callback: function () { withOwner(owner, callback); } };\n"
    "    timerCount += 1;\n"
    "    send({ port: 'timer', op: 'set', id: id, delayMs: delay });\n"
    "    return id;\n"
    "  }\n"
    "  function scheduleAfter(delayMs, callback) {\n"
    "    return scheduleTimer(callback, delayMs, false);\n"
    "  }\n"
    "  function scheduleEvery(delayMs, callback) {\n"
    "    return scheduleTimer(callback, delayMs, true);\n"
    "  }\n"
    "  function scheduleInterval(callback, delayMs) {\n"
    "    return scheduleTimer(callback, delayMs, true);\n"
    "  }\n"
    "  function clearTimer(id) {\n"
    "    var key = String(id);\n"
    "    if (!timers[key]) return false;\n"
    "    delete timers[key];\n"
    "    timerCount -= 1;\n"
    "    send({ port: 'timer', op: 'clear', id: key });\n"
    "    return true;\n"
    "  }\n"
    "  function makeContext() {\n"
    "    var ctx = {\n"
    "      runtime: Object.freeze({ abi: 'phub-service-js-v1', engine: 'quickjs',\n"
    "                               version: '2026-06-04' }),\n"
    "      ble: {\n"
    "        read: function (uuid, options) {\n"
    "          return hostRequest('ble', 'read', { uuid: safeString(uuid, 128),\n"
    "            options: options === undefined ? null : options });\n"
    "        },\n"
    "        write: function (uuid, data, options) {\n"
    "          return hostRequest('ble', 'write', { uuid: safeString(uuid, 128),\n"
    "            data: data === undefined ? null : data,\n"
    "            options: options === undefined ? null : options });\n"
    "        },\n"
    "        subscribe: function (uuid, listener) {\n"
    "          if (typeof listener !== 'function')\n"
    "            throw new TypeError('ble.subscribe listener must be a function');\n"
    "          var owner = currentOwner;\n"
    "          return hostRequest('ble', 'subscribe', { uuid: safeString(uuid, 128) })\n"
    "            .then(function (subscription) {\n"
    "              if (!subscription || typeof subscription.id !== 'string')\n"
    "                throw fail('runtime_failed', 'ble.subscribe returned no subscription id');\n"
    "              subscriptions[subscription.id] = { listener: listener, owner: owner };\n"
    "              return {\n"
    "                id: subscription.id,\n"
    "                uuid: subscription.uuid,\n"
    "                unsubscribe: function () {\n"
    "                  delete subscriptions[subscription.id];\n"
    "                  return hostRequest('ble', 'unsubscribe', { id: subscription.id });\n"
    "                }\n"
    "              };\n"
    "            });\n"
    "        },\n"
    "        unsubscribe: function (subscriptionId) {\n"
    "          var id = safeString(subscriptionId, 128);\n"
    "          delete subscriptions[id];\n"
    "          return hostRequest('ble', 'unsubscribe', { id: id });\n"
    "        }\n"
    "      },\n"
    "      timers: {\n"
    "        set: scheduleTimer,\n"
    "        clear: clearTimer,\n"
    "        setTimeout: scheduleTimer,\n"
    "        clearTimeout: clearTimer,\n"
    "        after: scheduleAfter,\n"
    "        every: scheduleEvery,\n"
    "        setInterval: scheduleInterval,\n"
    "        clearInterval: clearTimer\n"
    "      },\n"
    "      storage: {\n"
    "        get: function (key) {\n"
    "          return hostRequest('storage', 'get', { key: safeString(key, 256) });\n"
    "        },\n"
    "        set: function (key, value) {\n"
    "          return hostRequest('storage', 'set', { key: safeString(key, 256),\n"
    "            value: value === undefined ? null : value });\n"
    "        },\n"
    "        remove: function (key) {\n"
    "          return hostRequest('storage', 'remove', { key: safeString(key, 256) });\n"
    "        }\n"
    "      },\n"
    "      emit: emit,\n"
    "      log: log,\n"
    "      now: function () { return nativeNow(); }\n"
    "    };\n"
    "    if (restricted) { delete ctx.ble; delete ctx.storage; }\n"
    "    return ctx;\n"
    "  }\n"
    "  function startService(exportsObject) {\n"
    "    if (service !== null)\n"
    "      throw fail('runtime_failed', 'service is already started');\n"
    "    var factory = null;\n"
    "    if (exportsObject && typeof exportsObject.createService === 'function')\n"
    "      factory = exportsObject.createService;\n"
    "    else if (typeof globalThis.createService === 'function')\n"
    "      factory = globalThis.createService;\n"
    "    if (typeof factory !== 'function')\n"
    "      throw fail('installation_invalid', 'service must export createService(ctx)');\n"
    "    var definition = factory(makeContext());\n"
    "    if (!definition || typeof definition !== 'object')\n"
    "      throw fail('installation_invalid', 'createService must return an object');\n"
    "    if (!definition.methods || typeof definition.methods !== 'object')\n"
    "      throw fail('installation_invalid', 'createService must return a methods object');\n"
    "    service = {\n"
    "      methods: definition.methods,\n"
    "      onStop: typeof definition.onStop === 'function' ? definition.onStop : null\n"
    "    };\n"
    "    if (typeof definition.onStart === 'function')\n"
    "      return Promise.resolve(definition.onStart());\n"
    "    return undefined;\n"
    "  }\n"
    "  globalThis.__phubStart = startService;\n"
    "  globalThis.__phubInvoke = function (method, params, requestId, sessionId, deadlineMs) {\n"
    "    if (service === null) throw fail('service_unavailable', 'service is not started');\n"
    "    if (typeof method !== 'string' || method.length === 0)\n"
    "      throw fail('invalid_params', 'method must be a non-empty string');\n"
    "    var handler = service.methods[method];\n"
    "    if (typeof handler !== 'function')\n"
    "      throw fail('method_not_found', 'unknown method: ' + method);\n"
    "    var requestContext = Object.freeze({\n"
    "      requestId: requestId,\n"
    "      sessionId: sessionId,\n"
    "      deadlineMs: deadlineMs\n"
    "    });\n"
    "    var owner = { requestId: requestId, sessionId: sessionId };\n"
    "    return withOwner(owner, function () {\n"
    "      return handler.call(service.methods, params, requestContext);\n"
    "    });\n"
    "  };\n"
    "  globalThis.__phubStop = function (reason) {\n"
    "    var previous = service;\n"
    "    service = null;\n"
    "    var ids = Object.keys(timers);\n"
    "    for (var i = 0; i < ids.length; i += 1) {\n"
    "      delete timers[ids[i]];\n"
    "      timerCount -= 1;\n"
    "    }\n"
    "    if (previous && previous.onStop !== null)\n"
    "      return Promise.resolve(previous.onStop(safeString(reason, 128)));\n"
    "    return undefined;\n"
    "  };\n"
    "  globalThis.__phubRunTimers = function (nowMs) {\n"
    "    var clock = isFiniteNumber(nowMs) ? nowMs : 0;\n"
    "    var ran = 0;\n"
    "    var ids = Object.keys(timers);\n"
    "    for (var i = 0; i < ids.length; i += 1) {\n"
    "      var timer = timers[ids[i]];\n"
    "      if (timer && timer.due <= clock) {\n"
    "        if (timer.interval > 0) {\n"
    "          timer.due = clock + timer.interval;\n"
    "        } else {\n"
    "          delete timers[ids[i]];\n"
    "          timerCount -= 1;\n"
    "        }\n"
    "        ran += 1;\n"
    "        try { timer.callback(); }\n"
    "        catch (e) {\n"
    "          log('error', 'timer callback failed: ' +\n"
    "            safeString(e && e.message ? e.message : e, 500));\n"
    "        }\n"
    "      }\n"
    "    }\n"
    "    return ran;\n"
    "  };\n"
    "  globalThis.__phubHasTimers = function () { return timerCount > 0; };\n"
    "  globalThis.__phubHostResolve = function (payloadJson) {\n"
    "    var payload = JSON.parse(payloadJson);\n"
    "    if (!payload || typeof payload !== 'object')\n"
    "      throw fail('invalid_params', 'host reply must be an object');\n"
    "    var entry = pendingHost[payload.requestId];\n"
    "    if (!entry) return false;\n"
    "    delete pendingHost[payload.requestId];\n"
    "    if (payload.ok === true) {\n"
    "      entry.resolve(payload.result === undefined ? null : payload.result);\n"
    "    } else {\n"
    "      var info = payload.error || {};\n"
    "      entry.reject(fail(typeof info.code === 'string' ? info.code : 'runtime_failed',\n"
    "        safeString(info.message === undefined ? 'host operation failed' : info.message, 500)));\n"
    "    }\n"
    "    return true;\n"
    "  };\n"
    "  globalThis.__phubHostEvent = function (payloadJson) {\n"
    "    var payload = JSON.parse(payloadJson);\n"
    "    if (!payload || typeof payload !== 'object')\n"
    "      throw fail('invalid_params', 'host event must be an object');\n"
    "    var entry = subscriptions[payload.subscriptionId];\n"
    "    if (!entry || typeof entry.listener !== 'function') return false;\n"
    "    try {\n"
    "      withOwner(entry.owner, function () {\n"
    "        entry.listener(payload.data === undefined ? null : payload.data);\n"
    "      });\n"
    "    }\n"
    "    catch (e) {\n"
    "      log('error', 'event listener failed: ' +\n"
    "        safeString(e && e.message ? e.message : e, 500));\n"
    "    }\n"
    "    return true;\n"
    "  };\n"
    "})();\n";

static bool phub_js_is_empty_string(JSContext *ctx, JSValueConst value)
{
    const char *text;
    size_t len = 0;
    if (!JS_IsString(value))
        return true;
    text = JS_ToCStringLen(ctx, &len, value);
    if (text == NULL) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return true;
    }
    JS_FreeCString(ctx, text);
    return len == 0;
}

static JSValue phub_native_call(JSContext *ctx, JSValueConst this_val, int argc,
                                JSValueConst *argv)
{
    const char *text;
    size_t len;
    JSValue parsed;
    JSValue port_value;
    char *port = NULL;
    bool ok = false;

    (void)this_val;
    if (argc < 1 || !JS_IsString(argv[0]))
        return JS_ThrowTypeError(ctx, "host command must be a JSON string");
    text = JS_ToCStringLen(ctx, &len, argv[0]);
    if (text == NULL)
        return JS_EXCEPTION;
    if (len == 0 || len > PHUB_MAX_MESSAGE_BYTES) {
        JS_FreeCString(ctx, text);
        phub_js_set_error(ctx, "resource_exhausted", "host command exceeds 65536 bytes");
        return JS_EXCEPTION;
    }
    parsed = JS_ParseJSON(ctx, text, len, "<host-command>");
    if (JS_IsException(parsed)) {
        JS_FreeCString(ctx, text);
        JS_FreeValue(ctx, JS_GetException(ctx));
        phub_js_set_error(ctx, "invalid_params", "host command is not valid JSON");
        return JS_EXCEPTION;
    }
    if (JS_IsObject(parsed) && !JS_IsArray(ctx, parsed)) {
        port_value = JS_GetPropertyStr(ctx, parsed, "port");
        if (JS_IsString(port_value))
            port = phub_js_value_to_utf8(ctx, port_value, NULL);
        JS_FreeValue(ctx, port_value);
        if (port != NULL) {
            PhubInstance *owner = JS_GetRuntimeOpaque(JS_GetRuntime(ctx));
            if (strcmp(port, "event") == 0 || strcmp(port, "log") == 0 ||
                strcmp(port, "timer") == 0 || (owner && !owner->restricted &&
                (strcmp(port, "ble") == 0 || strcmp(port, "storage") == 0))) {
                ok = true;
            }
        }
    }
    if (!ok) {
        JS_FreeValue(ctx, parsed);
        free(port);
        JS_FreeCString(ctx, text);
        phub_js_set_error(ctx, "invalid_params",
                          "host command must be an object with a known port");
        return JS_EXCEPTION;
    }
    free(port);
    {
        PhubInstance *instance = (PhubInstance *)JS_GetRuntimeOpaque(JS_GetRuntime(ctx));
        const char *queued = text;
        char *stamped_text = NULL;
        size_t queued_len = len;
        if (instance == NULL) {
            JS_FreeValue(ctx, parsed);
            JS_FreeCString(ctx, text);
            phub_js_set_error(ctx, "runtime_failed", "runtime is not attached to an instance");
            return JS_EXCEPTION;
        }
        {
            /*
             * The bootstrap captures the trusted invoke identity per async scope
             * (see __phubInvoke/hostRequest in the JS bootstrap) and includes it
             * on each command. Only fill in a missing identity from the current
             * native stamp: overwriting a supplied value would re-attribute an
             * async continuation to whichever request most recently dispatched.
             */
            JSValue session_value = JS_GetPropertyStr(ctx, parsed, "sessionId");
            JSValue request_value = JS_GetPropertyStr(ctx, parsed, "callRequestId");
            bool session_missing = !JS_IsString(session_value) ||
                phub_js_is_empty_string(ctx, session_value);
            bool request_missing = !JS_IsString(request_value) ||
                phub_js_is_empty_string(ctx, request_value);
            if (session_missing) {
                JS_SetPropertyStr(ctx, parsed, "sessionId",
                                  JS_NewString(ctx, instance->current_session_id));
            }
            if (request_missing) {
                JS_SetPropertyStr(ctx, parsed, "callRequestId",
                                  JS_NewString(ctx, instance->current_request_id));
            }
            JS_FreeValue(ctx, session_value);
            JS_FreeValue(ctx, request_value);
            {
                JSValue stamped = JS_JSONStringify(ctx, parsed, JS_UNDEFINED, JS_UNDEFINED);
                if (!JS_IsException(stamped)) {
                    stamped_text = (char *)JS_ToCStringLen(ctx, &queued_len, stamped);
                    if (stamped_text != NULL &&
                        queued_len > 0 && queued_len <= PHUB_MAX_MESSAGE_BYTES) {
                        queued = stamped_text;
                    } else {
                        if (stamped_text != NULL)
                            JS_FreeCString(ctx, stamped_text);
                        stamped_text = NULL;
                        queued_len = len;
                    }
                } else {
                    JS_FreeValue(ctx, JS_GetException(ctx));
                }
                JS_FreeValue(ctx, stamped);
            }
        }
        JS_FreeValue(ctx, parsed);
        if (!phub_outbound_push(instance, queued, queued_len)) {
            if (stamped_text != NULL)
                JS_FreeCString(ctx, stamped_text);
            JS_FreeCString(ctx, text);
            phub_js_set_error(ctx, "resource_exhausted", "host command queue is full");
            return JS_EXCEPTION;
        }
        if (stamped_text != NULL)
            JS_FreeCString(ctx, stamped_text);
    }
    JS_FreeCString(ctx, text);
    return JS_TRUE;
}

static JSValue phub_native_now(JSContext *ctx, JSValueConst this_val, int argc,
                               JSValueConst *argv)
{
    (void)this_val;
    (void)argc;
    (void)argv;
    return JS_NewFloat64(ctx, (double)phub_now_ms());
}

static bool phub_install_bootstrap(PhubInstance *instance)
{
    JSContext *ctx = instance->ctx;
    JSValue global;
    JSValue result;

    global = JS_GetGlobalObject(ctx);
    if (JS_IsException(global))
        return false;
    JS_SetPropertyStr(ctx, global, "__phubRestricted", JS_NewBool(ctx, instance->restricted));
    JS_SetPropertyStr(ctx, global, "__phubNativeCall",
                      JS_NewCFunction(ctx, phub_native_call, "__phubNativeCall", 1));
    JS_SetPropertyStr(ctx, global, "__phubNow",
                      JS_NewCFunction(ctx, phub_native_now, "__phubNow", 0));
    JS_FreeValue(ctx, global);

    result = JS_Eval(ctx, PHUB_BOOTSTRAP_SOURCE, strlen(PHUB_BOOTSTRAP_SOURCE),
                     "<phub-bootstrap>", JS_EVAL_TYPE_GLOBAL);
    if (JS_IsException(result)) {
        char code[64];
        char message[PHUB_MAX_ERROR_MESSAGE + 1];
        phub_js_take_exception(instance, code, sizeof(code), message, sizeof(message));
        PHUB_LOGE("bootstrap failed: %s (%s)", message, code);
        return false;
    }
    JS_FreeValue(ctx, result);
    return true;
}

/* ------------------------------------------------------------------------- */
/* Instance lifecycle, module load, dispatch and pump                        */
/* ------------------------------------------------------------------------- */

static int phub_interrupt_handler(JSRuntime *rt, void *opaque)
{
    PhubInstance *instance = (PhubInstance *)opaque;
    int64_t deadline;
    (void)rt;
    if (instance == NULL)
        return 0;
    if (__atomic_load_n(&instance->interrupt_requested, __ATOMIC_ACQUIRE))
        return 1;
    deadline = __atomic_load_n(&instance->deadline_ms, __ATOMIC_ACQUIRE);
    if (deadline > 0 && phub_now_ms() > deadline) {
        __atomic_store_n(&instance->deadline_hit, 1, __ATOMIC_RELEASE);
        return 1;
    }
    return 0;
}

static void phub_pending_clear(PhubInstance *instance)
{
    int i;
    JSContext *ctx = instance->ctx;
    for (i = 0; i < PHUB_MAX_PENDING_INVOKES; i++) {
        if (!instance->pending[i].active)
            continue;
        JS_FreeValue(ctx, instance->pending[i].promise);
        JS_FreeValue(ctx, instance->pending[i].request_id);
        JS_FreeValue(ctx, instance->pending[i].session_id);
        instance->pending[i].active = false;
        instance->pending[i].promise = JS_UNDEFINED;
        instance->pending[i].request_id = JS_UNDEFINED;
        instance->pending[i].session_id = JS_UNDEFINED;
    }
    instance->pending_count = 0;
}

static PhubInstance *phub_instance_new(const char *instance_name, int heap_bytes,
                                       int stack_bytes, int exec_slice_ms, bool restricted)
{
    PhubInstance *instance;
    JSRuntime *rt;
    JSContext *ctx;

    if (!phub_is_valid_instance_name(instance_name))
        return NULL;
    if (heap_bytes <= 0 || heap_bytes > PHUB_DEFAULT_HEAP_BYTES)
        heap_bytes = PHUB_DEFAULT_HEAP_BYTES;
    if (stack_bytes < 64 * 1024 || stack_bytes > PHUB_DEFAULT_STACK_BYTES)
        stack_bytes = PHUB_DEFAULT_STACK_BYTES;
    if (exec_slice_ms < 10 || exec_slice_ms > 1000)
        exec_slice_ms = PHUB_DEFAULT_EXEC_SLICE_MS;

    instance = (PhubInstance *)calloc(1, sizeof(*instance));
    if (instance == NULL)
        return NULL;
    instance->magic = PHUB_INSTANCE_MAGIC;
    snprintf(instance->instance_name, sizeof(instance->instance_name), "%s", instance_name);
    instance->heap_bytes = heap_bytes;
    instance->stack_bytes = stack_bytes;
    instance->exec_slice_ms = exec_slice_ms;
    instance->restricted = restricted;
    instance->promise_resolve = JS_UNDEFINED;
    instance->service_exports = JS_UNDEFINED;
    instance->budget_window_ms = phub_now_ms();
    instance->refs = 1; /* owner reference, released by phub_instance_destroy */
    pthread_mutex_init(&instance->lock, NULL);

    rt = JS_NewRuntime();
    if (rt == NULL) {
        phub_instance_destroy(instance);
        return NULL;
    }
    instance->rt = rt;
    JS_SetMemoryLimit(rt, (size_t)heap_bytes);
    JS_SetMaxStackSize(rt, (size_t)stack_bytes);
    JS_SetRuntimeOpaque(rt, instance);
    JS_SetInterruptHandler(rt, phub_interrupt_handler, instance);

    ctx = JS_NewContext(rt);
    if (ctx == NULL) {
        phub_instance_destroy(instance);
        return NULL;
    }
    instance->ctx = ctx;

    if (!phub_install_bootstrap(instance)) {
        phub_instance_destroy(instance);
        return NULL;
    }
    if (!phub_registry_add(instance)) {
        phub_instance_destroy(instance);
        return NULL;
    }
    return instance;
}

/*
 * Final teardown, called by the last phub_instance_release. No JNI entry point
 * can still hold a reference at this point, and `destroyed` already refuses new
 * work. The lock is taken before the runtime/mutex are torn down so a late
 * interrupt or Binder callback cannot observe a half-freed instance.
 */
static void phub_instance_teardown(PhubInstance *instance)
{
    if (instance == NULL)
        return;
    if (instance->magic != PHUB_INSTANCE_MAGIC)
        return;
    phub_registry_remove(instance);
    pthread_mutex_lock(&instance->lock);
    instance->destroyed = true;
    instance->closed = true;
    if (instance->ctx != NULL) {
        phub_pending_clear(instance);
        JS_FreeValue(instance->ctx, instance->promise_resolve);
        JS_FreeValue(instance->ctx, instance->service_exports);
        instance->promise_resolve = JS_UNDEFINED;
        instance->service_exports = JS_UNDEFINED;
    }
    phub_outbound_clear(instance);
    if (instance->ctx != NULL)
        JS_FreeContext(instance->ctx);
    if (instance->rt != NULL)
        JS_FreeRuntime(instance->rt);
    instance->ctx = NULL;
    instance->rt = NULL;
    instance->magic = 0;
    pthread_mutex_unlock(&instance->lock);
    pthread_mutex_destroy(&instance->lock);
    free(instance);
}

/* Reads exactly `length` bytes from a ParcelFileDescriptor fd. */
static bool phub_read_fd_all(int fd, uint8_t *buffer, size_t length)
{
    size_t offset = 0;
    if (fd < 0 || buffer == NULL || length == 0 || length > PHUB_MAX_CODE_BYTES)
        return false;
    /* ParcelFileDescriptor.createPipe() supplies a non-seekable stream. */
    if (lseek(fd, 0, SEEK_SET) < 0 && errno != ESPIPE)
        return false;
    while (offset < length) {
        ssize_t got = read(fd, buffer + offset, length - offset);
        if (got < 0 && errno == EINTR)
            continue;
        if (got <= 0)
            return false;
        offset += (size_t)got;
    }
    return true;
}

/* Runs pending jobs until the queue is empty or the deadline passes. */
static bool phub_run_jobs(PhubInstance *instance, int64_t deadline_ms, char *code,
                          size_t code_size, char *message, size_t message_size)
{
    JSContext *job_ctx = NULL;
    __atomic_store_n(&instance->deadline_ms, deadline_ms, __ATOMIC_RELEASE);
    __atomic_store_n(&instance->deadline_hit, 0, __ATOMIC_RELEASE);
    for (;;) {
        int result;
        if (phub_now_ms() > deadline_ms) {
            snprintf(code, code_size, "timeout");
            snprintf(message, message_size, "JavaScript job queue exceeded its deadline");
            return false;
        }
        result = JS_ExecutePendingJob(instance->rt, &job_ctx);
        if (result == 0)
            return true;
        if (result < 0) {
            phub_js_take_exception(instance, code, code_size, message, message_size);
            return false;
        }
    }
}

static bool phub_invoke_global(PhubInstance *instance, const char *name, int argc,
                               JSValue *argv, JSValue *out)
{
    JSContext *ctx = instance->ctx;
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue function;
    JSValue result;

    if (JS_IsException(global)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return false;
    }
    function = JS_GetPropertyStr(ctx, global, name);
    JS_FreeValue(ctx, global);
    if (!JS_IsFunction(ctx, function)) {
        JS_FreeValue(ctx, function);
        return false;
    }
    result = JS_Call(ctx, function, JS_UNDEFINED, argc, argv);
    JS_FreeValue(ctx, function);
    if (JS_IsException(result)) {
        JS_FreeValue(ctx, result);
        return false;
    }
    *out = result;
    return true;
}

static bool phub_is_thenable(JSContext *ctx, JSValue value)
{
    JSValue then;
    bool result;
    if (!JS_IsObject(value))
        return false;
    then = JS_GetPropertyStr(ctx, value, "then");
    result = JS_IsFunction(ctx, then);
    JS_FreeValue(ctx, then);
    return result;
}

static PhubPendingInvoke *phub_pending_slot(PhubInstance *instance)
{
    int i;
    for (i = 0; i < PHUB_MAX_PENDING_INVOKES; i++) {
        if (!instance->pending[i].active) {
            instance->pending[i].active = true;
            instance->pending[i].created_ms = phub_now_ms();
            return &instance->pending[i];
        }
    }
    return NULL;
}

/* Queues a completed response as {"port":"response","response":{...}}. */
static void phub_queue_response(PhubInstance *instance, char *response_json)
{
    PhubBuf buf;
    if (response_json == NULL)
        return;
    phub_buf_init(&buf);
    if (phub_buf_puts(&buf, "{\"port\":\"response\",\"response\":") &&
        phub_buf_puts(&buf, response_json) && phub_buf_putc(&buf, '}')) {
        phub_outbound_push(instance, buf.data, buf.len);
    }
    phub_buf_free(&buf);
    free(response_json);
}

/* Settles promises that completed since the last pump. Returns pending count. */
static int phub_settle_pending(PhubInstance *instance)
{
    JSContext *ctx = instance->ctx;
    int i;
    int still_pending = 0;

    for (i = 0; i < PHUB_MAX_PENDING_INVOKES; i++) {
        PhubPendingInvoke *entry = &instance->pending[i];
        JSPromiseStateEnum state;
        if (!entry->active)
            continue;
        state = JS_PromiseState(ctx, entry->promise);
        if (state == JS_PROMISE_FULFILLED) {
            JSValue value = JS_PromiseResult(ctx, entry->promise);
            phub_queue_response(instance, phub_success_response(
                instance, entry->request_id, entry->session_id, value,
                PHUB_MAX_MESSAGE_BYTES - 64));
            JS_FreeValue(ctx, entry->promise);
            JS_FreeValue(ctx, entry->request_id);
            JS_FreeValue(ctx, entry->session_id);
            entry->active = false;
            instance->pending_count -= 1;
        } else if (state == JS_PROMISE_REJECTED) {
            char code[64];
            char message[PHUB_MAX_ERROR_MESSAGE + 1];
            int retryable = 0;
            JSValue reason = JS_PromiseResult(ctx, entry->promise);
            char *request_text = phub_js_uuid_text(ctx, entry->request_id);
            char *session_text = phub_js_uuid_text(ctx, entry->session_id);
            phub_js_describe_value(ctx, reason, code, sizeof(code), message,
                                   sizeof(message), &retryable);
            JS_FreeValue(ctx, reason);
            phub_queue_response(instance, phub_error_response(
                request_text, session_text, code, message, retryable));
            free(request_text);
            free(session_text);
            JS_FreeValue(ctx, entry->promise);
            JS_FreeValue(ctx, entry->request_id);
            JS_FreeValue(ctx, entry->session_id);
            entry->active = false;
            instance->pending_count -= 1;
        } else {
            if (phub_now_ms() - entry->created_ms > instance->exec_slice_ms * 300) {
                char *request_text = phub_js_uuid_text(ctx, entry->request_id);
                char *session_text = phub_js_uuid_text(ctx, entry->session_id);
                phub_queue_response(instance, phub_error_response(
                    request_text, session_text, "timeout",
                    "service method did not settle in time", 1));
                free(request_text);
                free(session_text);
                JS_FreeValue(ctx, entry->promise);
                JS_FreeValue(ctx, entry->request_id);
                JS_FreeValue(ctx, entry->session_id);
                entry->active = false;
                instance->pending_count -= 1;
            } else {
                still_pending += 1;
            }
        }
    }
    return still_pending;
}

/* Runs due service timers (bounded) through the bootstrap helper. */
static void phub_run_timers(PhubInstance *instance)
{
    JSContext *ctx = instance->ctx;
    JSValue argument = JS_NewFloat64(ctx, (double)phub_now_ms());
    JSValue result = JS_UNDEFINED;
    if (phub_invoke_global(instance, "__phubRunTimers", 1, &argument, &result)) {
        JS_FreeValue(ctx, result);
    } else {
        JS_FreeValue(ctx, JS_GetException(ctx));
    }
    JS_FreeValue(ctx, argument);
}

/*
 * Remaining per-second execution budget. The spec allows 500 ms of JS per
 * second; exceeding it terminates the worker rather than silently starving.
 */
static int64_t phub_budget_deadline(PhubInstance *instance, int64_t requested_ms)
{
    int64_t now = phub_now_ms();
    int64_t remaining;

    if (now - instance->budget_window_ms >= 1000) {
        instance->budget_window_ms = now;
        instance->budget_used_ms = 0;
    }
    remaining = PHUB_EXEC_BUDGET_PER_SECOND_MS - instance->budget_used_ms;
    if (remaining < 1)
        remaining = 1;
    if (requested_ms > remaining)
        requested_ms = remaining;
    return now + requested_ms;
}

static void phub_note_budget(PhubInstance *instance, int64_t started_ms)
{
    instance->budget_used_ms += phub_now_ms() - started_ms;
}

/* ------------------------------------------------------------------------- */
/* JNI entry points                                                          */
/* ------------------------------------------------------------------------- */

JNIEXPORT jstring JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeVersion(JNIEnv *env, jclass clazz)
{
    (void)clazz;
    return phub_utf8_to_jstring(env, "quickjs-2026-06-04/phub-service-js-v1", 0);
}

JNIEXPORT jlong JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeCreate(JNIEnv *env, jclass clazz,
                                                    jstring instance_name, jint heap_bytes,
                                                    jint stack_bytes, jint exec_slice_ms, jboolean restricted)
{
    char *name;
    PhubInstance *instance;
    (void)clazz;

    name = phub_jstring_to_utf8(env, instance_name, NULL);
    if (name == NULL)
        return 0;
    instance = phub_instance_new(name, (int)heap_bytes, (int)stack_bytes, (int)exec_slice_ms, restricted == JNI_TRUE);
    free(name);
    if (instance == NULL)
        return 0;
    return (jlong)(intptr_t)instance;
}

JNIEXPORT jstring JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeLoad(JNIEnv *env, jclass clazz, jlong handle,
                                                  jint fd, jint length, jstring sha256_hex)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    JSContext *ctx;
    uint8_t *code_bytes = NULL;
    char *expected = NULL;
    char actual[65];
    char *response = NULL;
    JSValue module;
    JSValue start_arg;
    JSValue start_result = JS_UNDEFINED;
    char error_code[64];
    char error_message[PHUB_MAX_ERROR_MESSAGE + 1];
    int64_t deadline;
    jstring result = NULL;
    (void)clazz;

    if (instance == NULL)
        return phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"runtime_failed\","
                                    "\"message\":\"unknown worker handle\"}}", 0);
    if (length <= 0 || (size_t)length > PHUB_MAX_CODE_BYTES) {
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"installation_invalid\","
                                      "\"message\":\"service code exceeds the 2 MiB limit\"}}", 0);
        goto done;
    }
    expected = phub_jstring_to_utf8(env, sha256_hex, NULL);
    if (expected == NULL || strlen(expected) != 64) {
        free(expected);
        expected = NULL;
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"installation_invalid\","
                                      "\"message\":\"missing service code digest\"}}", 0);
        goto done;
    }

    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    if (instance->destroyed) {
        pthread_mutex_unlock(&instance->lock);
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"runtime_failed\","
                                      "\"message\":\"worker is destroyed\"}}", 0);
        goto done;
    }
    if (!JS_IsUndefined(instance->service_exports) || instance->service_started) {
        pthread_mutex_unlock(&instance->lock);
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"runtime_failed\","
                                      "\"message\":\"service is already loaded\"}}", 0);
        goto done;
    }
    code_bytes = (uint8_t *)calloc((size_t)length + 1, 1);
    if (code_bytes == NULL) {
        pthread_mutex_unlock(&instance->lock);
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"resource_exhausted\","
                                      "\"message\":\"out of memory reading service code\"}}", 0);
        goto done;
    }
    if (!phub_read_fd_all((int)fd, code_bytes, (size_t)length)) {
        pthread_mutex_unlock(&instance->lock);
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"installation_invalid\","
                                      "\"message\":\"could not read the full service code\"}}", 0);
        goto done;
    }
    phub_sha256_hex(code_bytes, (size_t)length, actual);
    if (!phub_constant_time_equals(expected, actual, 64)) {
        pthread_mutex_unlock(&instance->lock);
        result = phub_utf8_to_jstring(env, "{\"ok\":false,\"error\":{\"code\":\"installation_invalid\","
                                      "\"message\":\"service code digest mismatch\"}}", 0);
        goto done;
    }
    free(expected);
    expected = NULL;

    ctx = instance->ctx;
    deadline = phub_budget_deadline(instance, 10000);
    /* Binder and the pump use different threads. The lock serializes access,
     * and JS_UpdateStackTop above resets QuickJS's per-thread stack limit.
     * Module evaluation returns a Promise, not the namespace with createService. */
    __atomic_store_n(&instance->deadline_ms, deadline, __ATOMIC_RELEASE);
    module = JS_Eval(ctx, (const char *)code_bytes, (size_t)length, "<service.js>",
                     JS_EVAL_TYPE_MODULE | JS_EVAL_FLAG_COMPILE_ONLY);
    if (!JS_IsException(module)) {
        JSModuleDef *definition = JS_VALUE_GET_PTR(module);
        JSValue evaluation = JS_EvalFunction(ctx, module); /* consumes module */
        if (JS_IsException(evaluation)) {
            module = JS_EXCEPTION;
        } else {
            if (!phub_run_jobs(instance, deadline, error_code, sizeof(error_code),
                               error_message, sizeof(error_message))) {
                JS_FreeValue(ctx, evaluation);
                free(code_bytes);
                code_bytes = NULL;
                pthread_mutex_unlock(&instance->lock);
                response = phub_load_error_response(error_code, error_message);
                result = phub_utf8_to_jstring(env, response, response ? strlen(response) : 0);
                free(response);
                goto done;
            }
            JSPromiseStateEnum state = JS_PromiseState(ctx, evaluation);
            if (state == JS_PROMISE_REJECTED) {
                module = JS_Throw(ctx, JS_PromiseResult(ctx, evaluation));
            } else if (state == JS_PROMISE_PENDING) {
                module = JS_ThrowTypeError(ctx, "asynchronous module initialization is unsupported");
            } else {
                module = JS_GetModuleNamespace(ctx, definition);
            }
            JS_FreeValue(ctx, evaluation);
        }
    }
    free(code_bytes);
    code_bytes = NULL;
    if (JS_IsException(module)) {
        phub_js_take_exception(instance, error_code, sizeof(error_code), error_message,
                              sizeof(error_message));
        pthread_mutex_unlock(&instance->lock);
        response = phub_load_error_response(error_code, error_message);
        result = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
        free(response);
        goto done;
    }

    start_arg = module;
    if (!phub_invoke_global(instance, "__phubStart", 1, &start_arg, &start_result)) {
        phub_js_take_exception(instance, error_code, sizeof(error_code), error_message,
                              sizeof(error_message));
        JS_FreeValue(ctx, module);
        pthread_mutex_unlock(&instance->lock);
        response = phub_load_error_response(error_code, error_message);
        result = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
        free(response);
        goto done;
    }
    JS_FreeValue(ctx, module);

    if (phub_is_thenable(ctx, start_result)) {
        if (!phub_run_jobs(instance, deadline, error_code, sizeof(error_code), error_message,
                           sizeof(error_message))) {
            JS_FreeValue(ctx, start_result);
            pthread_mutex_unlock(&instance->lock);
            response = phub_load_error_response(error_code, error_message);
            result = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
            free(response);
            goto done;
        }
        {
            JSPromiseStateEnum state = JS_PromiseState(ctx, start_result);
            if (instance->restricted && state != JS_PROMISE_FULFILLED && state != JS_PROMISE_REJECTED) {
                JS_FreeValue(ctx, start_result);
                pthread_mutex_unlock(&instance->lock);
                response = phub_load_error_response("runtime_failed", "onStart did not settle");
                result = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
                free(response);
                goto done;
            }
            if (state == JS_PROMISE_REJECTED) {
                JSValue reason = JS_PromiseResult(ctx, start_result);
                int retryable = 0;
                phub_js_describe_value(ctx, reason, error_code, sizeof(error_code),
                                       error_message, sizeof(error_message), &retryable);
                JS_FreeValue(ctx, reason);
                JS_FreeValue(ctx, start_result);
                pthread_mutex_unlock(&instance->lock);
                response = phub_load_error_response(error_code, error_message);
                result = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
                free(response);
                goto done;
            }
        }
    }
    JS_FreeValue(ctx, start_result);
    instance->service_started = true;
    pthread_mutex_unlock(&instance->lock);

    result = phub_utf8_to_jstring(env, "{\"ok\":true}", 11);

done:
    free(code_bytes);
    free(expected);
    phub_instance_release(instance);
    return result;
}



JNIEXPORT jstring JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeDispatch(JNIEnv *env, jclass clazz, jlong handle,
                                                      jstring request_json)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    JSContext *ctx;
    char *text = NULL;
    size_t text_len = 0;
    JSValue request = JS_UNDEFINED;
    JSValue request_id = JS_UNDEFINED;
    JSValue session_id = JS_UNDEFINED;
    JSValue method_value = JS_UNDEFINED;
    JSValue params = JS_UNDEFINED;
    JSValue deadline_value = JS_UNDEFINED;
    char *request_id_text = NULL;
    char *session_id_text = NULL;
    char *method = NULL;
    int64_t deadline_ms = 10000;
    int64_t slice_deadline = 0;
    int64_t started = 0;
    JSValue arguments[5];
    JSValue result = JS_UNDEFINED;
    char *response = NULL;
    char error_code[64];
    char error_message[PHUB_MAX_ERROR_MESSAGE + 1];
    char previous_session[64];
    char previous_request[128];
    jstring out = NULL;
    (void)clazz;

    if (instance == NULL)
        return phub_utf8_to_jstring(env, "{\"requestId\":\"00000000-0000-0000-0000-000000000000\","
                                    "\"sessionId\":\"00000000-0000-0000-0000-000000000000\","
                                    "\"ok\":false,\"error\":{\"code\":\"runtime_failed\","
                                    "\"message\":\"unknown worker handle\",\"retryable\":false}}", 0);

    text = phub_jstring_to_utf8(env, request_json, &text_len);
    if (text == NULL || text_len == 0 || text_len > PHUB_MAX_MESSAGE_BYTES) {
        out = phub_utf8_to_jstring(env, "{\"requestId\":\"00000000-0000-0000-0000-000000000000\","
                                   "\"sessionId\":\"00000000-0000-0000-0000-000000000000\","
                                   "\"ok\":false,\"error\":{\"code\":\"invalid_params\","
                                   "\"message\":\"request exceeds 65536 bytes\",\"retryable\":false}}", 0);
        goto done;
    }

    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    ctx = instance->ctx;
    if (instance->destroyed || instance->closed || !instance->service_started) {
        pthread_mutex_unlock(&instance->lock);
        out = phub_utf8_to_jstring(env, "{\"requestId\":\"00000000-0000-0000-0000-000000000000\","
                                   "\"sessionId\":\"00000000-0000-0000-0000-000000000000\","
                                   "\"ok\":false,\"error\":{\"code\":\"service_unavailable\","
                                   "\"message\":\"service is not loaded\",\"retryable\":true}}", 0);
        goto done;
    }

    request = JS_ParseJSON(ctx, text, text_len, "<request>");
    free(text);
    text = NULL;
    if (JS_IsException(request)) {
        phub_js_take_exception(instance, error_code, sizeof(error_code), error_message,
                              sizeof(error_message));
        pthread_mutex_unlock(&instance->lock);
        response = phub_error_response(NULL, NULL, "invalid_params", error_message, 0);
        out = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
        free(response);
        goto done;
    }

    request_id = JS_GetPropertyStr(ctx, request, "requestId");
    session_id = JS_GetPropertyStr(ctx, request, "sessionId");
    method_value = JS_GetPropertyStr(ctx, request, "method");
    params = JS_GetPropertyStr(ctx, request, "params");
    deadline_value = JS_GetPropertyStr(ctx, request, "deadlineMs");

    request_id_text = JS_IsString(request_id)
        ? phub_js_value_to_utf8(ctx, request_id, NULL) : NULL;
    session_id_text = JS_IsString(session_id)
        ? phub_js_value_to_utf8(ctx, session_id, NULL) : NULL;
    method = JS_IsString(method_value) ? phub_js_value_to_utf8(ctx, method_value, NULL) : NULL;

    /*
     * The wire carries the *remaining* RPC duration (the host subtracts its
     * monotonic deadline before dispatch). Convert it to an absolute JS deadline
     * here, clamped to the per-slice and per-second budgets.
     */
    if (JS_IsNumber(deadline_value)) {
        double raw = 0;
        if (JS_ToFloat64(ctx, &raw, deadline_value) == 0 && raw > 0)
            deadline_ms = (int64_t)raw;
    } else {
        JSValue timeout_value = JS_GetPropertyStr(ctx, request, "timeoutMs");
        if (JS_IsNumber(timeout_value)) {
            double raw = 0;
            if (JS_ToFloat64(ctx, &raw, timeout_value) == 0 && raw > 0)
                deadline_ms = (int64_t)raw;
        }
        JS_FreeValue(ctx, timeout_value);
    }
    if (deadline_ms < 1)
        deadline_ms = 1;
    if (deadline_ms > 30000)
        deadline_ms = 30000;

    if (method == NULL || strlen(method) == 0 || strlen(method) > PHUB_MAX_METHOD_NAME) {
        response = phub_error_response(request_id_text, session_id_text, "invalid_params",
                                       "method is required", 0);
        goto cleanup_values;
    }

    arguments[0] = JS_NewString(ctx, method);
    arguments[1] = JS_IsUndefined(params) ? JS_NULL : JS_DupValue(ctx, params);
    arguments[2] = JS_IsString(request_id) ? JS_DupValue(ctx, request_id) : JS_NULL;
    arguments[3] = JS_IsString(session_id) ? JS_DupValue(ctx, session_id) : JS_NULL;
    arguments[4] = JS_NewFloat64(ctx, (double)deadline_ms);

    /* The bootstrap captures these ids per async scope; the native stamp is only
     * a fallback for commands that omit them (bootstrap/onStart work). */
    snprintf(previous_session, sizeof(previous_session), "%s", instance->current_session_id);
    snprintf(previous_request, sizeof(previous_request), "%s", instance->current_request_id);
    snprintf(instance->current_session_id, sizeof(instance->current_session_id), "%s",
             session_id_text != NULL ? session_id_text : "");
    snprintf(instance->current_request_id, sizeof(instance->current_request_id), "%s",
             request_id_text != NULL ? request_id_text : "");

    started = phub_now_ms();
    slice_deadline = phub_budget_deadline(instance, deadline_ms);
    __atomic_store_n(&instance->deadline_hit, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&instance->deadline_ms, slice_deadline, __ATOMIC_RELEASE);

    if (!phub_invoke_global(instance, "__phubInvoke", 5, arguments, &result)) {
        phub_js_take_exception(instance, error_code, sizeof(error_code), error_message,
                              sizeof(error_message));
        response = phub_error_response(request_id_text, session_id_text, error_code,
                                       error_message, 0);
    } else if (phub_is_thenable(ctx, result)) {
        PhubPendingInvoke *slot = phub_pending_slot(instance);
        if (slot == NULL) {
            JS_FreeValue(ctx, result);
            response = phub_error_response(request_id_text, session_id_text, "resource_exhausted",
                                           "too many pending invokes", 1);
        } else {
            PhubBuf pending_buf;
            slot->promise = result;
            slot->request_id = JS_IsString(request_id) ? JS_DupValue(ctx, request_id) : JS_NULL;
            slot->session_id = JS_IsString(session_id) ? JS_DupValue(ctx, session_id) : JS_NULL;
            instance->pending_count += 1;
            phub_buf_init(&pending_buf);
            if (phub_buf_puts(&pending_buf, "{\"requestId\":") &&
                phub_buf_json_string(&pending_buf,
                                     request_id_text != NULL ? request_id_text : phub_zero_uuid()) &&
                phub_buf_puts(&pending_buf, ",\"sessionId\":") &&
                phub_buf_json_string(&pending_buf,
                                     session_id_text != NULL ? session_id_text : phub_zero_uuid()) &&
                phub_buf_puts(&pending_buf, ",\"ok\":true,\"pending\":true}")) {
                response = pending_buf.data;
            } else {
                phub_buf_free(&pending_buf);
            }
        }
    } else {
        response = phub_success_response(
            instance,
            JS_IsString(request_id) ? request_id : JS_NULL,
            JS_IsString(session_id) ? session_id : JS_NULL,
            result, PHUB_MAX_MESSAGE_BYTES);
    }

    __atomic_store_n(&instance->deadline_ms, 0, __ATOMIC_RELEASE);
    phub_note_budget(instance, started);
    {
        int i;
        for (i = 0; i < 5; i++)
            JS_FreeValue(ctx, arguments[i]);
    }
    snprintf(instance->current_session_id, sizeof(instance->current_session_id), "%s",
             previous_session);
    snprintf(instance->current_request_id, sizeof(instance->current_request_id), "%s",
             previous_request);
cleanup_values:
    /* QuickJS references and the context allocator are shared with nativePump.
     * Release every JS value before letting that thread settle a Promise. */
    JS_FreeValue(ctx, params);
    JS_FreeValue(ctx, deadline_value);
    JS_FreeValue(ctx, method_value);
    JS_FreeValue(ctx, session_id);
    JS_FreeValue(ctx, request_id);
    JS_FreeValue(ctx, request);
    pthread_mutex_unlock(&instance->lock);

    if (response == NULL)
        response = phub_error_response(request_id_text, session_id_text, "runtime_failed",
                                       "dispatch failed", 0);
    out = phub_utf8_to_jstring(env, response, response != NULL ? strlen(response) : 0);
    free(response);

    free(request_id_text);
    free(session_id_text);
    free(method);
done:
    free(text);
    phub_instance_release(instance);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativePump(JNIEnv *env, jclass clazz, jlong handle,
                                                  jint timeout_ms)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    PhubBuf out;
    int64_t deadline;
    int64_t started;
    int i;
    size_t used = 0;
    jstring result;
    (void)clazz;

    if (instance == NULL)
        return phub_utf8_to_jstring(env, "[]", 2);
    if (timeout_ms < 0)
        timeout_ms = 0;
    if (timeout_ms > PHUB_MAX_PUMP_TIMEOUT_MS)
        timeout_ms = PHUB_MAX_PUMP_TIMEOUT_MS;

    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    if (instance->destroyed) {
        pthread_mutex_unlock(&instance->lock);
        phub_instance_release(instance);
        return phub_utf8_to_jstring(env, "[]", 2);
    }
    started = phub_now_ms();
    deadline = phub_budget_deadline(instance, timeout_ms > 10 ? timeout_ms : 10);

    phub_run_timers(instance);
    {
        char ignore_code[64];
        char ignore_message[PHUB_MAX_ERROR_MESSAGE + 1];
        (void)phub_run_jobs(instance, deadline, ignore_code, sizeof(ignore_code),
                            ignore_message, sizeof(ignore_message));
    }
    phub_settle_pending(instance);
    phub_note_budget(instance, started);

    phub_buf_init(&out);
    phub_buf_putc(&out, '[');
    for (i = 0; i < instance->outbound_count; i++) {
        const char *entry = instance->outbound[i];
        size_t length = strlen(entry);
        if (used + length + 2 > PHUB_MAX_OUTBOUND_BYTES) {
            if (out.len > 1)
                phub_buf_putc(&out, ',');
            phub_buf_puts(&out, "{\"port\":\"overflow\",\"message\":"
                                "\"outbound queue exceeded its byte limit\"}");
            break;
        }
        if (i > 0)
            phub_buf_putc(&out, ',');
        if (!phub_buf_putn(&out, entry, length))
            break;
        used += length + 1;
    }
    phub_buf_putc(&out, ']');
    phub_outbound_clear(instance);
    pthread_mutex_unlock(&instance->lock);

    result = phub_utf8_to_jstring(env, out.data != NULL ? out.data : "[]",
                                  out.data != NULL ? out.len : 2);
    phub_buf_free(&out);
    phub_instance_release(instance);
    return result;
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeHostResolve(JNIEnv *env, jclass clazz, jlong handle,
                                                         jstring payload_json)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    char *text;
    size_t length = 0;
    JSContext *ctx;
    JSValue argument;
    JSValue result = JS_UNDEFINED;
    (void)clazz;
    if (instance == NULL || payload_json == NULL)
        return;
    text = phub_jstring_to_utf8(env, payload_json, &length);
    if (text == NULL) {
        phub_instance_release(instance);
        return;
    }
    if (length == 0 || length > PHUB_MAX_MESSAGE_BYTES) {
        free(text);
        phub_instance_release(instance);
        return;
    }
    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    ctx = instance->ctx;
    if (instance->destroyed) {
        pthread_mutex_unlock(&instance->lock);
        free(text);
        phub_instance_release(instance);
        return;
    }
    argument = JS_NewStringLen(ctx, text, length);
    free(text);
    if (JS_IsException(argument)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        pthread_mutex_unlock(&instance->lock);
        phub_instance_release(instance);
        return;
    }
    if (phub_invoke_global(instance, "__phubHostResolve", 1, &argument, &result)) {
        JS_FreeValue(ctx, result);
    } else {
        JS_FreeValue(ctx, JS_GetException(ctx));
    }
    JS_FreeValue(ctx, argument);
    pthread_mutex_unlock(&instance->lock);
    phub_instance_release(instance);
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeHostEvent(JNIEnv *env, jclass clazz, jlong handle,
                                                       jstring payload_json)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    char *text;
    size_t length = 0;
    JSContext *ctx;
    JSValue argument;
    JSValue result = JS_UNDEFINED;
    (void)clazz;
    if (instance == NULL || payload_json == NULL)
        return;
    text = phub_jstring_to_utf8(env, payload_json, &length);
    if (text == NULL) {
        phub_instance_release(instance);
        return;
    }
    if (length == 0 || length > PHUB_MAX_MESSAGE_BYTES) {
        free(text);
        phub_instance_release(instance);
        return;
    }
    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    ctx = instance->ctx;
    if (instance->destroyed) {
        pthread_mutex_unlock(&instance->lock);
        free(text);
        phub_instance_release(instance);
        return;
    }
    argument = JS_NewStringLen(ctx, text, length);
    free(text);
    if (JS_IsException(argument)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        pthread_mutex_unlock(&instance->lock);
        phub_instance_release(instance);
        return;
    }
    if (phub_invoke_global(instance, "__phubHostEvent", 1, &argument, &result)) {
        JS_FreeValue(ctx, result);
    } else {
        JS_FreeValue(ctx, JS_GetException(ctx));
    }
    JS_FreeValue(ctx, argument);
    pthread_mutex_unlock(&instance->lock);
    phub_instance_release(instance);
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeSetSession(JNIEnv *env, jclass clazz, jlong handle,
                                                        jstring session_id, jstring request_id)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    char *session;
    char *request;
    (void)clazz;
    if (instance == NULL)
        return;
    session = phub_jstring_to_utf8(env, session_id, NULL);
    request = phub_jstring_to_utf8(env, request_id, NULL);
    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    if (!instance->destroyed) {
        snprintf(instance->current_session_id, sizeof(instance->current_session_id), "%s",
                 session != NULL ? session : "");
        snprintf(instance->current_request_id, sizeof(instance->current_request_id), "%s",
                 request != NULL ? request : "");
    }
    pthread_mutex_unlock(&instance->lock);
    free(session);
    free(request);
    phub_instance_release(instance);
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeInterrupt(JNIEnv *env, jclass clazz, jlong handle)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    (void)env;
    (void)clazz;
    if (instance == NULL)
        return;
    __atomic_store_n(&instance->interrupt_requested, 1, __ATOMIC_RELEASE);
    phub_instance_release(instance);
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeClose(JNIEnv *env, jclass clazz, jlong handle)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    JSContext *ctx;
    JSValue argument = JS_UNDEFINED;
    JSValue result = JS_UNDEFINED;
    (void)env;
    (void)clazz;
    if (instance == NULL)
        return;
    pthread_mutex_lock(&instance->lock);
    JS_UpdateStackTop(instance->rt);
    ctx = instance->ctx;
    if (instance->closed || instance->destroyed) {
        pthread_mutex_unlock(&instance->lock);
        phub_instance_release(instance);
        return;
    }
    instance->closed = true;
    __atomic_store_n(&instance->interrupt_requested, 1, __ATOMIC_RELEASE);
    argument = JS_NewString(ctx, "host_close");
    if (phub_invoke_global(instance, "__phubStop", 1, &argument, &result)) {
        JS_FreeValue(ctx, result);
    } else {
        JS_FreeValue(ctx, JS_GetException(ctx));
    }
    JS_FreeValue(ctx, argument);
    phub_pending_clear(instance);
    pthread_mutex_unlock(&instance->lock);
    phub_instance_release(instance);
}

JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_HostQuickJs_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle)
{
    PhubInstance *instance = phub_instance_acquire(handle);
    (void)env;
    (void)clazz;
    if (instance == NULL)
        return;
    phub_instance_destroy(instance);
    phub_instance_release(instance);
}
