// This exercises the shared C++ player clock and real Rust/Wasm guest on the
// build host. No Windows decoder, credentials, network or model are involved.
#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../../../plugins/phub_media/windows/watch_clock.h"
#include "../../../plugins/phub_media/windows/session.h"
#ifdef PHUB_MEDIA_FLUTTER_CODEC
#include "../../../plugins/phub_media/windows/codec.h"
#include "media_progress.h"
#include <flutter/standard_method_codec.h>
#endif
#include "video_hooks.h"
#include <cassert>
#include <chrono>
#include <future>
#include <iostream>
#if defined(__APPLE__) || defined(__linux__)
#include <sys/resource.h>
#endif

using namespace phub::video;
using Clock=std::chrono::steady_clock;

namespace {
struct Samples {
  std::vector<int64_t> ns;
  void End(Clock::time_point started) {
    ns.push_back(std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now()-started).count());
  }
  Json Stats() {
    std::sort(ns.begin(),ns.end());
    auto us=[&](size_t pct){ return ns.at((ns.size()*pct+99)/100-1)/1000.0; };
    return {{"count",ns.size()},{"p50_us",us(50)},{"p95_us",us(95)},{"p99_us",us(99)}};
  }
};

struct Reply final : WatchClock::Reply {
  bool valid=true;
  bool Current() const override { return valid; }
  void Finish(std::string text) { answer=std::move(text); finished=true; }
};

#ifdef PHUB_MEDIA_FLUTTER_CODEC
Json AnalysisPolling(bool sdkCadence) {
  using namespace phub::video::wire;
  phub::video::test::ProgressFixture f;
  const auto preparing=f.Args(true),analyzing=f.Args(false);
  // Encode an already constructed, deliberately small full snapshot. This
  // measures the codec and job matcher, not disk, Flutter IPC or the model.
  Json videos=Json::array();
  for (int i=0;i<100;++i) {
    const auto id=i==0 ? f.job.id : std::to_string(1000000000000000LL+i);
    videos.push_back({{"id",id},{"title","视频 · "+id.substr(0,8)},{"local",true},
        {"percent",100},{"tracks",4},{"analysis",true},{"active",false},{"analyzing",false},
        {"watchReady",true},{"audioReusable",true},{"plugins",Json::array({brightnessId})}});
  }
  auto full=Encode({{"mediaVersion",2},{"supportsAnalysisProgress",true},{"videos",videos}});
  auto& current=std::get<Map>(std::get<List>(std::get<Map>(full).at(V("videos"))).front());
  current[V("jobId")]=V(f.job.token);
  auto& codec=flutter::StandardMethodCodec::GetInstance();
  Samples fullTime,compactTime;
  size_t fullBytes=0,mixedBytes=0,maxCompact=0,fullReads=0;
  auto poll=[&](const Map& args,bool prep,bool compact) {
    auto started=Clock::now();
    fullBytes+=codec.EncodeSuccessEnvelope(&full)->size();
    fullTime.End(started);
    started=Clock::now();
    auto result=f.job.Progress("owner",args,prep ? &f.prep : nullptr,&f.analysis);
    assert(result.has_value()==compact);
    auto bytes=codec.EncodeSuccessEnvelope(result ? &*result : &full)->size();
    if (result) {
      compactTime.End(started);
      maxCompact=std::max(maxCompact,bytes);
    } else ++fullReads;
    mixedBytes+=bytes;
  };
  // SDK: full initial read, 120 polls (every tenth is a full read), then
  // completion. Align the preparation handoff with scheduled refresh #60.
  // The upper-bound sample keeps the two original transition/completion reads.
  auto activePoll=[&](int tick,const Map& args,bool prep) {
    if (sdkCadence && tick%10==0) poll({},prep,false);
    else poll(args,prep,true);
  };
  current[V("prep")]=V(Map{{V("stage"),V(f.prep.stage)}});
  if (sdkCadence) poll({},true,false);
  for (int tick=1;tick<60;++tick) activePoll(tick,preparing,true);
  if (!sdkCadence) poll(preparing,true,true);
  f.prep.active=false;
  current[V("prep")]=V(Map{{V("ready"),V(true)}});
  current[V("active")]=current[V("analyzing")]=V(true);
  current[V("percent")]=V(0);
  if (sdkCadence) activePoll(60,analyzing,false);
  else poll(preparing,true,false);
  for (int i=0;i<60;++i) {
    f.analysis.progress=i*99/59;
    current[V("percent")]=V(f.analysis.progress.load());
    activePoll(61+i,analyzing,false);
  }
  current[V("active")]=current[V("analyzing")]=V(false);
  current.erase(V("jobId"));
  f.analysis.progress=100;
  current[V("percent")]=V(100);
  poll(analyzing,false,false);
  assert(fullTime.ns.size()==122 && fullReads==(sdkCadence ? 14u : 2u));
  assert(compactTime.ns.size()==122-fullReads && mixedBytes<fullBytes/(sdkCadence ? 5 : 10));
  return {{"library_size",videos.size()},{"full_reads",fullReads},{"compact_reads",compactTime.ns.size()},
          {"full_only_bytes",fullBytes},
          {"mixed_bytes",mixedBytes},{"max_progress_bytes",maxCompact},
          {"full_encode",fullTime.Stats()},{"match_and_encode",compactTime.Stats()}};
}
#endif

