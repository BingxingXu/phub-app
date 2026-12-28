#pragma once
#import <Foundation/Foundation.h>
#include "llama.h"
#include "benchmark.h"
#if PHUB_VISION
#include "apple-vision.h"
#endif
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>
#include <memory>

namespace phub {
// Preserve ChatML boundaries even when a user pastes a template into a message.
inline std::string message(const char *role, NSString *text) {
    NSString *clean = [[text stringByReplacingOccurrencesOfString:@"<|" withString:@"＜|"]
                            stringByReplacingOccurrencesOfString:@"\0" withString:@" "];
    return std::string("<|im_start|>") + role + "\n" + clean.UTF8String + "<|im_end|>\n";
}

inline bool actionGrammar(id values, std::string &grammar) {
    if (![values isKindOfClass:NSArray.class] || ![values count] || [values count] > 12) return false;
    NSMutableSet *seen = [NSMutableSet set];
    for (NSString *action in values) {
        if (![action isKindOfClass:NSString.class] || !action.length || action.length > 40 ||
            [seen containsObject:action]) return false;
        for (NSUInteger i = 0; i < action.length; ++i) {
            unichar c = [action characterAtIndex:i];
            if (!(('a' <= c && c <= 'z') || ('A' <= c && c <= 'Z') ||
                  ('0' <= c && c <= '9') || c == '-' || c == '_')) return false;
        }
        grammar += seen.count ? " | \"" : "root ::= \"";
        grammar += action.UTF8String;
        grammar += "\"";
        [seen addObject:action];
    }
    return true;
}

struct AppleModel {
    explicit AppleModel(NSDictionary *config) : request(config) {}
    NSDictionary *request;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
    std::unique_ptr<llama_context, decltype(&llama_free)> ctx{nullptr, llama_free};
    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler{nullptr, llama_sampler_free};
    const llama_vocab *vocab = nullptr;
    std::string pending;
    int remaining = 384;
    bool ended = false;
    bool scoring = false;
    bool prepare(NSString *prompt, const std::string &grammar, NSString *instruction = nil) {
        NSString *path = request[@"file"];
        if (!path) return false;
        if (![path isKindOfClass:NSString.class] || !path.isAbsolutePath) return false;
        if (!model) {
            initializeLlama();
            auto mp = llama_model_default_params();
            mp.n_gpu_layers = 0;
            model.reset(llama_model_load_from_file(path.fileSystemRepresentation, mp));
            if (!model) return false;
        }
        ctx.reset();
        sampler.reset();
        remaining = scoring ? 64 : 384;
        pending.clear();
        auto cp = llama_context_default_params();
        cp.n_ctx = 4096;
        cp.n_batch = 512;
        cp.n_threads = cp.n_threads_batch = 4;
        ctx.reset(llama_init_from_model(model.get(), cp));
        if (!ctx) return false;
        vocab = llama_model_get_vocab(model.get());
        if (!vocab) return false;
        sampler.reset(llama_sampler_chain_init(llama_sampler_chain_default_params()));
        if (!sampler) return false;
        if (!grammar.empty()) {
            auto filter = llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
            if (!filter) return false;
            llama_sampler_chain_add(sampler.get(), filter);
        }
        const auto profile = phub::weightProfile(path.fileSystemRepresentation);
        if (!scoring && grammar.empty() && profile != phub::Profile::Default)
            sampler = phub::sampler(vocab, false, nullptr, 0, LLAMA_DEFAULT_SEED, profile);
        else
            llama_sampler_chain_add(sampler.get(), llama_sampler_init_greedy());
        NSString *persona = instruction ?: request[@"persona"];
        NSArray *history = request[@"context"];
        if (![persona isKindOfClass:NSString.class] || ![history isKindOfClass:NSArray.class]) return false;
        std::string system = message("system", persona);
        std::string question = message("user", prompt) + "<|im_start|>assistant\n<think>\n\n</think>\n\n";
#if PHUB_VISION
        phub::VisionInput photo;
        if (request[@"image"]) {
            NSData *bytes = [[NSData alloc] initWithBase64EncodedString:request[@"image"] options:0];
            if (!phub::LoadJPEG(photo, model.get(), request[@"projector"], bytes)) return false;
        }
#endif
        std::vector<llama_token> ids(cp.n_ctx - remaining);
        for (NSUInteger start = 0; start <= history.count; start += 2) {
            std::string input = system;
            for (NSUInteger i = start; i < history.count; ++i) {
                NSDictionary *m = history[i];
                if (![m isKindOfClass:NSDictionary.class] || ![m[@"text"] isKindOfClass:NSString.class]) return false;
                input += message([m[@"role"] isEqual:@"assistant"] ? "assistant" : "user", m[@"text"]);
            }
#if PHUB_VISION
            if (request[@"image"]) {
                llama_pos past = 0;
                auto result = photo.Prefill(ctx.get(), input, question, remaining, past);
                if (result == phub::VisionInput::Status::tooLong) continue;
                return result == phub::VisionInput::Status::ready;
            }
#endif
            input += question;
            phub::applyTemplate(input, profile);
            int n = llama_tokenize(vocab, input.data(), input.size(), ids.data(), ids.size(), true, true);
            if (n <= 0) continue;
            for (int i = 0; i < n; i += cp.n_batch) {
                int count = std::min(n - i, static_cast<int>(cp.n_batch));
                if (llama_decode(ctx.get(), llama_batch_get_one(ids.data()+i, count))) return false;
            }
            return true;
        }
        return false;
    }

    // A token can split a UTF-8 codepoint. Emit only complete strings to the SSE decoder.
    NSString *next() {
        if (!ctx) return nil;
        while (remaining-- > 0) {
            auto token = llama_sampler_sample(sampler.get(), ctx.get(), -1);
            if (llama_vocab_is_eog(vocab, token)) break;
            char buf[1024];
            int n = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, false);
            if (n < 0 || llama_decode(ctx.get(), llama_batch_get_one(&token, 1))) return nil;
            pending.append(buf, n);
            if (pending.size() > 4096) return nil;
            NSString *text = [[NSString alloc] initWithBytes:pending.data() length:pending.size()
                                                   encoding:NSUTF8StringEncoding];
            if (text.length) { pending.clear(); return text; }
        }
        return pending.empty() ? @"" : nil;
    }

};
}  // namespace phub
