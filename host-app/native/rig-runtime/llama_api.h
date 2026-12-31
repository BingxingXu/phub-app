#pragma once
// A single exported symbol keeps llama.cpp private to the host library.
// Mirror this table in src/llama.rs. Bump the symbol when the ABI changes.
#include "../../flutter/android/app/src/main/cpp/llm_sampling.h"
#include <thread>
#if PHUB_LLAMA_VISION
#include "vision.h"
#endif

namespace phub {
inline void init_backend() {
    static const bool initialized = [] { llama_backend_init(); return true; }();
    (void)initialized;
}
struct LlamaApi {
    llama_model *(*load)(const char *);
    decltype(&llama_model_free) free_model;
    decltype(&llama_model_get_vocab) vocab;
    llama_context *(*context)(llama_model *);
    decltype(&llama_free) free_context;
    decltype(&llama_tokenize) tokenize;
    int32_t (*decode)(llama_context *, llama_token *, int32_t);
    llama_sampler *(*chain)(const llama_vocab *, const llama_token *, int32_t, int32_t, bool, int32_t);
    decltype(&llama_sampler_free) free_sampler;
    decltype(&llama_sampler_sample) sample;
    decltype(&llama_vocab_is_eog) eog;
    decltype(&llama_token_to_piece) piece;
    int32_t (*image)(llama_model *, llama_context *, const char *, const char *, const char *,
                     int32_t, int32_t, const uint8_t *, int32_t);
};
} // namespace phub
#ifdef _WIN32
#define PHUB_API_EXPORT __declspec(dllexport)
#else
#define PHUB_API_EXPORT __attribute__((visibility("default"), used))
#endif

extern "C" PHUB_API_EXPORT const phub::LlamaApi *phub_llama_v2() {
    static const phub::LlamaApi api{
        [](const char *path) -> llama_model * {
            phub::init_backend();
            auto p = llama_model_default_params();
            p.n_gpu_layers = 0;
            return llama_model_load_from_file(path, p);
        },
        llama_model_free, llama_model_get_vocab,
        [](llama_model *model) {
            auto p = llama_context_default_params();
            p.n_ctx = 4096;
            p.n_batch = 256;
            p.n_threads = 4;
            p.n_threads_batch = std::thread::hardware_concurrency() >= 8 ? 6 : 4;
            return llama_init_from_model(model, p);
        },
        llama_free, llama_tokenize,
        [](llama_context *ctx, llama_token *tokens, int32_t n) {
            return llama_decode(ctx, llama_batch_get_one(tokens, n));
        },
        [](const llama_vocab *vocab, const llama_token *tokens, int32_t n, int32_t profile, bool precise, int32_t choices) -> llama_sampler * {
            auto mode = profile == 1 ? phub::Profile::MiniCPM :
                        profile == 2 ? phub::Profile::Companion : phub::Profile::Default;
            try { return phub::sampler(vocab, precise, tokens, n, LLAMA_DEFAULT_SEED, mode, choices).release(); }
            catch (...) { return nullptr; }
        },
        llama_sampler_free, llama_sampler_sample, llama_vocab_is_eog, llama_token_to_piece,
#if PHUB_LLAMA_VISION
        [](llama_model *model, llama_context *ctx, const char *path, const char *history,
           const char *question, int32_t width, int32_t height, const uint8_t *rgb, int32_t reserve) -> int32_t {
            try {
                phub::VisionInput image;
                llama_pos pos = 0;
                if (!image.Load(model, path, width, height, std::vector<uint8_t>(rgb, rgb + width * height * 3))) return -1;
                auto result = image.Prefill(ctx, history, question, reserve, pos);
                return result == phub::VisionInput::Status::ready ? pos :
                       result == phub::VisionInput::Status::tooLong ? -2 : -1;
            } catch (...) { return -1; }
        }
#else
        nullptr
#endif
    };
    return &api;
}
#undef PHUB_API_EXPORT