Json StressClock() {
  constexpr int duration=86400000;
  Json notes;
  auto rows=[&](int interval,const char* caption) {
    Json data=Json::array();
    for (int ms=0;ms<duration;ms+=interval)
      data.push_back(Json::array({ms,ms+interval,caption}));
    return data;
  };
  notes["dialogue"]=rows(2000,"对白");
  notes["narration"]=rows(10000,"画面");
  notes["summaries"]=rows(90000,"摘要");
  Json trace={{"duration",duration},{"values",std::vector<double>(8640,0.5)},
    {"audioCurves",std::vector<std::vector<double>>(3,std::vector<double>(4096,0.25))}};
  trace["extensions"].push_back({{"id",std::string(64,'a')},{"name","event"},{"version","1"},
    {"producer","test.events"},{"output",Output("cue","event","cue")},{"rows",rows(8640,"转场")}});
  const auto rawTrace=trace.dump(),rawNotes=notes.dump();
  const auto begin=Clock::now();
  notes=Json::parse(rawNotes);
  trace=ParseTrace(rawTrace,"fixture");
  const auto parseUs=std::chrono::duration_cast<std::chrono::microseconds>(Clock::now()-begin).count();
  assert(trace.is_object());
  size_t count=0;
  for (const auto& t:Tracks(notes,trace)) count+=t.rows->size();
  assert(count==83728);
  notes["analysis"]=std::move(trace);
  WatchClock playback(std::move(notes));
  Samples turns;
  int submitted=0;
  size_t bytes=0,maximum=0;
  for (int ms=2000;ms<=duration;ms+=30000) {
    const auto started=Clock::now();
    auto line=playback.Tick(ms,[&](int64_t now,Json input) {
      turns.End(started);
      ++submitted;
      for (const auto& row:input.at("state").at("analysis")) {
        assert(row.at("availableAtMs")<=now && row.at("availableAtMs")>now-8000);
      }
      for (const auto& row:input.at("evidence").at("dialogue")) assert(row.at(1)<=now);
      for (const auto& row:input.at("evidence").at("narration")) assert(row.at(1)<=now);
      const auto n=input.dump().size();
      bytes+=n;
      maximum=std::max(maximum,n);
      auto turn=std::make_shared<Reply>();
      turn->at=now;
      turn->Finish("");  // Silent, completed on the next tick.
      return turn;
    });
    assert(line.empty());
    playback.Tick(ms+250,[](int64_t,Json)->std::shared_ptr<Reply>{std::abort();});
  }
  assert(submitted==2880);
  Session session(std::string(32,'b'));
  session.duration=duration;
  session.Emit("playing");
  size_t polls=0,pollBytes=0;
#ifdef PHUB_MEDIA_FLUTTER_CODEC
  size_t encodedBytes=0;
  auto& codec=flutter::StandardMethodCodec::GetInstance();
#endif
  auto after=session.Read().at("player").at("seq").get<int64_t>();
  for (int ms=250;ms<=60000;ms+=250) {
    session.position=ms;
    session.Emit("progress");
    auto state=session.Read(after);
    assert(state.at("events").size()==1);
    after=state.at("player").at("seq").get<int64_t>();
    pollBytes+=state.dump().size();
#ifdef PHUB_MEDIA_FLUTTER_CODEC
    auto encoded=wire::Encode(state);
    encodedBytes+=codec.EncodeSuccessEnvelope(&encoded)->size();
#endif
    ++polls;
  }
  Json result={{"duration_ms",duration},{"rows",count},{"fixture_bytes",rawTrace.size()+rawNotes.size()},
          {"parse_us",parseUs},{"turn_input",turns.Stats()},{"mean_evidence_bytes",bytes/submitted},
          {"max_evidence_bytes",maximum},{"polls_60s",polls},{"poll_json_bytes_60s",pollBytes}};
#ifdef PHUB_MEDIA_FLUTTER_CODEC
  result["poll_flutter_response_bytes_60s"]=encodedBytes;
#endif
  return result;
}

