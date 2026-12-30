#include "companion_model.h"
#include <cassert>

int main() {
  using phub::lynx_host::CompanionModel;
  auto run = [](const CompanionModel& model) {
    return model.Generate([](const std::string& id) { return "file:" + id; },
                          [](const std::string& id) { return "cloud:" + id; },
                          [] { return std::string("custom"); });
  };
  assert(run({"cloud","chosen",""}) == "cloud:chosen");
  assert(run({"cloud","","cached"}) == "cloud:");
  assert(run({"local","old","qwen"}) == "file:qwen");
  assert(run({"custom","old","cached"}) == "custom");
  try {
    CompanionModel{"custom","old","cached"}.Generate([](auto) { return 1; }, [](auto) { return 2; },
        []() -> int { throw 3; });
    assert(false);
  } catch (int status) { assert(status == 3); }
}
