#include "rig.h"
#include <jni.h>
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

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_RigTurn_run(JNIEnv *env, jobject self, jbyteArray req) {
    auto len = env->GetArrayLength(req);
    if (len <= 0 || static_cast<size_t>(len) > RigLimit) return nullptr;
    Host host{env, self, env->GetMethodID(env->GetObjectClass(self), "exchange", "([B)[B")};
    if (!host.exchange) return nullptr;
    std::vector<uint8_t> input(len), output(RigLimit);
    env->GetByteArrayRegion(req, 0, len, reinterpret_cast<jbyte *>(input.data()));
    if (env->ExceptionCheck()) return nullptr;
    auto n = phub_rig_run(input.data(), len, &host, invoke, output.data(), output.size());
    if (env->ExceptionCheck() || n <= 0) return nullptr;
    auto result = env->NewByteArray(n);
    if (result) env->SetByteArrayRegion(result, 0, n, reinterpret_cast<jbyte *>(output.data()));
    return result;
}
