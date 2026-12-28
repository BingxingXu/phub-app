#include "../helpers/track_pages.h"
#include <cassert>
#include <fstream>

int main(int argc, char** argv) {
  using phub::video::TrackPages;
  using J = nlohmann::json;
  assert(argc == 2);
  std::ifstream file(argv[1]);
  auto fixture = J::parse(file);
  auto cached = fixture.at("cached");
  auto safe = TrackPages::Sanitize(cached);
  assert(safe == fixture.at("expected"));
  assert(TrackPages::Sanitize(safe) == safe);
  assert(TrackPages::Sanitize(J::array()).empty());
  assert(TrackPages::Sanitize({{"video",{{"title","A title"}}}}).at("video").at("title") == "A title");
  assert(!TrackPages::DisplayText("  //example.invalid/secret"));
  assert(!TrackPages::DisplayText("Access_TOKEN=secret"));
  assert(TrackPages::DisplayText("Opening scene"));
}
