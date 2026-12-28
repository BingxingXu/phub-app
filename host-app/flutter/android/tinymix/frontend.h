#pragma once
#ifdef __ANDROID__
#include <android/asset_manager.h>
using TinyAssets = AAssetManager *;
#else
#include <filesystem>
using TinyAssets = const std::filesystem::path &;
#endif
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

struct Phones {
  std::vector<int64_t> ids;
  std::vector<int64_t> stress;
};
class Frontend {
public:
  explicit Frontend(TinyAssets assets);
  Phones encode(const std::string &text) const;

private:
  struct Dictionary {
    std::string records;
    std::vector<size_t> starts;
    void load(std::string text);
    std::string lookup(const std::string &key) const;
  };
  Dictionary english, chinese;
  std::string englishWord(const std::string &word) const;
  std::unordered_map<std::string, int64_t> ids;
  std::unordered_map<std::string, std::string> terms;
};
