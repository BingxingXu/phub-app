#include <jni.h>
#include <memory>
#include <string>
#include "lan_room.h"

namespace {
using phub::LanRoom;

std::string bytes(JNIEnv* env, jbyteArray value) {
    std::string result(env->GetArrayLength(value), '\0');
    if (!result.empty()) {
        env->GetByteArrayRegion(value, 0, result.size(), reinterpret_cast<jbyte*>(result.data()));
    }
    return result;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mydeepdesign_phub_MiniGameLanJni_valid(JNIEnv* env, jobject, jbyteArray ip) {
    return LanRoom::valid_address(bytes(env, ip));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_mydeepdesign_phub_MiniGameLanJni_create(JNIEnv* env, jobject, jbyteArray appId) {
    auto room = std::make_unique<LanRoom>();
    if (!room->open(bytes(env, appId))) return 0;
    return reinterpret_cast<jlong>(room.release());
}

extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_MiniGameLanJni_post(JNIEnv* env, jobject, jlong handle,
                                             jbyteArray op, jbyteArray value) {
    if (auto* room = reinterpret_cast<LanRoom*>(handle)) {
        room->command(bytes(env, op), bytes(env, value));
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_mydeepdesign_phub_MiniGameLanJni_read(JNIEnv* env, jobject, jlong handle) {
    auto* room = reinterpret_cast<LanRoom*>(handle);
    std::string event, value;
    if (!room || !room->poll(event, value)) return nullptr;
    // Only the fixed event name is NUL-terminated. The remaining bytes are the complete value.
    event.push_back('\0');
    event += value;
    auto packet = env->NewByteArray(event.size());
    if (packet) env->SetByteArrayRegion(packet, 0, event.size(), reinterpret_cast<const jbyte*>(event.data()));
    return packet;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_MiniGameLanJni_destroy(JNIEnv*, jobject, jlong handle) {
    std::unique_ptr<LanRoom> room(reinterpret_cast<LanRoom*>(handle));
    if (room) room->close();
}
