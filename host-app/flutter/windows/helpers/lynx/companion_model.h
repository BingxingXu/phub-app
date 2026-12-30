#pragma once
#include <string>
#include <stdexcept>

namespace phub::lynx_host {
struct CompanionModel {
  std::string engine, cloud, local;
  template<class Local, class Cloud, class Custom>
  auto Generate(Local offline, Cloud hosted, Custom custom) const {
    if (engine == "cloud") return hosted(cloud);
    if (engine == "custom") return custom();
    if (engine == "local") return offline(local);
    throw std::invalid_argument("Unknown chat engine");
  }
};
}
