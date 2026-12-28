#include "phub_phaser.h"
#include "egl_target.h"

#include <android/native_window_jni.h>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>

namespace {
constexpr int kMaxEvents = 256;
jmethodID readMethod, emitMethod, audioMethod, failMethod;

void invalid(JNIEnv *env, const char *message) {
  if (env->ExceptionCheck()) return;
  jclass cls = env->FindClass("java/lang/IllegalStateException");
  if (cls) env->ThrowNew(cls, message);
}

jbyteArray utf8(JNIEnv *env, const char *text) {
  if (env->ExceptionCheck()) return nullptr;
  const size_t size = strlen(text);
  jbyteArray bytes = env->NewByteArray(size);
  if (bytes) env->SetByteArrayRegion(bytes, 0, size, reinterpret_cast<const jbyte *>(text));
  return bytes;
}

std::string stringOf(JNIEnv *env, jbyteArray bytes) {
  std::string result(env->GetArrayLength(bytes), '\0');
  env->GetByteArrayRegion(bytes, 0, result.size(), reinterpret_cast<jbyte *>(result.data()));
  if (result.find('\0') != std::string::npos) invalid(env, "Embedded NUL in Phaser message");
  return result;
}

struct Session {
  JNIEnv *env;
  jobject host;
  jint width, height;
  ANativeWindow *window = nullptr;
  PhGame *game = nullptr;
  EglTarget gpu;
  bool cpuOnly = false;

  Session(JNIEnv *env, jobject callbacks, jint width, jint height)
      : env(env), host(env->NewGlobalRef(callbacks)), width(width), height(height) {}

  ~Session() {
    gpu.reset();
    if (window) ANativeWindow_release(window);
    if (game) ph_close(game);
    if (host) env->DeleteGlobalRef(host);
  }

  void fail(const PhError *error) {
    if (env->ExceptionCheck()) return;  // Keep a callback exception intact.
    if (!error || !error->message[0]) return invalid(env, "Phaser runtime failed");
    auto message = utf8(env, error->message);
    if (message) env->CallVoidMethod(host, failMethod, message);
  }
};

// Handle IDs are never recycled. Only the owning worker may access or destroy
// the session. Interrupt holds the registry lock only until its flag is set.
std::mutex registry;
std::unordered_map<jlong, std::unique_ptr<Session>> sessions;
jlong nextHandle = 1;

Session *lookup(JNIEnv *env, jlong id) {
  std::lock_guard guard(registry);
  auto it = sessions.find(id);
  if (it != sessions.end() && it->second->env == env) return it->second.get();
  invalid(env, "Invalid Phaser session or thread");
  return nullptr;
}

uint8_t *readFile(void *user, bool engine, const char *path, size_t *length) {
  auto *s = static_cast<Session *>(user);
  auto env = s->env;
  *length = 0;
  auto name = utf8(env, path);
  if (!name) return nullptr;
  auto bytes = static_cast<jbyteArray>(
      env->CallObjectMethod(s->host, readMethod, static_cast<jboolean>(engine), name));
  env->DeleteLocalRef(name);
  if (env->ExceptionCheck() || !bytes) return nullptr;
  auto size = env->GetArrayLength(bytes);
  auto *buffer = static_cast<uint8_t *>(malloc(size_t(size) + 1));
  if (buffer) {
    env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte *>(buffer));
    buffer[size] = 0;
    *length = size;
  }
  env->DeleteLocalRef(bytes);
  return buffer;
}

void emit(void *user, const char *type, const char *json) {
  auto *s = static_cast<Session *>(user);
  auto env = s->env;
  auto name = utf8(env, type);
  auto payload = utf8(env, json);
  if (payload) env->CallVoidMethod(s->host, emitMethod, name, payload);
  env->DeleteLocalRef(payload);
  env->DeleteLocalRef(name);
}

