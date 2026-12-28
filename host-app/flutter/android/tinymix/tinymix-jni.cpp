#include "engine.h"
#include <android/asset_manager_jni.h>
#include <jni.h>

namespace {
// Kotlin serializes access and leases a single engine across preview and
// playback.
std::unique_ptr<Engine> engine;
void fail(JNIEnv *env, const std::exception &error) {
  if (!env->ExceptionCheck())
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),
                  error.what());
}
} // namespace
extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_TinyMix_open(JNIEnv *env, jobject, jobject manager,
                                        jstring file) {
  auto assets = AAssetManager_fromJava(env, manager);
  if (!assets) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),
                  "Assets missing");
    return;
  }
  const char *path = env->GetStringUTFChars(file, nullptr);
  if (!path)
    return;
  try {
    engine = std::make_unique<Engine>(assets, path);
  } catch (const std::exception &e) {
    fail(env, e);
  }
  env->ReleaseStringUTFChars(file, path);
}
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_mydeepdesign_phub_TinyMix_render(JNIEnv *env, jobject,
                                          jbyteArray bytes, jint voice) {
  try {
    auto size = env->GetArrayLength(bytes);
    if (!engine || size > 16384 || voice < 0 || voice > 1)
      throw std::invalid_argument("Invalid synthesis input");
    std::string text(size, '\0');
    env->GetByteArrayRegion(bytes, 0, size,
                            reinterpret_cast<jbyte *>(text.data()));
    if (env->ExceptionCheck())
      return nullptr;
    std::vector<float> samples;
    engine->render(text, voice, samples);
    auto array = env->NewFloatArray(samples.size());
    if (array && !samples.empty())
      env->SetFloatArrayRegion(array, 0, samples.size(), samples.data());
    return array;
  } catch (const std::exception &e) {
    fail(env, e);
    return nullptr;
  }
}
extern "C" JNIEXPORT void JNICALL
Java_com_mydeepdesign_phub_TinyMix_close(JNIEnv *, jobject) {
  engine.reset();
}
