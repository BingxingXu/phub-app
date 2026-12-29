#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../helpers/media/danmaku.h"
#include <cassert>
#include <iostream>
#include <set>

using D=phub::media::Danmaku;
using Json=nlohmann::json;

int main() {
  auto cue=[](Json at,std::string text){return Json{{"atMs",at},{"text",text}};};
  for (auto at:Json::array({-1,86400001,0.0,true,nullptr,"1"}))
    assert(D::Parse(Json::array({cue(at,"a")}).dump()).empty());
  auto sample=Json::array({cue(0,"a"),cue(300,"b"),cue(86400000,"c")});
  assert(D::Parse(sample.dump()).size()==3);
  assert(D::Parse("").empty() && D::Parse("[]").empty() && D::Parse("bad").empty());
  assert(D::Parse(sample.dump()+std::string(32768,' ')).empty());
  sample[2]["atMs"]=1;
  assert(D::Parse(sample.dump()).empty());
  for (const auto* bad:{"","line\nbreak","\x7f","\xc2\x85"})
    assert(D::Parse(Json::array({cue(0,"ok"),cue(0,bad)}).dump()).empty());
  std::string text;
  for (int i=0;i<50;++i) text+="🙂";
  assert(D::Parse(Json::array({cue(0,text)}).dump()).size()==1);
  assert(D::Parse(Json::array({cue(0,text+"! ")}).dump()).empty());
  sample=Json::array();
  for (int i=0;i<64;++i) sample.push_back(cue(1000,"sample"));
  assert(D::Parse(sample.dump()).size()==64);
  sample.push_back(cue(1000,"sample"));
  assert(D::Parse(sample.dump()).empty());

  D clock;
  int measured=0;
  auto measure=[&](const std::string&){ ++measured; return 120; };
  auto batch=D::Batch{{1000,"one"},{1000,"one"},{1000,"two"}};
  clock.Set(batch);
  assert(!clock.Moving());
  clock.Event("play");
  assert(!clock.Frame(999,measure));
  assert(clock.Frame(1000,measure) && measured==2);
  assert(clock.Lines().size()==2 && clock.Lines()[0].lane!=clock.Lines()[1].lane);
  int x=D::width;
  int largest=0;
  for (int i=1;i<=120;++i) {
    if (i%15==0) clock.Set(batch); // Four overlapping updates per second.
    assert(clock.Frame(1000+i*1000/60,measure));
    int next=clock.Lines()[0].x;
    assert(x>next && x-next<=3 && measured==2);
    largest=std::max(largest,x-next);
    x=next;
  }
  assert(x==640);
  clock.Event("pause");
  assert(!clock.Frame(3200,measure) && clock.Lines()[0].x==640);
  clock.Event("play");
  clock.Event("buffering");
  assert(!clock.Frame(3400,measure));
  clock.Event("buffered");
  assert(clock.Frame(3500,measure) && clock.Lines()[0].x==560);
  clock.Event("seeking");
  assert(clock.Lines().empty() && !clock.Frame(30000,measure));
  clock.Event("seeking");
  assert(clock.Frame(1000,measure) && measured==4);
  clock.Set({});
  assert(clock.Lines().empty() && !clock.Moving());
  clock.Set(batch);
  clock.Event("ended");
  assert(!clock.Moving() && clock.Lines().empty());
  clock.Event("play");
  assert(clock.Frame(1000,measure));
  clock.Event("stop");
  assert(!clock.Moving() && clock.Lines().empty());

  D dense;
  dense.Event("play");
  for (int frame=0;frame<3600;++frame) {
    int ms=frame*1000/60;
    if (frame%15==0) {
      D::Batch next;
      for (int at=std::max(0,ms-1000);next.size()<64;at+=50)
        next.emplace_back(at,std::to_string(at));
      dense.Set(std::move(next));
    }
    dense.Frame(ms,measure);
    std::set<int64_t> visible;
    assert(dense.Lines().size()<=32);
    for (const auto& a:dense.Lines()) {
      assert(a.cue.first<=ms && visible.insert(a.cue.first).second);
      for (const auto& b:dense.Lines())
        if (a.lane==b.lane && a.cue!=b.cue) assert(std::abs(a.x-b.x)>=a.width+24);
    }
  }
  phub::media::PlaybackCycle cycle;
  assert(!cycle.End());
  cycle.Play();
  assert(cycle.End() && !cycle.End());
  cycle.Play();
  assert(cycle.End());
  cycle={}; // Source replacement, detach or stop.
  assert(!cycle.End());
  std::cout<<"Windows danmaku: 3600 dense frames; 120/120 distinct positions, max step "
           <<largest<<" px; natural end once per play\n";
}