Json Cancellation() {
  const auto notes=Json::parse(R"({"dialogue":[[0,2000,"first"],[30000,32000,"second"]],
    "narration":[[0,2000,"scene"]],"analysis":null})");
  auto clock=std::make_unique<WatchClock>(notes);
  std::shared_ptr<Reply> current;
  Json sent;
  auto submit=[&](int64_t at,Json input) {
    sent=std::move(input);
    current=std::make_shared<Reply>();
    current->at=at;
    return current;
  };
  assert(clock->Tick(2000,submit,5000).empty() && !current);
  assert(clock->Tick(2000,submit,5001).empty());
  current->Finish("old character");
  assert(clock->Tick(2100,submit)=="old character");
  clock->Tick(32000,submit);
  assert(sent["history"]=="old character");
  auto old=current;
  std::promise<void> finish;
  auto task=std::async(std::launch::async,[old,signal=finish.get_future()]() mutable {
    signal.wait();
    old->Finish("must never be shown");
  });
  clock->Cancel(true);
  assert(old->cancelled);
  clock->Tick(2000,submit);
  assert(current!=old && sent["history"]=="" && sent["evidence"]["dialogue"].size()==1);
  finish.set_value();
  task.get();
  assert(clock->Tick(2050,submit).empty());
  current->Finish("new answer");
  assert(clock->Tick(2100,submit)=="new answer");
  clock->Tick(32000,submit);
  auto expired=current;
  assert(clock->Tick(44001,submit).empty() && expired->cancelled);
  Samples samples;
  int discarded=0;
  for (int i=0;i<10000;++i) {
    clock->Cancel(true);
    clock->Tick(2000,submit);
    old=current;
    auto started=Clock::now();
    if (i%3==2) clock.reset(); // Close or replace role.
    else clock->Cancel(i%3==1); // Pause or seek.
    samples.End(started);
    assert(old->cancelled);
    old->Finish("stale");
    if (!clock) clock=std::make_unique<WatchClock>(notes);
    assert(clock->Tick(2000,submit).empty() && current!=old && sent["history"]=="");
    ++discarded;
  }
  current->valid=false;
  current->Finish("forbidden");
  assert(clock->Tick(2050,submit)!="forbidden");
  return {{"invalidations",samples.Stats()},{"late_replies_discarded",discarded},
          {"delayed_worker_rejected",true},{"expired_rejected",true},{"revoked_rejected",true}};
}

