#pragma once
#include "../../../native/rig-runtime/rig.h"
#include <filesystem>
#include <fstream>
#include <random>
#include <stdexcept>

// Exercise the real Rust merge and atomic publisher on a private test trace.
namespace phub::video {
inline void MergeOutputs(Json& trace,const Json& existing,bool frames,bool sound) {
  namespace fs=std::filesystem;
  auto dir=fs::temp_directory_path()/("phub-trace-"+std::to_string(std::random_device{}()));
  if (!fs::create_directory(dir)) throw std::runtime_error("temporary trace");
  const auto path=dir/"clip.brightness";
  auto request=Json{{"action","trace"},{"path",path.u8string()},{"new",trace},{"old",existing},
                    {"sound",sound},{"frames",frames}}.dump();
  if (!phub_video_output(reinterpret_cast<const uint8_t*>(request.data()),request.size(),nullptr,nullptr))
    throw std::runtime_error("publish failed");
  std::ifstream(path)>>trace;
  fs::remove(path);
  fs::remove(dir);
}
}
