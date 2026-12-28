#include <jni.h>
#include <cstdlib>
#include <vector>
#include "live8.h"

extern "C" {
extern const unsigned char ch8_acoustic[], ch8_acoustic_end[];
extern const unsigned char ch8_vocoder[], ch8_vocoder_end[];
extern const unsigned char ch8_lex[], ch8_lex_end[];
}

namespace {
struct Sentence {
    std::vector<jbyte> phones;
    float* data = nullptr;
    int size = 0;
    int capacity = 0;
    ~Sentence() { free(data); }
};

void phone(void* opaque, int english, int id) {
    auto& out = *static_cast<Sentence*>(opaque);
    out.phones.push_back(static_cast<jbyte>((english ? 128 : 0) | id));
}

int emit(void* opaque, const int16_t* pcm, int n) {
    auto& out = *static_cast<Sentence*>(opaque);
    // Bound a single utterance even if a caller bypasses the chat sentence splitter.
    if (n != 200 || out.size + n > 16000 * 120) return 1;
    if (out.size + n > out.capacity) {
        int capacity = out.capacity ? out.capacity * 2 : 32768;
        auto* data = static_cast<float*>(realloc(out.data, capacity * sizeof(float)));
        if (!data) return 1;
        out.data = data;
        out.capacity = capacity;
    }
    for (int i = 0; i < n; ++i) out.data[out.size++] = pcm[i] / 32768.f;
    return 0;
}
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_mydeepdesign_phub_LtVox_render(JNIEnv* env, jobject, jbyteArray utf8, jobjectArray timeline) {
    const Ch8Voice voice = {
        ch8_acoustic, uintptr_t(ch8_acoustic_end) - uintptr_t(ch8_acoustic),
        ch8_vocoder, uintptr_t(ch8_vocoder_end) - uintptr_t(ch8_vocoder),
        ch8_lex, uintptr_t(ch8_lex_end) - uintptr_t(ch8_lex), phone
    };
    const int length = env->GetArrayLength(utf8);
    if (length < 1 || length > 12288) return nullptr;
    auto* bytes = env->GetByteArrayElements(utf8, nullptr);
    if (!bytes) return nullptr;
    Sentence out;
    const size_t size = ch8_voice_bytes();
    void* scratch = malloc(size);
    int rc = ch8_say_utf8(&voice, reinterpret_cast<const char*>(bytes), length, 3,
                          scratch, size, emit, &out, nullptr);
    free(scratch);
    env->ReleaseByteArrayElements(utf8, bytes, JNI_ABORT);
    // The text frontend returns -5 for an empty/unsupported clause (e.g. repeated "!").
    if (rc == -5 && !out.size) return env->NewFloatArray(0);
    if (rc || !out.size) return nullptr;
    if (out.phones.size()*200 == static_cast<size_t>(out.size)) {
        auto frames = env->NewByteArray(out.phones.size());
        if (!frames) return nullptr;
        env->SetByteArrayRegion(frames,0,out.phones.size(),out.phones.data());
        env->SetObjectArrayElement(timeline,0,frames);
        if (env->ExceptionCheck()) return nullptr;
    }
    auto samples = env->NewFloatArray(out.size);
    if (samples) env->SetFloatArrayRegion(samples, 0, out.size, out.data);
    return samples;
}
