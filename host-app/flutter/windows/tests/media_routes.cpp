#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../helpers/video_record.h"
#include "../helpers/track_pages.h"
#include <cassert>
using namespace phub::video;
int main() {
  // One track does not require a placeholder for the other track.
  using J=nlohmann::json;
  TrackPages pages;
  auto meta=J::parse(R"({"status":{"video":"ready"},"video":{"episode":"one"},"trackSegments":{"subtitles":2}})");
  const auto end=J::parse(R"({"episode":"one","next":0,"rows":[]})");
  assert(pages.Start(meta,"one",true) && pages.Arguments()["kind"]=="subtitles");
  assert(pages.Append(end) && pages.Arguments()["segment"]==2);
  assert(pages.Append(end) && !pages.Pending());
  meta["trackSegments"]=J::parse(R"({"subtitles":"1","danmaku":1})");
  assert(pages.Start(meta,"one",true) && pages.Arguments()["kind"]=="danmaku");
  assert(pages.Append(end) && !pages.Pending());
  meta["trackSegments"]=J::parse(R"({"subtitles":0,"danmaku":241})");
  assert(pages.Start(meta,"one",true) && !pages.Pending());
  Record a{}, b{};
  a.candidate=1;
  b.candidate=2;
  b.query.id=3;
  std::vector<Record*> live{&a,&b};
  assert(Route(live,"inspect",Key(2))==&b);
  assert(Route(live,"inspection",Key(3))==&b);
  assert(!Route(live,"download",Key(3)));
  a.candidate=2;
  assert(!Route(live,"download",Key(2)));
  a.candidate=1;
  auto* selected=Route(live,"downloadUnmetered",Key(2));
  assert(selected==&b && Command(*selected,"downloadUnmetered",Key(2)));
  assert(b.jobs[0].unmetered && a.jobs[0].state==idle);
  assert(!Route(live,"download",Key(2)));
  assert(Route(live,"pause",Key(2))==&b);
  assert(!Route({&a},"pause",Key(2)));
  a.jobs[0]=b.jobs[0];
  assert(!Route(live,"pause",Key(2)));
  assert(!Route(live,"inspection",Key(0)));
}
