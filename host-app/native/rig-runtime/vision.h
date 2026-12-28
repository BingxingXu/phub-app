#pragma once

#include "llama.h"
#include "mtmd-helper.h"
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace phub {
// The projector and bitmap live only for prefill. Generation, stream framing,
// cancellation and the turn budget stay with the existing text engine.
class VisionInput {
  std::unique_ptr<mtmd_context, decltype(&mtmd_free)> vision{nullptr, mtmd_free};
  std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)> bitmap{nullptr, mtmd_bitmap_free};
 public:
  bool Load(llama_model* model, const char* path, int width, int height, const std::vector<uint8_t>& rgb) {
    if (!model || !path || !*path || width < 1 || width > 512 || height < 1 || height > 512 ||
        rgb.size() != static_cast<size_t>(width * height * 3)) return false;
    auto params = mtmd_context_params_default();
    params.use_gpu = false;
    params.n_threads = 4;
    params.warmup = false;
    vision.reset(mtmd_init_from_file(path, model, params));
    if (!vision) return false;
    bitmap.reset(mtmd_bitmap_init(width, height, rgb.data()));
    return bitmap != nullptr;
  }

  enum class Status { ready, tooLong, failed };

  Status Prefill(llama_context* ctx, std::string history, std::string question,
                 int reserve, llama_pos& position) {
    const std::string marker = mtmd_default_marker();
    const std::string prefix = "<|im_start|>user\n";
    if (!vision || !bitmap || marker.empty() || question.compare(0, prefix.size(), prefix)) return Status::failed;
    // Only the host can create an image marker, never role text or history.
    for (auto* text : {&history, &question}) {
      for (size_t i = 0; (i = text->find(marker, i)) != std::string::npos; ++i)
        text->replace(i, marker.size(), " ");
    }
    question.insert(prefix.size(), marker);
    std::string input = history + question;
    mtmd_input_text text{input.data(), input.size(), true, true};
    std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)> chunks(
        mtmd_input_chunks_init(), mtmd_input_chunks_free);
    const mtmd_bitmap* image = bitmap.get();
    if (!chunks || mtmd_tokenize(vision.get(), chunks.get(), &text, &image, 1)) return Status::failed;
    if (mtmd_helper_get_n_tokens(chunks.get()) + reserve > 4096) return Status::tooLong;
    if (mtmd_helper_eval_chunks(vision.get(), ctx, chunks.get(), 0, 0, 256, true, &position))
      return Status::failed;
    return Status::ready;
  }
};
}  // namespace phub
