#pragma once
#include "roles.h"
#include <counter_config.h>
#include <nlohmann/json.hpp>
#include <algorithm>

namespace phub::local {
inline nlohmann::json ChatBody(const std::string& role, const std::string& persona,
                               const std::vector<Message>& history, const std::string& prompt,
                               const std::string& scene, const std::string& model = std::string(),
                               const std::string& jpeg = {}) {
  if (model.empty() && role != kBuiltin && !CardId(role)) throw Failure{"unauthorized"};
  if (prompt.empty() || PhPrivateCommand(prompt) || prompt.size() > 8000 || scene.size() > 8000)
    throw Failure{"invalid"};
  auto remaining = 24000 - prompt.size();
  std::vector<nlohmann::json> messages;
  for (auto it = history.rbegin(); it != history.rend() && messages.size() < 18; ++it) {
    if ((it->role != "user" && it->role != "assistant") || it->text.size() > remaining) break;
    messages.push_back({{"role", it->role}, {"content", it->text}});
    remaining -= it->text.size();
  }
  if (!messages.empty() && messages.back().at("role") == "assistant") messages.pop_back();
  std::reverse(messages.begin(), messages.end());
  nlohmann::json content = prompt;
  if (!jpeg.empty()) {
    if (jpeg.rfind("data:image/jpeg;base64,", 0) != 0) throw Failure{"invalid_image"};
    content = nlohmann::json::array({
        {{"type","text"}, {"text",prompt}},
        {{"type","image_url"}, {"image_url",{{"url",jpeg}}}}
    });
  }
  messages.push_back({{"role", "user"}, {"content", content}});
  if (!model.empty()) {
    if (!scene.empty()) messages.insert(messages.begin(), nlohmann::json{{"role","system"}, {"content","本轮场景：" + scene}});
    if (!persona.empty()) messages.insert(messages.begin(), nlohmann::json{{"role","system"}, {"content",persona}});
    return {{"messages", messages}, {"model", model}, {"stream", true}};
  }
  nlohmann::json body{{"characterId", role}, {"messages", messages}};
  if (!persona.empty()) body["systemPrompt"] = persona;
  if (!scene.empty()) body["scenario"] = scene;
  return body;
}

// Only a complete SSE done event or the explicit JSON reply commits a turn.
class ChatStream {
  using Json = nlohmann::json;
  const std::atomic<bool>& cancelled;
  std::function<void(std::string)> emit;
  std::string buffer, event, payload, answer;
  bool custom;
  size_t received = 0;
  void Piece(const std::string& text) {
    if (cancelled) throw Failure{"cancelled"};
    if (answer.size() + text.size() > 65536 || text.find('\0') != std::string::npos) throw Failure{"failed"};
    if (text.empty()) return;
    answer += text;
    emit(text);
  }
  void Line(std::string line) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    if (line.empty()) {
      if (event == "error") throw Failure{"failed"};
      if (custom) {
        payload.erase(0, payload.find_first_not_of(" \t"));
        payload.erase(payload.find_last_not_of(" \t") + 1);
        if (payload == "[DONE]") ended = true;
        else if (!payload.empty()) {
          auto row = Json::parse(payload);
          auto& choices = row.at("choices");
          if (row.contains("error") || !choices.is_array()) throw Failure{"failed"};
          if (!choices.empty()) {
            auto& chunk = choices.at(0).at("delta");
            if (!chunk.is_object()) throw Failure{"failed"};
            if (chunk.contains("content") && !chunk.at("content").is_null())
              Piece(chunk.at("content").get<std::string>());
          }
        }
      } else {
        if (event == "delta") Piece(Json::parse(payload).at("text").get<std::string>());
        if (event == "done") ended = true;
      }
      event.clear();
      payload.clear();
    } else if (line.compare(0, 6, "event:") == 0) {
      event = line.substr(6);
      event.erase(0, event.find_first_not_of(" \t"));
      event.erase(event.find_last_not_of(" \t") + 1);
    } else if (line.compare(0, 5, "data:") == 0) {
      if (!payload.empty()) payload += "\n";
      payload += line.substr(5);
    }
  }
 public:
  bool sse = false, ended = false;
  ChatStream(const std::atomic<bool>& stop, const std::function<void(std::string)>& delta, bool external = false)
      : cancelled(stop), emit(delta), custom(external) {}
  void Check() const { if (cancelled) throw Failure{"cancelled"}; }
  void Feed(const char* data, size_t bytes) {
    Check();
    if ((received += bytes) > 1024 * 1024) throw Failure{"failed"};
    buffer.append(data, bytes);
    if (!sse) return;
    size_t start = 0;
    while (!ended) {
      auto index = buffer.find('\n', start);
      if (index == std::string::npos) break;
      Line(buffer.substr(start, index - start));
      start = index + 1;
    }
    buffer.erase(0, start);
  }
  std::string Finish() {
    Check();
    if (!sse) {
      auto row = Json::parse(buffer);
      if (row.contains("error")) throw Failure{"failed"};
      Piece((custom ? row.at("choices").at(0).at("message").at("content") : row.at("reply")).get<std::string>());
    }
    else if (!ended) {
      Line(buffer);
      if (!ended) Line("");
      if (!ended) throw Failure{"failed"};
    }
    if (answer.find_first_not_of(" \t\r\n") == std::string::npos) throw Failure{"failed"};
    return answer;
  }
};
}  // namespace phub::local
