#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../../../plugins/phub_media/windows/authorized.h"
#include <cassert>
#include <iostream>
#include <limits>
#ifdef PHUB_MEDIA_FLUTTER_CODEC
#include "../helpers/business/video_online.h"
#include "../helpers/business/video_plan.h"
// The Windows SDK's rpcndr.h defines small even with NOMINMAX.
#pragma push_macro("small")
#ifndef small
#define small char
#endif
#include "../helpers/business/video_preview.h"
#pragma pop_macro("small")
#include "media_plan.h"
#include "media_progress.h"
#include <flutter/standard_method_codec.h>
#endif

using namespace phub::video;
using Op=PlaybackOp;
using Json=nlohmann::json;
static Json Decode(const PlaybackReply& result) {
  assert(result.status==PlaybackStatus::success && result.size<=sizeof(result.data));
  return Json::parse(result.data,result.data+result.size);
}
#ifdef PHUB_MEDIA_FLUTTER_CODEC
static void CheckProgress() {
  using namespace phub::video::wire;
  phub::video::test::ProgressFixture f;
  const auto preparing=f.Args(true),analyzing=f.Args(false);
  auto poll=[&](const Map& args,bool prep=true,bool analysis=true) {
    return f.job.Progress("owner",args,prep ? &f.prep : nullptr,analysis ? &f.analysis : nullptr);
  };
  auto check=[&](const std::optional<V>& response,const char* field,V value) {
    assert(response);
    const auto& outer=std::get<Map>(*response);
    assert(outer.size()==1);
    const auto& row=std::get<Map>(outer.at(V("progress")));
    assert(row.size()==3 && Field(row,"id")==f.job.id && Field(row,"jobId")==f.job.token);
    if (auto stage=std::get_if<std::string>(&value)) assert(Field(row,field)==*stage);
    else assert(Number(row,field)==std::get<int32_t>(value));
  };
  assert(!f.job.Progress("other",preparing,&f.prep,&f.analysis));
  assert(!poll({}) && !poll(analyzing) && !poll(preparing,false) && !poll(analyzing,false,false));
  for (const auto& value:{V(),V("stale"),V(true),V(3),V(List{}),V(Map{})})
    assert(!poll({{V("progressOnly"),value}}));
  for (auto field:{"preparing","id","jobId"}) {
    auto bad=preparing;
    auto& hint=std::get<Map>(bad.at(V("progressOnly")));
    hint.erase(V(field));
    assert(!poll(bad));
    for (auto value:{V(),V("stale"),V(""),V(1),V(0.0)}) {
      hint[V(field)]=value;
      assert(!poll(bad));
    }
  }
  f.prep.key="other";
  assert(!poll(preparing));
  f.prep.key=f.job.id;
  assert(!f.prep.calls);
  check(poll(preparing,true,false),"stage",V(f.prep.stage));
  f.prep.stage.clear();
  assert(!poll(preparing));
  f.prep.stage="正在保存";
  check(poll(preparing),"stage",V(f.prep.stage));
  f.prep.completeDuringRead=true;
  assert(!poll(preparing) && !poll(analyzing)); // Full read publishes the preparation.
  for (int percent:{0,37,99}) {
    f.analysis.progress=percent;
    check(poll(analyzing,false),"percent",V(percent));
  }
  f.analysis.key="other";
  assert(!poll(analyzing,false));
  f.analysis.key=f.job.id;
  for (int percent:{-1,100,101}) {
    f.analysis.progress=percent;
    assert(!poll(analyzing,false));
  }
  f.analysis.progress=0;
  f.job.token=std::string(32,'c');
  assert(!poll(analyzing,false));
  check(poll(f.Args(false),false),"percent",V(0));
  auto replacement=f.Args(false);
  f.job={};
  assert(!poll(replacement,false));
  std::cout<<"Analysis polling: active stage/percent, owner, job, phase, completion and cancellation passed\n";
}

