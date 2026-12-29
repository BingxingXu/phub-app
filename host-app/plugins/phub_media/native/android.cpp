#include <jni.h>
#include <new>
#include "clear_key.hpp"

using Movie = phub_media::ClearKeyMovie;
#define API(name) Java_com_mydeepdesign_phub_ClearKeyBridge_##name

// All calls except available() are serialized under the owning session lock.
// The closure checks the host's atomic stop flag on the current Media3 worker.
extern "C" JNIEXPORT jboolean JNICALL API(available)(JNIEnv*, jobject) {
    return av_find_input_format("mov") && av_guess_format("mp4", nullptr, nullptr);
}
extern "C" JNIEXPORT jlong JNICALL API(create)(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new(std::nothrow) Movie());
}
extern "C" JNIEXPORT jboolean JNICALL API(append)(JNIEnv* env, jobject, jlong handle,
                                                    jbyteArray data, jint count) {
    if (!handle || !data || count <= 0 || count > env->GetArrayLength(data)) return false;
    jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return false;
    bool ok = reinterpret_cast<Movie*>(handle)->Append(reinterpret_cast<uint8_t*>(bytes), count);
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    return ok;
}
extern "C" JNIEXPORT jlong JNICALL API(prepare)(JNIEnv* env, jobject, jlong handle,
                                               jbyteArray license, jobject closed) {
    if (!handle || !license || env->GetArrayLength(license) != 64 || !closed) return 0;
    jclass cls = env->GetObjectClass(closed);
    if (!cls) return 0;
    jmethodID get = env->GetMethodID(cls, "get", "()Z");
    if (!get) return 0;
    std::string id(32, 0), key(32, 0);
    env->GetByteArrayRegion(license, 0, 32, reinterpret_cast<jbyte*>(id.data()));
    env->GetByteArrayRegion(license, 32, 32, reinterpret_cast<jbyte*>(key.data()));
    auto* movie = reinterpret_cast<Movie*>(handle);
    bool ok = !env->ExceptionCheck() && movie->Prepare(id, key, [&] {
        return !env->CallBooleanMethod(closed, get) && !env->ExceptionCheck();
    });
    volatile char* secret = key.data();
    for (size_t i = 0; i < key.length(); ++i) secret[i] = 0;
    return ok ? static_cast<jlong>(movie->Size()) : 0;
}
extern "C" JNIEXPORT jboolean JNICALL API(read)(JNIEnv* env, jobject, jlong handle, jlong start,
                                                jbyteArray out, jint offset, jint count) {
    if (!handle || !out || start < 0 || offset < 0 || count <= 0 ||
        offset > env->GetArrayLength(out) - count) return false;
    auto* data = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!data) return false;
    const auto n = reinterpret_cast<Movie*>(handle)->Read(start, data + offset, count);
    env->ReleasePrimitiveArrayCritical(out, data, 0);
    return n == static_cast<size_t>(count);
}
extern "C" JNIEXPORT void JNICALL API(dispose)(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Movie*>(handle);
}
