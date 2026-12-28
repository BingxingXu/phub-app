#pragma once
#include "frontend.h"
#include <algorithm>
#include <memory>
#include <onnxruntime_cxx_api.h>
namespace {
struct Engine {
  Frontend frontend;
  Ort::Env env{ORT_LOGGING_LEVEL_ERROR, "TinyMix"};
  Ort::Session session{nullptr};
  Ort::MemoryInfo mem =
      Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
  Engine(TinyAssets assets, const ORTCHAR_T *path) : frontend(assets) {
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(2);
    options.SetInterOpNumThreads(1);
    session = Ort::Session(env, path, options);
  }
  void generate(Phones &phones, int64_t voice, std::vector<float> &audio) {
    if (phones.ids.empty())
      return;
    int64_t dims[] = {1, static_cast<int64_t>(phones.ids.size())};
    float speed = 1, shift = 0, range = 1;
    const char *keys[] = {"tokens", "stress",      "voice",
                          "speed",  "pitch_shift", "pitch_range"};
    Ort::Value inputs[] = {
        Ort::Value::CreateTensor<int64_t>(mem, phones.ids.data(),
                                          phones.ids.size(), dims, 2),
        Ort::Value::CreateTensor<int64_t>(mem, phones.stress.data(),
                                          phones.stress.size(), dims, 2),
        Ort::Value::CreateTensor<int64_t>(mem, &voice, 1, dims, 1),
        Ort::Value::CreateTensor<float>(mem, &speed, 1, dims, 1),
        Ort::Value::CreateTensor<float>(mem, &shift, 1, dims, 1),
        Ort::Value::CreateTensor<float>(mem, &range, 1, dims, 1)};
    const char *output = "audio";
    auto result =
        session.Run(Ort::RunOptions{nullptr}, keys, inputs, 6, &output, 1);
    auto count = result[0].GetTensorTypeAndShapeInfo().GetElementCount();
    if (!count || count > 24000 * 120 - audio.size())
      throw std::length_error("Audio limit");
    auto samples = result[0].GetTensorData<float>();
    audio.insert(audio.end(), samples, samples + count);
  }
  // Match the upstream mobile attention limit; split at punctuation or a word
  // boundary first.
  void render(const std::string &text, int voice, std::vector<float> &audio) {
    if (text.empty())
      return;
    if (text.size() <= 240) {
      try {
        auto p = frontend.encode(text);
        if (p.ids.size() <= 90) {
          generate(p, voice, audio);
          return;
        }
      } catch (const std::length_error &) {
        if (text.size() <= 1)
          throw;
      }
    }
    size_t cut = text.size() / 2;
    auto space = text.find_last_of(" ,.!?;\n", cut);
    if (space != std::string::npos && space >= cut / 2 &&
        space + 1 < text.size())
      cut = space + 1;
    while (cut && ((text[cut] & 192) == 128))
      --cut;
    if (!cut || cut >= text.size())
      throw std::length_error("Cannot split utterance");
    render(text.substr(0, cut), voice, audio);
    render(text.substr(cut), voice, audio);
  }
};
} // namespace
