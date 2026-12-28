// Vocabulary-only test. Exercise the actual llama.cpp filter without inference.
#include "../../app/src/main/cpp/llm_sampling.h"
#include <cmath>
#include <iostream>

static bool accepts(const llama_vocab *vocab, int choices, const std::string &answer) {
    auto chain = phub::sampler(vocab, true, nullptr, 0, 1, phub::Profile::QwenGame, choices);
    auto grammar = llama_sampler_chain_get(chain.get(), 0);
    llama_token ids[32];
    const int n = llama_tokenize(vocab, answer.data(), answer.size(), ids, 31, false, false);
    if (n < 0 || !grammar) throw std::runtime_error("Cannot tokenize test");
    ids[n] = llama_vocab_eos(vocab);
    if (!llama_vocab_is_eog(vocab, ids[n])) throw std::runtime_error("Missing end token");
    for (int i = 0; i <= n; ++i) {
        llama_token_data item{ids[i], 1.f, 0.f};
        llama_token_data_array data{&item, 1, -1, false};
        llama_sampler_apply(grammar, &data);
        if (!std::isfinite(item.logit)) return false;
        if (i < n) llama_sampler_accept(grammar, ids[i]);
    }
    return true;
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    auto params = llama_model_default_params();
    params.vocab_only = true;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
        llama_model_load_from_file(argv[1], params), llama_model_free);
    if (!model) return 2;
    auto vocab = llama_model_get_vocab(model.get());
    for (int count : {1, 2, 9, 10, 12, 128}) {
        for (int id : {0, 1, 2, 9, 10, 11, 12, 13, 99, 100, 128, 129}) {
            if (accepts(vocab, count, std::to_string(id)) != (id > 0 && id <= count))
                throw std::runtime_error("Incorrect range at " + std::to_string(count) + "/" + std::to_string(id));
        }
        for (const auto &bad : {"", "-1", "01", "1.0", "1\n2", "动作1", "1 extra"}) {
            if (accepts(vocab, count, bad)) throw std::runtime_error("Unexpected grammar match");
        }
    }
    std::cout << "PASS local choice grammar ranges 1, 2, 9, 10, 12, 128 and malformed answers\n";
}
