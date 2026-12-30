#include <jni.h>
#include "neu_engine.h"

static std::string bytes(JNIEnv* env, jbyteArray a) {
    std::string s(env->GetArrayLength(a), 0);
    env->GetByteArrayRegion(a, 0, s.size(), reinterpret_cast<jbyte*>(s.data()));
    return s;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_mydeepdesign_phub_NeuTts_open(
    JNIEnv* env, jobject, jbyteArray folder, jbyteArray transcript, jbyteArray audio, jbyteArray temporary) {
    const std::string root = bytes(env, folder);
    const std::string pcm = bytes(env, audio);
    std::vector<float> samples;
    samples.reserve(pcm.size()/2);
    for (size_t i = 0; i + 1 < pcm.size(); i += 2) {
        auto s = uint8_t(pcm[i]) | (uint8_t(pcm[i+1]) << 8);
        samples.push_back(int16_t(s) / 32768.f);
    }
    auto engine = std::make_unique<NeuEngine>();
    if (!engine->open(root, root, bytes(env, transcript), samples, bytes(env, temporary))) return 0;
    return reinterpret_cast<jlong>(engine.release());
}

extern "C" JNIEXPORT jfloatArray JNICALL Java_com_mydeepdesign_phub_NeuTts_render(
    JNIEnv* env, jobject, jlong handle, jbyteArray text) {
    auto pcm = reinterpret_cast<NeuEngine*>(handle)->render(bytes(env, text));
    if (pcm.empty()) return nullptr;
    auto result = env->NewFloatArray(pcm.size());
    if (result) env->SetFloatArrayRegion(result, 0, pcm.size(), pcm.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL Java_com_mydeepdesign_phub_NeuTts_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<NeuEngine*>(handle);
}