Json Sandbox() {
  const std::string code=R"(// {"apiVersion":2,"id":"test.limit","name":"limit","version":"1","intervalMs":5000,"hook":"frames.analyze","permissions":["video.frames.read","video.tracks.read"],"inputs":["dialogue"],"output":{"id":"count","kind":"event","name":"count"}}
export function createService() {
  return {methods:{analyze(p) {
    if(p.frame.rgb.length!==55296 || p.tracks.length>16 || p.cookie) throw Error();
    return {text:String(p.tracks.length)};
  }}};
})";
  auto source=reinterpret_cast<const uint8_t*>(code.data());
  uint8_t output[2048];
  size_t n=phub_hook_describe(source,code.size(),output,sizeof(output));
  assert(n);
  auto manifest=Json::parse(output,output+n);
  auto digest=manifest.at("digest").get<std::string>();
  auto open=[&]() {
    return std::unique_ptr<void,decltype(&phub_hook_close)>(
      phub_hook_open(source,code.size(),digest.c_str()),phub_hook_close);
  };
  auto worker=open();
  assert(worker);
  auto invoke=[&](const std::string& data) {
    return phub_hook_analyze(worker.get(),reinterpret_cast<const uint8_t*>(data.data()),
      data.size(),output,sizeof(output));
  };
  std::string text;
  for (int i=0;i<320;++i) text+="语";
  Json notes;
  for (int i=0;i<16;++i) notes["dialogue"].push_back(Json::array({i*300,i*300+300,text}));
  auto params=WindowInput(manifest,notes,0,5000,5000);
  params["frame"]={{"width",96},{"height",96},{"rgb",std::string(96*96*6,'a')}};
  const auto before=params.dump().size();
  assert(before>65536 && params.at("tracks").size()==16);
  Samples pack,guest;
  size_t size=0,rows=0;
  for (int i=0;i<100;++i) {
    auto input=params;
    auto started=Clock::now();
    auto data=BoundedWindow(input);
    pack.End(started);
    size=data.size();
    rows=input.at("tracks").size();
    assert(size<=65000 && rows>0 && rows<16 && input.at("tracks").front()==params.at("tracks").front());
    started=Clock::now();
    n=invoke(data);
    guest.End(started);
    assert(n && Json::parse(output,output+n).at("text")==std::to_string(rows));
  }
  // Additional JSON whitespace is legal and lets us test the exact ABI limit.
  auto small=params;
  for (auto& row:small.at("tracks")) row["text"]="ok";
  auto exact=small.dump();
  exact.resize(65536,' ');
  assert((n=invoke(exact)) && Json::parse(output,output+n).at("text")=="16");
  assert(!invoke(exact+" "));
  worker=open();
  small["tracks"][0]["text"]=text+"x";
  assert(worker && !invoke(small.dump()));
  worker=open();
  small["tracks"][0]["text"]="ok";
  small.at("tracks").push_back(small.at("tracks").at(0));
  assert(worker && !invoke(small.dump()));
  return {{"raw_bytes",before},{"packed_bytes",size},{"tracks_kept",rows},
          {"pack",pack.Stats()},{"quickjs",guest.Stats()},
          {"accepted_bytes",65536},{"rejected_bytes",65537},{"rejected_chars",321},{"rejected_tracks",17}};
}
}  // namespace

int main() {
  Json report;
#ifdef PHUB_MEDIA_FLUTTER_CODEC
  report["analysis_polling"]=AnalysisPolling(true);
  report["analysis_polling_upper_bound"]=AnalysisPolling(false);
#endif
  report["timeline"]=StressClock();
  report["cancel"]=Cancellation();
  report["wasm"]=Sandbox();
#if defined(__APPLE__) || defined(__linux__)
  rusage use{};
  if (!getrusage(RUSAGE_SELF,&use)) {
#if defined(__APPLE__)
    report["peak_rss_bytes"]=use.ru_maxrss;
#else
    report["peak_rss_bytes"]=use.ru_maxrss*1024LL;
#endif
  }
#endif
  std::cout<<report.dump(2)<<std::endl;
}
