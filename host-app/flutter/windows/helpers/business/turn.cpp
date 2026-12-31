#include <counter_config.h>
#include "turn.h"

#include "llama.h"
#include "benchmark.h"
#include "rig.h"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <cstring>
#include <memory>
#include <stdexcept>

namespace phub::local {
namespace {
using Json = nlohmann::json;
constexpr int kResponseTokens = 384;
constexpr int kContext = 4096;
constexpr int kBatch = 512;
std::string ChatML(const std::string& role, std::string text) {
  if (role != "system" && role != "assistant" && role != "user")
    throw std::invalid_argument("role");
  for (size_t pos = 0; (pos = text.find("<|", pos)) != std::string::npos;)
    text.replace(pos, 2, "＜|");
  std::replace(text.begin(), text.end(), '\0', ' ');
  return "<|im_start|>" + role + "\n" + text + "<|im_end|>\n";
}

// Only the one-use score grant uses this adapter.
struct Turn {
  const std::string& file;
  const std::atomic<bool>& cancelled;
  std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
  std::unique_ptr<llama_context, decltype(&llama_free)> ctx{nullptr, llama_free};
  std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler{nullptr, llama_sampler_free};
  std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch{nullptr, llama_batch_ext_free};
  const llama_vocab* vocab = nullptr;
  int remaining = kResponseTokens;
  llama_pos position = 0;
  ScoreRead read{};
  std::string command{};
  Json receipt = nullptr;
  bool requested = false;
  bool answered = false;

