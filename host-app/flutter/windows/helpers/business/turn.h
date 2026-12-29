#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>
#include <utility>

namespace phub::local {
using ScoreRead = std::function<std::pair<int, int>()>;

struct Photo {
  std::vector<uint8_t> jpeg, rgb;
  int width = 0, height = 0;
};

struct Message {
  std::string role;
  std::string text;
  std::string image{};
};

std::string GameInference(const std::string& path, const std::string& prompt,
                          const std::vector<std::string>& actions, const std::atomic<bool>& cancelled, const std::string& companionStyle = std::string());

std::string RunHosted(const std::string& prompt, const std::atomic<bool>& cancelled,
                      const std::function<std::string()>& model, const std::string& jpeg = {});

// Only trusted native callers may provide a file path. The Windows host pins
// a verified, read-only file handle for the whole synchronous exchange.
std::string Generate(const std::string& path, const std::vector<Message>& context,
                     const std::string& prompt, const std::atomic<bool>& cancelled,
                     const std::function<void(std::string)>& delta,
                     const std::string& persona = std::string(),
                     const std::string& scene = std::string(),
                     const Photo* image = nullptr, const std::string& projector = std::string(),
                     const ScoreRead& read = ScoreRead());
}  // namespace phub::local
