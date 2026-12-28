#pragma once
#include <llama.h>
#include <memory>
#include <algorithm>
#include <string>
#include <stdexcept>

namespace phub {
enum class Profile { Default, MiniCPM, QwenGame, Companion };

inline auto sampler(const llama_vocab *vocab, bool precise, const llama_token *prompt,
                    int length, uint32_t seed = LLAMA_DEFAULT_SEED, Profile profile = Profile::Default,
                    int choiceCount = 0) {
    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> chain(
        llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
    auto add = [&](llama_sampler *stage) { llama_sampler_chain_add(chain.get(), stage); };
    if (choiceCount != 0) {
        // Only numbered seat decisions use this path. No labels or caller-supplied
        // strings enter the grammar. Keep multi-digit indices such as 10 distinct.
        if (choiceCount < 1 || choiceCount > 128) throw std::invalid_argument("Invalid choice count");
        std::string grammar = "root ::= ";
        for (int id = 1; id <= choiceCount; ++id) {
            if (id > 1) grammar += " | ";
            grammar += '"' + std::to_string(id) + '"';
        }
        auto filter = llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
        if (!filter) throw std::runtime_error("Cannot constrain local choices");
        add(filter);
        add(llama_sampler_init_greedy());
        return chain;
    }
    if (!precise && profile != Profile::Default) {
        if (profile == Profile::Companion) {
            add(llama_sampler_init_top_k(20));
            add(llama_sampler_init_top_p(0.9f, 1));
            add(llama_sampler_init_temp(0.4f));
        } else if (profile == Profile::MiniCPM) {
            add(llama_sampler_init_top_p(0.95f, 1));
            add(llama_sampler_init_temp(0.7f));
        } else {
            add(llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.0f, 0.f, 2.f));
            add(llama_sampler_init_top_k(20));
        }
        add(llama_sampler_init_dist(seed));
        return chain;
    }
    // Only DRY sees the prompt. Do not penalize ordinary vocabulary from the persona.
    if (prompt && length > 0) {
        auto dry = llama_sampler_init_dry(vocab, 2.0f, 2.0f, 3, 768, nullptr, 0);
        for (int i = std::max(0, length - 768); i < length; ++i)
            llama_sampler_accept(dry, prompt[i]);
        add(dry);
    }
    add(llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 192, 1.08f, 0.10f, 0.5f));
    if (precise) {
        add(llama_sampler_init_greedy());
    } else {
        add(llama_sampler_init_top_k(20));
        add(llama_sampler_init_top_p(0.8f, 1));
        add(llama_sampler_init_temp(0.7f));
        add(llama_sampler_init_dist(seed));
    }
    return chain;
}
}