  void Decode(const llama_token* tokens, int count) {
    llama_batch_ext_clear(batch.get());
    for (int i = 0; i < count; ++i) {
      int idx = llama_batch_ext_add_token(batch.get(), 0, tokens[i]);
      if (idx < 0 || !llama_batch_ext_set_pos(batch.get(), idx, &position) ||
          !llama_batch_ext_set_output_logits(batch.get(), idx, i == count - 1))
        throw std::runtime_error("batch");
      ++position;
    }
    if (cancelled || llama_process(ctx.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0)
      throw std::runtime_error("decode");
  }

  void Prepare(const std::string& prompt, const std::string& instruction, const char* grammar) {
    batch.reset();
    sampler.reset();
    ctx.reset();
    position = 0;
    remaining = 64;
    initializeLlama();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.progress_callback = [](float, void* opaque) {
      return !static_cast<Turn*>(opaque)->cancelled.load();
    };
    mp.progress_callback_user_data = this;
    if (!model) model.reset(llama_model_load_from_file(file.c_str(), mp));
    if (!model || cancelled) throw std::runtime_error("model");
    auto cp = llama_context_default_params();
    cp.n_ctx = kContext;
    cp.n_batch = kBatch;
    cp.n_threads = cp.n_threads_batch = 4;
    cp.abort_callback = [](void* opaque) { return static_cast<Turn*>(opaque)->cancelled.load(); };
    cp.abort_callback_data = this;
    ctx.reset(llama_init_from_model(model.get(), cp));
    if (!ctx || cancelled) throw std::runtime_error("context");
    vocab = llama_model_get_vocab(model.get());
    const auto profile = weightProfile(file);
    sampler.reset(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    if (!sampler || !vocab) throw std::runtime_error("sampler");
    auto filter = llama_sampler_init_grammar(vocab, grammar, "root");
    if (!filter) throw std::runtime_error("grammar");
    llama_sampler_chain_add(sampler.get(), filter);
    llama_sampler_chain_add(sampler.get(), llama_sampler_init_greedy());
    batch.reset(llama_batch_ext_init(ctx.get()));
    if (!vocab || !sampler || !batch) throw std::runtime_error("init");
    const auto question = ChatML("user", prompt) + "<|im_start|>assistant\n<think>\n\n</think>\n\n";
    std::vector<llama_token> tokens(kContext - kResponseTokens);
    auto input = ChatML("system", instruction) + question;
    applyTemplate(input, profile);
    const int n = llama_tokenize(vocab, input.data(), static_cast<int>(input.size()),
                                 tokens.data(), static_cast<int>(tokens.size()), true, true);
    if (n <= 0) throw std::runtime_error("prompt");
    for (int i = 0; i < n; i += kBatch) Decode(tokens.data() + i, std::min(kBatch, n - i));
  }

  std::string Next() {
    std::string pending;
    while (remaining-- > 0 && !cancelled) {
      auto token = llama_sampler_sample(sampler.get(), ctx.get(), -1);
      if (llama_vocab_is_eog(vocab, token)) break;
      char piece[1024];
      const int n = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
      if (n < 0) throw std::runtime_error("piece");
      Decode(&token, 1);
      pending.append(piece, static_cast<size_t>(n));
      if (pending.empty()) continue;
      // A token boundary may split a UTF-8 scalar. Never send partial bytes.
      try {
        (void)Json(pending).dump();
        return pending;
      } catch (const Json::type_error&) {
        if (pending.size() > 4096) throw;
      }
    }
    if (cancelled || !pending.empty()) throw std::runtime_error("truncated");
    return {};
  }

  std::string Infer(const std::string& prompt, const std::string& instruction, const char* grammar) {
    Prepare(prompt, instruction, grammar);
    std::string text;
    while (true) {
      auto piece = Next();
      if (piece.empty()) return text;
      text += piece;
    }
  }

  Json ScoreExchange(const Json& event) {
    if (answered) throw std::runtime_error("finished");
    if (event.at("op") == "tool") {
      if (!requested || !receipt.is_null() ||
          event != Json{{"op", "tool"}, {"name", "score_get"}, {"args", Json::object()}})
        throw std::runtime_error("tool");
      auto [points, revision] = read();
      if (points < 0 || points > 999 || revision < 0 || cancelled) throw std::runtime_error("receipt");
      receipt = Json{{"score", points}, {"revision", revision}};
      return receipt;
    }
    if (event.at("op") != "model") throw std::runtime_error("operation");
    const auto& body = event.at("body");
    const auto& messages = body.at("messages");
    if (!messages.is_array() || messages.empty()) throw std::runtime_error("messages");
    const auto& last = messages.back();
    if (!requested) {
      const auto& tools = body.at("tools");
      if (tools.size() != 1 || tools.at(0).at("function").at("name") != "score_get" ||
          last.at("role") != "user" || last.at("content") != command)
        throw std::runtime_error("schema");
      auto call = Json::parse(Infer(command,
          "你负责选择本地工具。用户输入 " + command + " 表示读取当前数值。可用工具为 " + tools.dump() +
          "。需要工具时输出 JSON 对象，包含 name 和 arguments。无需调用时 name 填 none。",
          R"(root ::= "{\"name\":\"" [a-z_]{1,32} "\",\"arguments\":{}}")"));
      if (call != Json{{"name", "score_get"}, {"arguments", Json::object()}})
        throw std::runtime_error("choice");
      requested = true;
      call["arguments"] = "{}";
      Json tool{{"id", "score-1"}, {"type", "function"}, {"function", call}};
      Json message{{"role", "assistant"}, {"content", nullptr}, {"tool_calls", Json::array({tool})}};
      Json choice{{"index", 0}, {"message", message}, {"finish_reason", "tool_calls"}};
      return {{"id", "local"}, {"model", "local"}, {"created", 0}, {"object", "chat.completion"},
              {"choices", Json::array({choice})}};
    }
    if (receipt.is_null() || last.at("role") != "tool" || last.at("tool_call_id") != "score-1" ||
        Json::parse(last.at("content").get<std::string>()) != receipt) throw std::runtime_error("receipt");
    const auto answer = Infer(receipt.dump(), "只提取工具回执 JSON 中 score 的值，按十进制原样输出，不要输出 revision。",
                              R"(root ::= "0" | [1-9] [0-9]? [0-9]?)");
    if (answer != receipt.at("score").dump()) throw std::runtime_error("score");
    answered = true;
    return {{"local", answer}};
  }

};

ptrdiff_t Exchange(void* context, const uint8_t* data, size_t size, uint8_t* out, size_t capacity) noexcept {
  try {
    auto* turn = static_cast<Turn*>(context);
    if (turn->cancelled || !turn->read) return -1;
    auto reply = turn->ScoreExchange(Json::parse(data, data + size)).dump();
    if (reply.size() > capacity) return -1;
    std::memcpy(out, reply.data(), reply.size());
    return static_cast<ptrdiff_t>(reply.size());
  } catch (...) {
    return -1;  // No C++ exception may unwind through the Rust ABI.
  }
}
}  // namespace

std::string ReadScore(const std::string& path, const std::string& prompt,
                      const std::atomic<bool>& cancelled, const ScoreRead& read) {
  if (!read || cancelled || !PhCounterCommand(prompt)) return {};
  Turn turn{path, cancelled};
  turn.read = read;
  turn.command = prompt;
  const auto request = Json{{"mode", "score"}, {"prompt", prompt}}.dump();
  std::vector<uint8_t> out(RigLimit);
  auto n = phub_rig_run(reinterpret_cast<const uint8_t*>(request.data()), request.size(),
                        &turn, Exchange, out.data(), out.size());
  if (cancelled || n <= 0 || n > static_cast<ptrdiff_t>(out.size())) return {};
  const auto answer = Json::parse(out.data(), out.data() + n).value("text", "");
  if (!turn.answered || answer != turn.receipt.at("score").dump()) return {};
  return answer;
}
}  // namespace phub::local