void audio(void *user, const char *path, double rate) {
  auto *s = static_cast<Session *>(user);
  auto name = utf8(s->env, path);
  if (name) s->env->CallVoidMethod(s->host, audioMethod, name, rate);
  s->env->DeleteLocalRef(name);
}

jint version(JNIEnv *, jobject) { return PH_ABI_VERSION; }

jlong openGame(JNIEnv *env, jobject, jobject callbacks, jint width, jint height, jbyteArray boot) {
  auto s = std::make_unique<Session>(env, callbacks, width, height);
  if (!s->host) return 0;
  auto json = stringOf(env, boot);
  if (env->ExceptionCheck()) return 0;
  PhConfig config{};
  config.abi = PH_ABI_VERSION;
  config.width = width;
  config.height = height;
  config.host_json = json.c_str();
  PhError error{};
  s->game = ph_open(&config, PhHost{s.get(), readFile, emit, audio}, &error);
  if (!s->game || env->ExceptionCheck()) {
    s->fail(&error);
    return 0;
  }
  std::lock_guard guard(registry);
  const jlong id = nextHandle++;
  sessions.emplace(id, std::move(s));
  return id;
}

jboolean setSurface(JNIEnv *env, jobject, jlong id, jobject surface) {
  Session *s = lookup(env, id);
  if (!s) return JNI_FALSE;
  s->gpu.reset();
  if (s->window) ANativeWindow_release(s->window);
  s->window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
  if (s->window && ANativeWindow_setBuffersGeometry(s->window, s->width, s->height,
                                                   WINDOW_FORMAT_RGBA_8888) != 0) {
    ANativeWindow_release(s->window);
    s->window = nullptr;
    invalid(env, "Phaser surface geometry rejected");
    return JNI_FALSE;
  }
  // Once the CPU producer has locked a window, don't mix producer APIs
  // when that same Surface is shown again after losing focus.
  if (s->window && !s->cpuOnly && !s->gpu.attach(s->game, s->window, s->width, s->height)) {
    if (EglTarget::requiresWebGL(s->game)) {
      invalid(env, "Phaser WebGL window attachment failed");
      return JNI_FALSE;
    }
    s->cpuOnly = true;
  }
  return s->gpu.active() ? JNI_TRUE : JNI_FALSE;
}

jlong step(JNIEnv *env, jobject, jlong id, jlong us, jfloatArray events) {
  Session *s = lookup(env, id);
  if (!s || !s->window) return -1;
  const auto size = env->GetArrayLength(events);
  if (size % 4 || size > 4 * kMaxEvents) {
    invalid(env, "Invalid Phaser input batch");
    return 0;
  }
  PhInput input[kMaxEvents];
  if (size) {
    jfloat values[4 * kMaxEvents];
    env->GetFloatArrayRegion(events, 0, size, values);
    if (env->ExceptionCheck()) return 0;
    for (int i = 0; i < size; i += 4) {
      const auto *v = &values[i];
      if (!(v[0] >= PH_DOWN && v[0] <= PH_CANCEL && v[1] >= 0 && v[1] < 32) ||
          !std::isfinite(v[2]) || !std::isfinite(v[3])) {
        invalid(env, "Invalid Phaser pointer");
        return 0;
      }
      input[i / 4] = {int(v[0]), int(v[1]), v[2], v[3]};
    }
  }

  if (s->gpu.active()) {
    uint64_t sequence = 0;
    const PhStatus status = ph_gl_step(s->game, us, input, size / 4, &sequence);
    if (status < 0) s->fail(ph_error(s->game));
    if (status != PH_OK) return 0;
    if (!s->gpu.swap()) {
      // Surface teardown can race this frame. Kotlin drops errors for an
      // obsolete presentation epoch, never report this frame as visible.
      return -1;
    }
    return jlong(sequence);
  }

  ANativeWindow_Buffer dst{};
  if (ANativeWindow_lock(s->window, &dst, nullptr) != 0) return -1;
  if (dst.width != s->width || dst.height != s->height || dst.stride < dst.width ||
      dst.format != WINDOW_FORMAT_RGBA_8888 || !dst.bits || dst.stride > INT32_MAX / 4) {
    ANativeWindow_unlockAndPost(s->window);
    invalid(env, "Unexpected Phaser surface buffer");
    return 0;
  }
  PhFrame frame{};
  frame.pixels = static_cast<uint8_t *>(dst.bits);
  frame.width = dst.width;
  frame.height = dst.height;
  frame.rowBytes = dst.stride * 4;
  frame.capacity = uint64_t(frame.rowBytes) * frame.height;
  frame.format = PH_RGBA;
  const PhStatus status = ph_step(s->game, us, input, size / 4, &frame);
  if (status != PH_OK) memset(dst.bits, 0, frame.capacity);
  const int result = ANativeWindow_unlockAndPost(s->window);
  if (status < 0) s->fail(ph_error(s->game));
  if (result != 0) return -1;
  return status == PH_OK ? jlong(frame.sequence) : 0;
}

