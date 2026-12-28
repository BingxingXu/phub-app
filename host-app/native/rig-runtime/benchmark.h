#pragma once
#include "../../flutter/android/app/src/main/cpp/llm_sampling.h"
#include <chrono>
#include <functional>
#include <thread>
#include "model_speed.h"

namespace phub {
inline void initializeLlama() {
    static const bool initialized = [] { llama_backend_init(); return true; }();
    (void)initialized;
}

// Only native-selected, pinned model paths reach these adapters.
inline Profile weightProfile(const std::string& path) {
    const auto file = path.substr(path.find_last_of("/\\") + 1);
    if (file == "MiniCPM5-1B-Q4_K_M.gguf") return Profile::MiniCPM;
    if (file.rfind("phub-qwen35-08b-v", 0) == 0) return Profile::Companion;
    return Profile::Default;
}

inline void applyTemplate(std::string& input, Profile profile) {
    if (profile != Profile::MiniCPM) return;
    // LocalEngine.format escapes caller-supplied markers before adding BOS.
    for (auto marker : {"<s>", "</s>"})
        for (size_t pos = 0; (pos = input.find(marker, pos)) != std::string::npos;)
            input.replace(pos, 1, "＜");
    input.insert(0, "<s>");
}

// LocalEngine.benchmark has no history, persona, tools, or transport.
// Count samples before UTF-8 assembly. Model loading and warmup are untimed.
inline ModelSpeed benchmark(const std::string& path, const std::function<bool()>& cancelled) {
    using Clock = std::chrono::steady_clock;
    using Ns = std::chrono::nanoseconds;
    if (path.empty() || cancelled()) return {};
    initializeLlama();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    auto stop = cancelled;
    mp.progress_callback_user_data = &stop;
    mp.progress_callback = [](float, void* data) {
        return !(*static_cast<std::function<bool()>*>(data))();
    };
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
        llama_model_load_from_file(path.c_str(), mp), llama_model_free);
    if (!model || cancelled()) return {};
    auto cp = llama_context_default_params();
    cp.n_ctx = 4096;
    cp.n_batch = 256;
    cp.n_threads = 4;
    cp.n_threads_batch = std::thread::hardware_concurrency() >= 8 ? 6 : 4;
    std::unique_ptr<llama_context, decltype(&llama_free)> ctx(llama_init_from_model(model.get(), cp), llama_free);
    if (!ctx || cancelled()) return {};
    llama_token warmup = 0;
    if (llama_decode(ctx.get(), llama_batch_get_one(&warmup, 1))) return {};
    llama_synchronize(ctx.get());
    if (cancelled()) return {};

    const auto start = Clock::now();
    llama_memory_clear(llama_get_memory(ctx.get()), true);
    const auto* vocab = llama_model_get_vocab(model.get());
    if (!vocab) return {};
    std::string prompt = "<|im_start|>user\n"
        "你是游戏陪玩。玩家剩30点生命、1瓶药，前方有陷阱。请分五步详细说明怎么安全通过。"
        "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
    llama_token ids[256];
    applyTemplate(prompt, weightProfile(path));
    const int n = llama_tokenize(vocab, prompt.data(), static_cast<int>(prompt.size()), ids, 256, true, true);
    if (n <= 0 || n > 256 || cancelled() || llama_decode(ctx.get(), llama_batch_get_one(ids, n))) return {};
    auto sampling = sampler(vocab, true, nullptr, 0);
    Clock::time_point first, last;
    int count = 0;
    while (count < 64) {
        if (cancelled()) return {};
        auto token = llama_sampler_sample(sampling.get(), ctx.get(), -1);
        if (llama_vocab_is_eog(vocab, token)) break;
        char piece[1024];
        if (llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false) < 0) return {};
        last = Clock::now();
        if (++count == 1) first = last;
        if (count < 64 && llama_decode(ctx.get(), llama_batch_get_one(&token, 1))) return {};
    }
    if (count < 2 || cancelled()) return {};
    return ModelSpeed::measure(count, std::chrono::duration_cast<Ns>(first-start).count(),
                               std::chrono::duration_cast<Ns>(last-first).count());
}
} // namespace phub
