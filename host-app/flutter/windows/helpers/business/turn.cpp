#include <counter_config.h>
#ifdef PHUB_VISION
#include "vision.h"
#endif
#include "turn.h"

#include "llama.h"
#include "benchmark.h"
#include "rig.h"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <cstring>
#include <exception>
#include <memory>
#include <stdexcept>

namespace phub::local {
namespace {
using Json = nlohmann::json;
constexpr int kResponseTokens = 384;
constexpr int kContext = 4096;
constexpr int kBatch = 512;
const char* const kPersona =
    "你是小皮，戴着企鹅帽，活泼、体贴，偶尔调皮。像朋友一样接住对方的感受，用简短自然的中文聊天。"
    "看电影时不剧透，玩游戏时不指挥、不责怪。只谈你实际知道的内容，不编造画面或操作。";

std::string ChatML(const std::string& role, std::string text) {
  if (role != "system" && role != "assistant" && role != "user")
    throw std::invalid_argument("role");
  for (size_t pos = 0; (pos = text.find("<|", pos)) != std::string::npos;)
    text.replace(pos, 2, "＜|");
  std::replace(text.begin(), text.end(), '\0', ' ');
  return "<|im_start|>" + role + "\n" + text + "<|im_end|>\n";
}

struct Turn {
  const Photo* image;
  const std::string& projector;
  const std::string& file;
  const std::vector<Message>& history;
  const std::string& persona;
  const std::atomic<bool>& cancelled;
  const std::function<void(std::string)>& delta;
  std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
  std::unique_ptr<llama_context, decltype(&llama_free)> ctx{nullptr, llama_free};
  std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler{nullptr, llama_sampler_free};
  std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch{nullptr, llama_batch_ext_free};
  const llama_vocab* vocab = nullptr;
  int remaining = kResponseTokens;
  llama_pos position = 0;
  bool ended = false;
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