void post(JNIEnv *env, jobject, jlong id, jbyteArray type, jbyteArray json) {
  Session *s = lookup(env, id);
  if (!s) return;
  auto name = stringOf(env, type);
  if (env->ExceptionCheck()) return;
  auto payload = stringOf(env, json);
  if (env->ExceptionCheck()) return;
  PhMessage message{name.c_str(), payload.c_str()};
  if (ph_post(s->game, &message) < 0) s->fail(ph_error(s->game));
}

void visible(JNIEnv *env, jobject, jlong id, jboolean value) {
  if (auto *s = lookup(env, id)) ph_visible(s->game, value);
}

void interrupt(JNIEnv *, jobject, jlong id) {
  std::lock_guard guard(registry);
  auto it = sessions.find(id);
  if (it != sessions.end()) ph_interrupt(it->second->game);
}

void closeGame(JNIEnv *env, jobject, jlong id) {
  std::unique_ptr<Session> closing;
  std::lock_guard guard(registry);
  auto it = sessions.find(id);
  if (it == sessions.end()) return;
  if (it->second->env != env) return invalid(env, "Wrong Phaser close thread");
  closing = std::move(it->second);
  sessions.erase(it);
  // The guard is released before destroying the session.
}

#define METHOD(name, sig, fn) {const_cast<char *>(name), const_cast<char *>(sig), reinterpret_cast<void *>(fn)}
const JNINativeMethod methods[] = {
    METHOD("nativeVersion", "()I", version),
    METHOD("nativeOpen", "(Lcom/mydeepdesign/phub/PhaserJni$Callbacks;II[B)J", openGame),
    METHOD("nativePost", "(J[B[B)V", post),
    METHOD("surface", "(JLandroid/view/Surface;)Z", setSurface),
    METHOD("step", "(JJ[F)J", step),
    METHOD("visible", "(JZ)V", visible),
    METHOD("interrupt", "(J)V", interrupt),
    METHOD("close", "(J)V", closeGame),
};
}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
  JNIEnv *env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass cls = env->FindClass("com/mydeepdesign/phub/PhaserJni");
  if (!cls) return JNI_ERR;
  jclass host = env->FindClass("com/mydeepdesign/phub/PhaserJni$Callbacks");
  if (!host) return JNI_ERR;
  readMethod = env->GetMethodID(host, "read", "(Z[B)[B");
  emitMethod = env->GetMethodID(host, "emit", "([B[B)V");
  audioMethod = env->GetMethodID(host, "audio", "([BD)V");
  failMethod = env->GetMethodID(host, "fail", "([B)V");
  if (env->ExceptionCheck() || env->RegisterNatives(cls, methods, sizeof(methods) / sizeof(methods[0])))
    return JNI_ERR;
  return JNI_VERSION_1_6;
}
