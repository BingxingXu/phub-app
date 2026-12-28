#pragma once
#include <cstdint>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

// The Lynx helper has no speech runtime. It resolves the host's ID from
// these same pins without accepting paths or digest values over IPC.
namespace phub::catalog {
struct Pin {
  std::string id, name, title;
  int projector;
  int64_t bytes;
  std::string digest, url;
};
using Pins = std::vector<Pin>;

inline Pins Builtin() {
  Pins result;
  auto AddWeight = [&](const char* id, const char* name, const char* label, int projector,
                       int64_t bytes, const char* digest, const char* url) {
    result.push_back({id,name,label,projector,bytes,digest,url});
  };
#include "weights.inc"
  return result;
}

// CompanionUpdates.kt accepts an append-only list of text-only Qwen versions.
// Build both file names and origins here; the remote document cannot supply them.
inline Pins Companions(const std::string& text) {
  auto Require = [](bool ok) { if (!ok) throw std::invalid_argument("invalid companion"); };
  Require(!text.empty() && text.size() <= 32768);
  std::istringstream rows(text);
  rows.imbue(std::locale::classic());
  int previous = 3;
  Pins result;
  const std::string origin = "https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve/";
  for (std::string line; std::getline(rows,line);) {
    std::istringstream row(line);
    row.imbue(std::locale::classic());
    int version;
    int64_t bytes;
    std::string revision, digest, trailing;
    Require(static_cast<bool>(row >> version >> bytes >> revision >> digest) && !(row >> trailing));
    Require(result.size() < 100 && version > previous && version <= 9999);
    Require(bytes >= 400000000 && bytes <= 800000000 && revision.size() == 40 && digest.size() == 64);
    Require((revision+digest).find_first_not_of("0123456789abcdef") == std::string::npos);
    const auto number = std::to_string(version);
    const auto name = "phub-qwen35-08b-v" + number + "-Q4_K_M";
    result.push_back({"phub-v"+number,name,"PHub 陪玩 V"+number,
        -1,bytes,digest,origin+revision+"/"+name+".gguf"});
    previous = version;
  }
  Require(!result.empty());
  return result;
}

} // namespace phub::catalog
