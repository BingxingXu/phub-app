#include "rig.h"
#include <jni.h>
#include <cstring>
#include <dlfcn.h>
#include <vector>

struct Host { JNIEnv *env; jobject receiver; jmethodID exchange; };

static ptrdiff_t invoke(void *raw, const uint8_t *buf, size_t len, uint8_t *out, size_t cap) {
    auto &host = *static_cast<Host *>(raw);
    auto env = host.env;
    if (env->ExceptionCheck() || env->PushLocalFrame(4) < 0) return -1;
    ptrdiff_t count = -1;
    auto req = env->NewByteArray(len);
    if (req) {
        env->SetByteArrayRegion(req, 0, len, reinterpret_cast<const jbyte *>(buf));
        auto reply = static_cast<jbyteArray>(env->CallObjectMethod(host.receiver, host.exchange, req));
        if (!env->ExceptionCheck() && reply) {
            auto n = env->GetArrayLength(reply);
            if (n > 0 && static_cast<size_t>(n) <= cap) {
                env->GetByteArrayRegion(reply, 0, n, reinterpret_cast<jbyte *>(out));
                if (!env->ExceptionCheck()) count = n;
            }
        }
    }
    env->PopLocalFrame(nullptr);
    return count;
}

// The Flutter bundle, the JNI adapter and Godot all resolve this same cdylib.
static void *rigLibrary() {
    static void *handle = dlopen("libphub_rig_runtime.so", RTLD_NOW | RTLD_LOCAL);
    return handle;
}

static const void *localModelApi() {
    // Only use a backend already loaded by the authorized host.
    void *lib = dlopen("libphub_llm.so", RTLD_NOW | RTLD_NOLOAD);
    if (!lib) return nullptr;
    auto get = reinterpret_cast<const void *(*)()>(dlsym(lib, "phub_llama_v2"));
    const void *api = get ? get() : nullptr;
    dlclose(lib);
    return api;
}