  void Prepare(const std::string& prompt, const std::string& instruction = std::string(), const char* grammar = nullptr) {
    batch.reset();
    sampler.reset();
    ctx.reset();
    position = 0;
    remaining = grammar ? 64 : kResponseTokens;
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
    if (grammar) {
      sampler.reset(llama_sampler_chain_init(llama_sampler_chain_default_params()));
      if (!sampler || !vocab) throw std::runtime_error("sampler");
      auto filter = llama_sampler_init_grammar(vocab, grammar, "root");
      if (!filter) throw std::runtime_error("grammar");
      llama_sampler_chain_add(sampler.get(), filter);
      llama_sampler_chain_add(sampler.get(), llama_sampler_init_greedy());
    } else if (!read && vocab && profile != Profile::Default) {
      sampler = phub::sampler(vocab, false, nullptr, 0, LLAMA_DEFAULT_SEED, profile);
    } else sampler.reset(llama_sampler_init_greedy());
    batch.reset(llama_batch_ext_init(ctx.get()));
    if (!vocab || !sampler || !batch) throw std::runtime_error("init");
    const auto question = ChatML("user", prompt) + "<|im_start|>assistant\n<think>\n\n</think>\n\n";
    std::vector<llama_token> tokens(kContext - kResponseTokens);
#ifdef PHUB_VISION
    VisionInput photo;
    if (image && !photo.Load(model.get(), projector.c_str(), image->width, image->height, image->rgb))
      throw std::runtime_error("projector");
#else
    if (image) throw std::runtime_error("unsupported");
#endif
    // Drop only whole turns. The system instruction and current prompt are mandatory.
    for (size_t first = 0; first <= history.size(); first += 2) {
      std::string input = ChatML("system", instruction.empty() ? persona : instruction);
      for (size_t i = first; i < history.size(); ++i) input += ChatML(history[i].role, history[i].text);
#ifdef PHUB_VISION
      if (image) {
        auto status = photo.Prefill(ctx.get(), input, question, kResponseTokens, position);
        if (status == VisionInput::Status::tooLong) continue;
        if (status != VisionInput::Status::ready) throw std::runtime_error("vision");
        return;
      }
#endif
      input += question;
      applyTemplate(input, profile);
      int n = llama_tokenize(vocab, input.data(), static_cast<int>(input.size()),
                             tokens.data(), static_cast<int>(tokens.size()), true, true);
      if (n <= 0) continue;
      for (int i = 0; i < n; i += kBatch) Decode(tokens.data() + i, std::min(kBatch, n - i));
      return;
    }
    throw std::runtime_error("prompt");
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

  Json Exchange(const Json& event) {
    if (cancelled) throw std::runtime_error("cancelled");
    if (read) return ScoreExchange(event);
    const auto op = event.at("op").get<std::string>();
    if (op == "model" && !ctx) {
      Prepare(event.at("body").at("messages").back().at("content").get<std::string>());
      return Json::object();
    }
    if (op == "delta") {
      delta(event.at("text").get<std::string>());
      return {{"continue", !cancelled}};
    }
    if (op != "next" || !ctx) throw std::runtime_error("unexpected operation");
    if (ended) return Json::object();
    auto piece = Next();
    ended = piece.empty();
    const Json choice = {{"index", 0}, {"delta", ended ? Json::object() : Json{{"content", piece}}},
                         {"finish_reason", ended ? Json("stop") : Json(nullptr)}};
    const Json chunk = {{"id", "phub"}, {"model", "phub"}, {"created", 0},
                        {"object", "chat.completion.chunk"}, {"choices", Json::array({choice})}};
    return {{"sse", "data: " + chunk.dump() + "\n\n" + (ended ? "data: [DONE]\n\n" : "")}};
  }
};

ptrdiff_t Exchange(void* context, const uint8_t* data, size_t size, uint8_t* out, size_t capacity) noexcept {
  try {
    auto reply = static_cast<Turn*>(context)->Exchange(Json::parse(data, data + size)).dump();
    if (reply.size() > capacity) return -1;
    std::memcpy(out, reply.data(), reply.size());
    return static_cast<ptrdiff_t>(reply.size());
  } catch (...) {
    return -1;  // No C++ exception may unwind through the Rust ABI.
  }
}
}  // namespace

// The local Rig adapter makes exactly one model request. Only the native
// provider sees the account credential. Never substitute a local answer.
std::string RunHosted(const std::string& prompt, const std::atomic<bool>& cancelled,
                      const std::function<std::string()>& model, const std::string& jpeg) {
  if (cancelled || prompt.empty() || PhPrivateCommand(prompt)) return {};
  struct Request {
    const std::string& prompt;
    const std::atomic<bool>& cancelled;
    const std::function<std::string()>& model;
    const std::string& jpeg;
    std::exception_ptr error{};
    std::string answer{};
    bool called = false;
  } state{prompt, cancelled, model, jpeg};
  auto callback = [](void* opaque, const uint8_t* data, size_t size, uint8_t* out, size_t capacity) noexcept -> ptrdiff_t {
    auto& request = *static_cast<Request*>(opaque);
    if (request.cancelled || request.called) return -1;
    request.called = true;
    try {
      const auto event = Json::parse(data, data + size);
      const auto& messages = event.at("body").at("messages");
      if (event.at("op") != "model" || !messages.is_array() || messages.size() != 1 ||
          messages.front().at("role") != "user") return -1;
      const auto& content = messages.front().at("content");
      if (request.jpeg.empty()) {
        if (content != request.prompt) return -1;
      } else if (!content.is_array() || content.size() != 2 ||
                 content.at(0).at("text") != request.prompt ||
                 content.at(1).at("image_url").at("url") != request.jpeg) return -1;
      request.answer = request.model();
      if (request.cancelled || request.answer.empty() || request.answer.size() > 65536) return -1;
      const auto payload = Json{{"local", request.answer}}.dump();
      if (payload.size() > capacity) return -1;
      std::memcpy(out, payload.data(), payload.size());
      return static_cast<ptrdiff_t>(payload.size());
    } catch (...) {
      request.error = std::current_exception();
      return -1;
    }
  };
  Json turn{{"mode", "local"}, {"prompt", prompt}};
  if (!jpeg.empty()) {
    const std::string prefix = "data:image/jpeg;base64,";
    if (jpeg.rfind(prefix, 0) != 0) return {};
    turn["imageBase64"] = jpeg.substr(prefix.size());
  }
  auto input = turn.dump();
  std::vector<uint8_t> output(RigLimit);
  auto length = phub_rig_run(reinterpret_cast<const uint8_t*>(input.data()), input.size(), &state, callback,
                             output.data(), output.size());
  if (state.error) std::rethrow_exception(state.error);
  if (cancelled || !state.called || length <= 0 || length > static_cast<ptrdiff_t>(output.size())) return {};
  return Json::parse(output.data(), output.data() + length).at("text") == state.answer ? state.answer : std::string();
}

std::string GameInference(const std::string& path, const std::string& prompt,
                          const std::vector<std::string>& actions, const std::atomic<bool>& cancelled, const std::string& companionStyle) {
  if (actions.size() > 12 || prompt.empty() || prompt.size() > 16384) return {};
  std::string grammar;
  for (const auto& action : actions) {
    if (action.empty() || action.size() > 40 ||
        action.find_first_not_of("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_-") != std::string::npos)
      return {};
    grammar += grammar.empty() ? "root ::= \"" : " | \"";
    grammar += action + "\"";
  }
  const std::string persona = actions.empty() && !companionStyle.empty() ? companionStyle : actions.empty() ? "你是小皮，在信号突围中提供一句简短的中文游戏建议。"
                                               : "你是小皮。根据棋局和候选操作只回复一个可用的操作 id。";
  const std::string projector;
  const std::vector<Message> history;
  const std::function<void(std::string)> delta = [](std::string) {};
  Turn turn{nullptr, projector, path, history, persona, cancelled, delta};
  auto answer = RunHosted(prompt, cancelled, [&] {
    return turn.Infer(prompt, persona, grammar.empty() ? nullptr : grammar.c_str());
  });
  if (answer.size() > 4096 || (!actions.empty() && std::find(actions.begin(), actions.end(), answer) == actions.end()))
    return {};
  return answer;
}

std::string Generate(const std::string& path, const std::vector<Message>& context,
                     const std::string& prompt, const std::atomic<bool>& cancelled,
                     const std::function<void(std::string)>& delta,
                     const std::string& persona, const std::string& scene,
                     const Photo* image, const std::string& projector, const ScoreRead& read) {
  if (read && (image || !context.empty() || !PhCounterCommand(prompt) || !scene.empty() || !persona.empty())) return {};
  if (cancelled || prompt.empty() || context.size() % 2) return {};
  std::string instructions = persona.empty() ? kPersona : persona;
  if (!scene.empty()) instructions += "\n当前场景：" + scene;
  Turn turn{image, projector, path, context, instructions, cancelled, delta};
  turn.read = read;
  if (read) turn.command = prompt;
  const auto request = Json{{"mode", read ? "score" : "stream"}, {"prompt", prompt}}.dump();
  std::vector<uint8_t> out(RigLimit);
  auto n = phub_rig_run(reinterpret_cast<const uint8_t*>(request.data()), request.size(),
                        &turn, Exchange, out.data(), out.size());
  if (cancelled || n <= 0 || n > static_cast<ptrdiff_t>(out.size())) return {};
  const auto answer = Json::parse(out.data(), out.data() + n).value("text", "");
  if (read && (!turn.answered || answer != turn.receipt.at("score").dump())) return {};
  return answer;
}
}  // namespace phub::local
