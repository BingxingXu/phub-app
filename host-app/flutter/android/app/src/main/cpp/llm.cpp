#include <jni.h>
#define PHUB_LLAMA_VISION 1
#include "../../../../../../native/rig-runtime/llama_api.h"
#include <thread>
#include <mtmd-helper.h>
#include <memory>
#include <string>
#include <vector>
#include <stdexcept>

// LocalEngine serializes requests and releases the model on idle.
namespace {
llama_model *model = nullptr;
llama_context *ctx = nullptr;
mtmd_context *vision = nullptr;
std::string active;

void release() {
    if (vision) mtmd_free(vision);
    if (ctx) llama_free(ctx);
    if (model) llama_model_free(model);
    vision = nullptr;
    ctx = nullptr;
    model = nullptr;
    active.clear();
}

std::string bytes(JNIEnv *env, jbyteArray data) {
    std::string s(env->GetArrayLength(data), 0);
    env->GetByteArrayRegion(data, 0, s.size(), reinterpret_cast<jbyte *>(s.data()));
    return s;
}

void load(const std::string &path) {
    if (active == path && ctx) return;
    release();
    phub::init_backend();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) throw std::runtime_error("Cannot load GGUF");
    auto cp = llama_context_default_params();
    cp.n_ctx = 4096;
    cp.n_batch = 256;
    cp.n_threads = 4;
    cp.n_threads_batch = std::thread::hardware_concurrency() >= 8 ? 6 : 4;
    ctx = llama_init_from_model(model, cp);
    if (!ctx) throw std::runtime_error("Cannot allocate inference context");
    active = path;
}
}

extern "C" JNIEXPORT void JNICALL Java_com_mydeepdesign_phub_LocalEngine_unload(JNIEnv *, jobject) {
    release();
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_mydeepdesign_phub_LocalEngine_preload(
    JNIEnv *e, jobject, jbyteArray file) {
    try {
        auto path = bytes(e, file);
        if (active == path && ctx) return JNI_FALSE;
        load(path);
        llama_token token = 0;
        if (llama_decode(ctx, llama_batch_get_one(&token, 1)))
            throw std::runtime_error("Model warmup failed");
        llama_synchronize(ctx);
        return JNI_TRUE;
    } catch (const std::exception &ex) {
        release();
        e->ThrowNew(e->FindClass("java/lang/IllegalStateException"), ex.what());
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jint JNICALL Java_com_mydeepdesign_phub_LocalEngine_generate(
    JNIEnv *e, jobject, jbyteArray file, jbyteArray prompt, jbyteArray rgb,
    jint width, jint height, jbyteArray projector, jobject sink, jint limit, jboolean precise, jboolean chat,
    jboolean mini, jboolean qwenGame, jboolean companionModel, jint choiceCount) {
    try {
        load(bytes(e, file));
        llama_memory_clear(llama_get_memory(ctx), true);
        const auto *vocab = llama_model_get_vocab(model);
        auto input = bytes(e, prompt);
        auto type = e->GetObjectClass(sink);
        auto accept = e->GetMethodID(type, "accept", "([B)Z");
        auto cancelled = e->GetMethodID(type, "cancelled", "()Z");
        if (!accept || !cancelled) return 0;
        int past = 0;
        std::vector<llama_token> ids;
        if (rgb) {
            if (!vision) {
                auto vp = mtmd_context_params_default();
                vp.n_threads = 4;
                vp.use_gpu = false;
                vp.warmup = false;
                vision = mtmd_init_from_file(bytes(e, projector).c_str(), model, vp);
                if (!vision) throw std::runtime_error("Cannot load mmproj");
            }
            auto pixels = bytes(e, rgb);
            if (width <= 0 || height <= 0 || pixels.size() != size_t(width)*height*3)
                throw std::runtime_error("Invalid image");
            input.replace(input.find('\1'), 1, mtmd_default_marker());
            std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)> bitmap(
                mtmd_bitmap_init(width, height, (const unsigned char *)pixels.data()), mtmd_bitmap_free);
            const mtmd_bitmap *ptr = bitmap.get();
            std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)> chunks(
                mtmd_input_chunks_init(), mtmd_input_chunks_free);
            mtmd_input_text text{input.data(), input.size(), true, true};
            if (!ptr || mtmd_tokenize(vision, chunks.get(), &text, &ptr, 1) ||
                mtmd_helper_get_n_tokens(chunks.get()) + limit > 4096 ||
                mtmd_helper_eval_chunks(vision, ctx, chunks.get(), 0, 0, 256, true, &past))
                throw std::runtime_error("Image processing failed or context exceeded");
        } else {
            ids.resize(4096);
            int n = llama_tokenize(vocab, input.data(), input.size(), ids.data(), ids.size(), true, true);
            if (n <= 0 || n + limit > 4096) throw std::runtime_error("Context exceeded");
            while (past < n) {
                if (e->CallBooleanMethod(sink, cancelled)) return 0;
                int count = std::min(256, n - past);
                if (llama_decode(ctx, llama_batch_get_one(ids.data()+past, count)))
                    throw std::runtime_error("Prompt decode failed");
                past += count;
            }
        }
        // llama_sampler_sample accepts each generated token into this turn's penalty window.
        auto profile = companionModel ? phub::Profile::Companion :
            mini ? phub::Profile::MiniCPM :
            qwenGame ? phub::Profile::QwenGame : phub::Profile::Default;
        auto sampler = phub::sampler(vocab, precise, chat && !ids.empty() ? ids.data() : nullptr,
                                     past, LLAMA_DEFAULT_SEED, profile, choiceCount);
        for (int i = 0; i < limit; ++i) {
            if (e->CallBooleanMethod(sink, cancelled)) return i;
            auto token = llama_sampler_sample(sampler.get(), ctx, -1);
            if (llama_vocab_is_eog(vocab, token)) return i;
            char buf[1024];
            int n = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, false);
            if (n < 0) throw std::runtime_error("Invalid token");
            auto chunk = e->NewByteArray(n);
            e->SetByteArrayRegion(chunk, 0, n, (jbyte *)buf);
            bool ok = e->CallBooleanMethod(sink, accept, chunk);
            e->DeleteLocalRef(chunk);
            if (e->ExceptionCheck() || !ok) return i+1;
            if (llama_decode(ctx, llama_batch_get_one(&token, 1))) throw std::runtime_error("Decode failed");
        }
        return limit;
    } catch (const std::exception &ex) {
        release();
        e->ThrowNew(e->FindClass("java/lang/IllegalStateException"), ex.what());
        return 0;
    }
}