static jbyteArray dispatch(JNIEnv *env, jobject self, jbyteArray req, bool game) {
    void *runtime = rigLibrary();
    if (!req || !runtime) return nullptr;
    static auto run = reinterpret_cast<decltype(&phub_rig_run)>(dlsym(runtime,"phub_rig_run"));
    static auto play = reinterpret_cast<decltype(&phub_game_run)>(dlsym(runtime,"phub_game_run"));
    if (!run || !play) return nullptr;
    auto len = env->GetArrayLength(req);
    if (len <= 0 || static_cast<size_t>(len) > RigLimit) return nullptr;
    Host host{env, self, env->GetMethodID(env->GetObjectClass(self), "exchange", "([B)[B")};
    if (!host.exchange) return nullptr;
    std::vector<uint8_t> input(len), output(RigLimit);
    env->GetByteArrayRegion(req, 0, len, reinterpret_cast<jbyte *>(input.data()));
    if (env->ExceptionCheck()) return nullptr;
    const void *api = game ? localModelApi() : nullptr;
    auto n = game ? play(input.data(), len, api, &host, invoke, output.data(), output.size())
                  : run(input.data(), len, &host, invoke, output.data(), output.size());
    if (env->ExceptionCheck() || n <= 0) return nullptr;
    auto result = env->NewByteArray(n);
    if (result) env->SetByteArrayRegion(result, 0, n, reinterpret_cast<jbyte *>(output.data()));
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigTurn_run(JNIEnv *env, jobject self, jbyteArray req) {
    return dispatch(env,self,req,false);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigGame_run(JNIEnv *env, jobject self, jbyteArray req) {
    return dispatch(env,self,req,true);
}

// Each call borrows its Java thread and descriptor. No JVM objects escape
// across threads. Framing, cancellation and the server loop live in Rust.
static Host endpoint(JNIEnv *env, jobject self) {
    return {env, self, env->GetMethodID(env->GetObjectClass(self),"exchange","([B)[B")};
}
static std::vector<uint8_t> bytes(JNIEnv *env, jbyteArray array, jsize cap = 65536) {
    if (!array) return {};
    auto len = env->GetArrayLength(array);
    if (len <= 0 || len > cap) return {};
    std::vector<uint8_t> data(len);
    env->GetByteArrayRegion(array,0,len,reinterpret_cast<jbyte *>(data.data()));
    return data;
}
static jbyteArray resultBytes(JNIEnv *env, const uint8_t *data, ptrdiff_t n, ptrdiff_t cap = 65536) {
    if (env->ExceptionCheck() || n<=0 || n>cap) return nullptr;
    auto result = env->NewByteArray(static_cast<jsize>(n));
    if (result) env->SetByteArrayRegion(result,0,static_cast<jsize>(n),reinterpret_cast<const jbyte *>(data));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_serve(JNIEnv *env, jobject self, jint fd, jbyteArray config) {
    using Serve = void(*)(int,const uint8_t*,size_t,const void*,void*,RigExchange);
    if (!rigLibrary()) return;
    static auto serve = reinterpret_cast<Serve>(dlsym(rigLibrary(),"phub_godot_serve"));
    auto data = bytes(env,config);
    auto host = endpoint(env,self);
    if (host.exchange && !env->ExceptionCheck() && serve && !data.empty())
        serve(fd,data.data(),data.size(),localModelApi(),&host,invoke);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_request(JNIEnv *env,jobject self,jint fd,jbyteArray packet) {
    using Request = ptrdiff_t(*)(int,const uint8_t*,size_t,void*,RigExchange,uint8_t*,size_t);
    if (!rigLibrary()) return nullptr;
    static auto request = reinterpret_cast<Request>(dlsym(rigLibrary(),"phub_godot_request"));
    auto data = bytes(env,packet);
    auto host = endpoint(env,self);
    if (!host.exchange || env->ExceptionCheck() || !request || data.empty()) return nullptr;
    std::vector<uint8_t> reply(65536);
    auto n = request(fd,data.data(),data.size(),&host,invoke,reply.data(),reply.size());
    return resultBytes(env,reply.data(),n);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_shutdown(JNIEnv *,jobject,jint fd) {
    if (!rigLibrary()) return;
    static auto stop = reinterpret_cast<void(*)(int)>(dlsym(rigLibrary(),"phub_godot_shutdown"));
    if (stop) stop(fd);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_watch(JNIEnv *env,jobject self,jint fd) {
    using Watch = void(*)(int,void*,void(*)(void*));
    if (!rigLibrary()) return;
    static auto watch = reinterpret_cast<Watch>(dlsym(rigLibrary(),"phub_godot_watch"));
    Host host{env,self,env->GetMethodID(env->GetObjectClass(self),"cancelModel","()V")};
    if (watch && host.exchange) watch(fd,&host,[](void *ctx) {
        auto &h = *static_cast<Host *>(ctx);
        if (!h.env->ExceptionCheck()) h.env->CallVoidMethod(h.receiver,h.exchange);
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_poll(JNIEnv *env,jobject) {
    if (!rigLibrary()) return nullptr;
    static auto poll = reinterpret_cast<decltype(&phub_godot_poll)>(dlsym(rigLibrary(),"phub_godot_poll"));
    if (!poll) return nullptr;
    thread_local uint8_t frame[65536];
    return resultBytes(env,frame,poll(frame,sizeof frame));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mydeepdesign_phub_RigGamePipe_command(JNIEnv *env, jobject, jbyteArray input) {
    if (!rigLibrary()) return JNI_FALSE;
    static auto command = reinterpret_cast<decltype(&phub_godot_command)>(
        dlsym(rigLibrary(), "phub_godot_command"));
    auto data = bytes(env,input);
    return command && !env->ExceptionCheck() && !data.empty() && command(data.data(),data.size()) == 0;
}

// The game provider codec is stateless. It can be called from a Rig model
// callback without dispatching another turn or receiving endpoint credentials.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigGameProvider_transform(JNIEnv *env, jobject, jbyteArray input) {
    if (!rigLibrary()) return nullptr;
    static auto provider = reinterpret_cast<decltype(&phub_provider)>(dlsym(rigLibrary(), "phub_provider"));
    constexpr jsize cap = 4 * 1024 * 1024;
    auto data = bytes(env,input,cap);
    if (!provider || data.empty() || env->ExceptionCheck()) return nullptr;
    std::vector<uint8_t> output(cap);
    const auto n = provider(data.data(),data.size(),output.data(),output.size());
    return resultBytes(env,output.data(),n,cap);
}

// phub_task_call returns owned UTF-8, not modified UTF-8. Keep the JNI boundary
// byte-oriented and always release the Rust string, including on allocation failure.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigTaskNative_call(JNIEnv *env, jobject, jbyteArray input) {
    if (!rigLibrary()) return nullptr;
    static auto run = reinterpret_cast<decltype(&phub_task_call)>(dlsym(rigLibrary(), "phub_task_call"));
    static auto release = reinterpret_cast<decltype(&phub_task_free)>(dlsym(rigLibrary(), "phub_task_free"));
    // A provider response can be 18 MiB, plus base64 and JSON escaping.
    auto data = bytes(env, input, 52 * 1024 * 1024);
    if (!run || !release || data.empty() || env->ExceptionCheck()) return nullptr;
    auto reply = run(data.data(), data.size());
    if (!reply) return nullptr;
    auto result = resultBytes(env, reinterpret_cast<const uint8_t *>(reply),
                              std::strlen(reply), 32 * 1024 * 1024);
    release(reply);
    return result;
}

namespace {
struct OutputProbe { JNIEnv *env; jobject probe; jmethodID active; };
int outputActive(void *opaque) {
    auto &probe = *static_cast<OutputProbe *>(opaque);
    return probe.env->CallBooleanMethod(probe.probe, probe.active) && !probe.env->ExceptionCheck();
}
}

static jint runFileOperation(JNIEnv *env, jbyteArray input, jobject probe, decltype(&phub_video_output) publish) {
    auto data = bytes(env, input, 40 * 1024 * 1024);
    if (!publish || data.empty() || env->ExceptionCheck()) return 0;
    if (!probe) return publish(data.data(), data.size(), nullptr, nullptr);
    auto cls = env->GetObjectClass(probe);
    if (!cls) return 0;
    OutputProbe check{env, probe, env->GetMethodID(cls, "active", "()Z")};
    if (!check.active || env->ExceptionCheck()) return 0;
    return publish(data.data(), data.size(), &check, outputActive);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mydeepdesign_phub_RigTaskNative_videoOutput(JNIEnv *env, jobject, jbyteArray input, jobject probe) {
    if (!rigLibrary()) return 0;
    static auto publish = reinterpret_cast<decltype(&phub_video_output)>(dlsym(rigLibrary(), "phub_video_output"));
    return runFileOperation(env, input, probe, publish);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mydeepdesign_phub_RigTaskNative_verifyModel(JNIEnv *env, jobject, jbyteArray input, jobject probe) {
    if (!rigLibrary()) return 0;
    static auto verify = reinterpret_cast<decltype(&phub_model_verify)>(dlsym(rigLibrary(), "phub_model_verify"));
    return runFileOperation(env, input, probe, verify);
}
