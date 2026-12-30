#pragma once
#include <neutts.h>
#include <cstdio>
#include <memory>
#include <string>
#include <vector>

// One instance per synthesis worker. Keep the encoded reference in memory
// between utterances, and close it before its parent model.
class NeuEngine {
    neutts_model* model = nullptr;
    neutts_voice* voice = nullptr;
public:
    NeuEngine() = default;
    NeuEngine(const NeuEngine&) = delete;
    NeuEngine& operator=(const NeuEngine&) = delete;
    ~NeuEngine() {
        if (voice) neutts_voice_close(voice);
        if (model) neutts_model_close(model);
    }

    bool open(const std::string& root, const std::string& assets,
              const std::string& transcript, const std::vector<float>& pcm,
              const std::string& temporary) {
        const auto data = assets + "/neutts-data";
        auto options = neutts_options_default();
        options.n_threads = 4;
        options.telemetry = 0;
        options.data_dir = data.c_str();
        if (neutts_model_open((root + "/neutts-backbone-q8_0.gguf").c_str(),
                              (root + "/neutts-decoder-q8_0.gguf").c_str(),
                              &options, &model) != NEUTTS_OK) return false;
        if (pcm.empty() && transcript.empty()) {
            return neutts_voice_open(model, (assets + "/lin.mtv").c_str(),
                "征服菲律宾时的战争开支是由菲律宾人民自己", "zh", &voice) == NEUTTS_OK;
        }
        if (temporary.empty() || pcm.empty() || transcript.empty()) return false;
        const char* lang = language(transcript);
        auto status = neutts_voice_create(model, (root + "/neutts-voice-encoder-q8_0.gguf").c_str(),
            pcm.data(), pcm.size(), 24000, transcript.c_str(), lang, temporary.c_str());
        if (status == NEUTTS_OK)
            status = neutts_voice_open(model, temporary.c_str(), transcript.c_str(), lang, &voice);
        std::remove(temporary.c_str());
        return status == NEUTTS_OK;
    }

    static const char* language(const std::string& text) {
        for (unsigned char c : text) if (c >= 0xe3 && c <= 0xe9) return "zh";
        return "en";
    }

    std::vector<float> render(const std::string& text) {
        neutts_audio* raw = nullptr;
        auto status = neutts_synthesize(model, voice, text.c_str(), language(text), 42, &raw);
        std::unique_ptr<neutts_audio, decltype(&neutts_audio_free)> audio(raw, neutts_audio_free);
        if (status != NEUTTS_OK || !raw || neutts_audio_cut_short(raw)) return {};
        size_t n = 0;
        const float* samples = neutts_audio_samples(raw, &n);
        if (!samples || !n) return {};
        return std::vector<float>(samples, samples + n);
    }
};