static void CheckPreview() {
  using namespace phub::video::wire;
  Json trace={{"duration",60000},{"values",Json::array()}};
  for (int i=0;i<120;++i) trace["values"].push_back(i/120.);
  const auto listing=std::get<Map>(Inspect("listTracks",{},Json{},trace));
  const auto& track=std::get<Map>(std::get<List>(listing.at(V("tracks"))).at(0));
  const auto& source=std::get<Map>(track.at(V("source")));
  assert(Field(source,"digest")==brightnessId && Number(track,"count")==120);
  Map request{{V("producer"),source.at(V("extension"))},{V("trackId"),track.at(V("id"))},
              {V("startMs"),V(0)},{V("endMs"),V(int64_t{60001})},{V("limit"),V(64)}};
  auto page=[&](const Map& args) { return std::get<Map>(Inspect("preview",args,Json{},trace)); };
  auto check=[&](int start,int count,int continuation) {
    const auto response=page(request);
    const auto& entries=std::get<List>(response.at(V("entries")));
    assert(entries.size()==static_cast<size_t>(count));
    for (int i=0;i<count;++i) {
      const auto& row=std::get<Map>(entries.at(i));
      assert(Number(row,"availableAtMs")==500*(start+i));
      assert(Field(std::get<Map>(row.at(V("source"))),"digest")==brightnessId);
    }
    if (continuation) assert(Number(response,"nextOffset")==continuation);
    else assert(!response.count(V("nextOffset")));
  };
  check(1,64,64); // Legacy Dart: implicit offset zero and no digest.
  request[V("digest")]=source.at(V("digest"));
  request[V("offset")]=V(int64_t{64});
  check(65,56,0);
  for (int offset:{120,121,2147483647}) {
    request[V("offset")]=V(offset);
    check(0,0,0);
  }
  request[V("producer")]=V(brightnessId); // digest alias
  request[V("offset")]=V(0);
  request[V("startMs")]=V(10000);
  request[V("endMs")]=V(12000);
  request[V("limit")]=V(2);
  check(20,2,2);
  request[V("offset")]=V(2);
  check(22,2,0);
  request[V("offset")]=V(4);
  check(0,0,0);
  int rejected=0;
  auto reject=[&](const char* key,V invalid) {
    auto args=request;
    args[V(key)]=std::move(invalid);
    try { page(args); assert(false); } catch (const phub::media::Denied&) { ++rejected; }
  };
  for (auto value:{V(),V(false),V(-1),V(1.0),V("0"),V(int64_t{2147483648}),V(INT64_MAX)})
    reject("offset",value);
  for (auto value:{V(),V(true),V(2),V(""),V("wrong")}) reject("digest",value);
  for (auto value:{V(true),V(2.0),V(0),V(65),V(INT64_MAX)}) reject("limit",value);
  reject("startMs",V(12000));
  reject("startMs",V(-1));
  reject("startMs",V(0.0));
  reject("endMs",V(60002));
  reject("endMs",V(INT64_MAX));
  std::cout<<"Windows preview: 120 points (64 + 56), subwindow, digest alias, "
           <<rejected<<" invalid requests rejected\n";
}
#endif
int main() {
  AuthorizedPlayer player;
  auto source=std::string(32,'a');
  auto id=std::string(32,'b');
  bool allowed=true,playing=true;
  int calls=0;
  int64_t position=12345;
  auto offer=[&] {
    player.Offer(source,[&]{if (!allowed) throw 0;},[&](Session& s){
      s.position=position;
      s.duration=67000;
      s.playing=playing;
    },[&](Op op,double value) {
      ++calls;
      if (op==Op::play || op==Op::pause) {
        playing=op==Op::play;
        player.Event(source,playing ? "play" : "pausing");
        if (!playing) player.Event(source,"pause");
      } else if (op==Op::seek) {
        player.Event(source,"seeking");
        position=static_cast<int64_t>(value);
        player.Event(source,"seeked");
      }
    });
  };
  PlaybackRequest req{};
  req.epoch=7;
  auto stale=[&](Op op) {
    req.op=op;
    assert(player.Dispatch(req).status==PlaybackStatus::stale);
  };
  auto run=[&](Op op) {
    req.op=op;
    return Decode(player.Dispatch(req));
  };
  stale(Op::inspect);
  offer();
  auto handle=run(Op::inspect).at("authorizedSourceId").get<std::string>();
  assert(handle.size()==sizeof(req.source));
  std::memcpy(req.source,handle.data(),handle.size());
  std::memcpy(req.session,id.data(),id.size());
  auto initial=run(Op::attach);
  assert(initial["player"]["positionMs"]==position && initial["player"]["playing"]==true && !calls);
  req.generation=1;
  assert(run(Op::pause)["session"]["generation"]==2 && !playing);
  stale(Op::play);
  assert(run(Op::events)["session"]["generation"]==2);
  req.generation=2;
  req.value=60000;
  assert(run(Op::seek)["session"]["generation"]==3 && position==60000);
  stale(Op::pause);
  req.generation=3;
  run(Op::play);
  auto invalid=[&](Op op,double v) {
    req.op=op;
    req.value=v;
    assert(player.Dispatch(req).status==PlaybackStatus::invalid);
  };
  invalid(Op::seek,67001);
  invalid(Op::seek,-1);
  invalid(Op::speed,4.1);
  invalid(Op::volume,std::numeric_limits<double>::quiet_NaN());
  invalid(Op::volume,1.1);
  req.value=0.25;
  run(Op::speed);
  run(Op::volume);
  assert(playing && calls==5);
  for (int i=0;i<48;++i) player.Event(source,i%2 ? "play" : "buffering");
  for (int i=0;i<100;++i) { ++position; player.Event(source,"timeupdate"); }
  auto snapshot=run(Op::events);
  assert(snapshot["events"].size()==32 && snapshot["player"]["positionMs"]==position);
  req.after=snapshot["player"]["seq"];
  assert(run(Op::events)["events"].empty());
  assert(run(Op::detach)["player"]["type"]=="closed" && playing && calls==5);
  stale(Op::pause);
  ++req.epoch; // A -> B -> A cannot reattach an earlier source handle.
  stale(Op::attach);
  assert(run(Op::inspect).at("authorizedSourceId")!=handle);
#ifdef PHUB_MEDIA_FLUTTER_CODEC
  CheckAnalysisPlan();
  CheckProgress();
  CheckPreview();
  using namespace phub::video::wire;
  Online client;
  auto exchange=[&](PlaybackRequest input){ input.epoch=req.epoch; return player.Dispatch(input); };
  auto denied=[](auto action) {
    try { action(); assert(false); } catch (phub::media::Denied&) {}
  };
  Map args;
  Online::Inspect(exchange({}),args);
  for (auto field:{"id","roleId","destination"}) {
    auto bad=args;
    bad[V(field)]=V("invalid");
    denied([&]{client.Open("a",bad,id,exchange);});
  }
  denied([&]{client.Open("a",{{V("authorizedSourceId"),V("https://invalid/")}},id,exchange);});
  auto opened=std::get<Map>(client.Open("a",args,id,exchange));
  Map control{{V("session"),opened.at(V("session"))},{V("op"),V("pause")}};
  denied([&]{client.Action("b","command",control,exchange);});
  denied([&]{client.Action("a","watch",control,exchange);});
  assert(playing && calls==5);
  control[V("after")]=V(0);
  int64_t encoded=0;
  auto& codec=flutter::StandardMethodCodec::GetInstance();
  for (int i=0;i<240;++i) {
    ++position;
    player.Event(source,"timeupdate");
    auto result=client.Action("a","events",control,exchange);
    encoded+=codec.EncodeSuccessEnvelope(&result)->size();
    control[V("after")]=std::get<Map>(std::get<Map>(result).at(V("player"))).at(V("seq"));
  }
  assert(encoded>0 && encoded<100000);
  std::cout<<"240 authorized responses: "<<encoded<<" B\n";
  client.Action("a","close",control,exchange);
  assert(!client.Bound() && playing && calls==5);
  client.Open("a",args,id,exchange);
  source=std::string(32,'d');
  offer();
  denied([&]{client.Action("a","command",control,exchange);});
  denied([&]{client.Open("a",args,id,exchange);});
#endif
  player.Withdraw(std::string(32,'f')); // Detaching a different element has no effect.
  handle=run(Op::inspect).at("authorizedSourceId").get<std::string>();
  std::memcpy(req.source,handle.data(),handle.size());
  run(Op::attach);
  req.generation=1;
  allowed=false;
  stale(Op::pause);
  allowed=true;
  stale(Op::inspect);
  assert(playing && calls==5);
  std::cout<<"Windows authorized playback, stale sessions and detach passed\n";
}
