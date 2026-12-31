#pragma once
#include "../helpers/business/video_plan.h"
#include <array>
#include <cassert>
#include "media_publish.h"
#include <filesystem>
#include <fstream>
#include <random>
#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif
// Exercise the exact on-disk journal used by the Windows host. These tests
// supply only local temporary bytes, never a model or network destination.
#include "../../native/voice/analysis_cache.inc"

static void CheckAnalysisPlan() {
  using namespace phub::video;
  using namespace phub::video::wire;
  namespace fs=std::filesystem;
  int refused=0;
  auto deny=[&](auto run) {
    try { run(); assert(false); } catch (const phub::media::Denied&) { ++refused; }
  };
  const std::string a(64,'a'),b(64,'b');
  const Hook notes{a,"local",{{"producer","local.cues"},{"apiVersion",2},
      {"inputs",Json::array({"dialogue"})},{"audio",false}}};
  const Hook sound{b,"local",{{"producer","local.sound"},{"audio",true}}};
  const std::vector<Hook> hooks{notes,sound};
  const List selected{V("local.cues"),V(lightId),V(audioId),V("local.sound")};
  const Map digests{{V("local.cues"),V(a)},{V("local.sound"),V(b)}};
  const Map request{{V("selected"),V(selected)},{V("selectedDigests"),V(digests)},{V("restart"),V(false)}};
  auto plan=Selection::Read(request,hooks);
  assert(plan.resume && !plan.prepare && plan.frames && plan.sound && plan.external.size()==2);
  auto raw=LocalPlan(plan.frames,plan.sound,plan.external);
  assert(raw=="1"+std::string(brightnessId)+a+b);
  assert(!ReuseScores(notes) && !ReuseScores(sound));
  assert(ReuseScores(Hook{a,"legacy",{{"audio",false}}}));
  Map reuse{{V("selected"),V(List{V("local.sound")})},
            {V("selectedDigests"),V(Map{{V("local.sound"),V(b)}})},{V("reuseAudio"),V(true)}};
  auto replay=Selection::Read(reuse,hooks);
  assert(replay.reuseAudio && !replay.sound && replay.external==std::set<std::string>{b});
  auto savedReuse=LocalPlan(replay.frames,replay.sound,replay.external);
  assert(savedReuse=="0"+b);
  auto pinnedReuse=reuse;
  pinnedReuse[V("restart")]=V(false);
  assert(Selection::Read(pinnedReuse,hooks).resume);
  auto noGrant=reuse;
  noGrant.erase(V("reuseAudio"));
  deny([&]{Selection::Read(noGrant,hooks);});
  for (auto invalid:{V(false),V(),V("true"),V(1),V(0.0)}) {
    auto bad=reuse;
    bad[V("reuseAudio")]=invalid;
    deny([&]{Selection::Read(bad,hooks);});
  }
  auto conflict=request;
  conflict[V("reuseAudio")]=V(true);
  deny([&]{Selection::Read(conflict,hooks);});
  conflict[V("reuseAudio")]=V(false);
  assert(Selection::Read(conflict,hooks).sound);
  for (const List& ids:{List{V(lightId)},List{V("local.cues")},List{V(audioId)}})
    deny([&]{Selection::Read({{V("selected"),V(ids)},{V("reuseAudio"),V(true)}},hooks);});
  Json prior={{"duration",20000},{"values",Json::array()},{"eventSlot",1},{"fingerprint","clip:split"},
              {"audioCurves",std::vector<std::vector<double>>(3,std::vector<double>(40,0.6))}};
  auto checked=ParseTrace(prior.dump(),"clip:split");
  VerifyAudio(checked,"clip:split","saved","saved",20000);
  deny([&]{VerifyAudio(checked,"clip:other","saved","saved");});
  deny([&]{VerifyAudio(checked,"clip:split","saved","changed");});
  deny([&]{VerifyAudio(checked,"clip:split","saved","saved",19999);});
  deny([&]{VerifyAudio(Json{},"clip:split","saved","saved");});
  deny([&]{VerifyAudio(checked,"clip:split","","");});
  for (int change=0;change<5;++change) {
    auto bad=prior;
    auto& curves=bad["audioCurves"];
    if (change==0) curves.erase(1);
    if (change==1) curves[2].erase(39);
    if (change==2) curves[0][0]=1.2;
    if (change==3) curves[1][0]=false;
    if (change==4) bad.erase("fingerprint");
    deny([&]{VerifyAudio(bad,"clip:split","saved","saved");});
    auto parsed=ParseTrace(bad.dump(),"clip:split");
    if (change<4) assert(parsed.is_null());
    else {
      assert(Tracks(Json{},parsed).size()==3);
      Json rerun={{"duration",20000},{"fingerprint","clip:split"},{"values",Json::array({0.1})}};
      MergeOutputs(rerun,parsed,true,false);
      assert(!ReusableAudio(ParseTrace(rerun.dump(),"clip:split"),"clip:split"));
      assert(rerun.at("audioCurves")==curves && rerun.at("eventSlot")==1);
    }
  }
  const auto pending=AnalysisJournal(savedReuse);
  assert(!pending.count(V("reuseAudio")) && !PlanField<bool>(pending,"sound"));
  assert(std::get<std::string>(PlanField<List>(pending,"plugins").at(0))==b);
  assert(!CanRestore(savedReuse,hooks,false,false) && CanRestore(savedReuse,hooks,false,true));
  assert(!AnalysisJournal(raw).count(V("reuseAudio")));
  assert(!CanRestore(LocalPlan(false,false,{a,b}),hooks,false,true));
  assert(CanRestore(LocalPlan(false,false,{a,b}),hooks,true,true));
  // Historical clients omit selectedDigests and may select digest aliases.
  Map legacy{{V("selected"),V(List{V(a),V(brightnessId)})}};
  auto unpinned=Selection::Read(legacy,hooks);
  assert(!unpinned.resume && unpinned.frames && unpinned.external.count(a));
  legacy[V("selectedDigests")]=V(Map{{V("local.cues"),V(a)}});
  assert(Selection::Read(legacy,hooks).external.count(a));
  auto rejectField=[&](const char* name,V value) {
    auto copy=request;
    copy[V(name)]=std::move(value);
    deny([&]{Selection::Read(copy,hooks);});
  };
  for (auto value:{V(),V("false"),V(0),V(1.0)}) rejectField("restart",value);
  for (auto field:{"destination","asrDir","jobId"}) rejectField(field,V(""));
  for (const List& ids:{List{},List{V(prepId)},List{V("local.sound")},List{V(9)},
       List{V("local.cues"),V(a)},List{V(lightId),V(brightnessId)},List{V(audioId),V(audioId)}})
    deny([&]{Selection::Read({{V("selected"),V(ids)},{V("restart"),V(false)}},hooks);});
  assert(Selection::Read({{V("selected"),V(List{V(prepId)})}},hooks).prepare);
  for (auto invalid:{V(),V("digest"),V(List{}),V(Map{}),V(Map{{V("local.cues"),V(a)}})})
    rejectField("selectedDigests",invalid);
  for (const auto& key:{"local.cues","local.sound","builtin.audio","unknown"}) {
    auto changed=digests;
    changed[V(key)]=V(std::string(64,'f'));
    rejectField("selectedDigests",V(changed));
  }
  auto badType=digests;
  badType[V("local.cues")]=V(1);
  rejectField("selectedDigests",V(badType));
  auto replaced=hooks;
  replaced[0].id=std::string(64,'c');
  deny([&]{Selection::Read(request,replaced);});
  const auto first=BeginJob("clip",false,false,true,true,false);
  assert(!first.empty() && first!=BeginJob("clip",false,true,true,false,true));
  bool busy=false;
  try { BeginJob("clip",true,false,true,false,false); } catch (const phub::media::Denied&) { busy=true; }
  assert(busy);
  Map cancel{{V("jobId"),V("fresh")}};
  CheckJob(cancel,"clip","clip","fresh",true);
  deny([&]{CheckJob(cancel,"clip","clip","next",true);});
  deny([&]{CheckJob(cancel,"clip","other","fresh",true);});
  deny([&]{CheckJob(cancel,"clip","clip","fresh",false);});
  deny([&]{CheckJob({},"clip","clip","fresh",true);});
  deny([&]{CheckJob({{V("jobId"),V(1)}},"clip","clip","fresh",true);});

  const auto root=fs::temp_directory_path()/("phub-plan-"+std::to_string(std::random_device{}()));
  assert(fs::create_directory(root));
  auto video=(root/"video").u8string(),audio=(root/"audio").u8string();
  std::ofstream(root/"video")<<"test-video";
  std::ofstream(root/"audio")<<"test-audio";
  const auto event=root/"video.events-1.jsonl";
  std::ofstream(event)<<"unchanged-audio-events";
  // A cancelled reuse job has a zero sound flag and never starts a new
  // classification log. Reopening must validate the dependency again.
  for (int resume:{0,1}) {
    auto job=phub_analysis_open(video.c_str(),audio.c_str(),savedReuse.c_str(),20000,resume);
    assert(job);
    phub_analysis_close(job);
    const auto saved=SavedPlan(video,audio);
    CheckResume(saved,savedReuse,hooks,false,true);
    deny([&]{CheckResume(saved,savedReuse,hooks,false,false);});
    deny([&]{CheckResume(saved,LocalPlan(false,true,{b}),hooks,false);});
    std::string contents;
    std::ifstream(event)>>contents;
    assert(contents=="unchanged-audio-events" && !fs::exists(root/"video.events-0.jsonl"));
  }
  assert(fs::remove(event));
  std::cout<<"Windows audio reuse: verified curves, stale dependencies, explicit restart and retained events passed\n";
  auto verify=[&]{CheckResume(SavedPlan(video,audio),raw,hooks,true);};
  deny(verify);
  auto open=[&](bool resume,int ms) {
    return std::unique_ptr<void,decltype(&phub_analysis_close)>(
      phub_analysis_open(video.c_str(),audio.c_str(),raw.c_str(),ms,resume),phub_analysis_close);
  };
  auto journal=open(false,20000);
  assert(journal && phub_analysis_write(journal.get(),0,0,0.25,""));
  journal.reset();
  verify();
  deny([&]{CheckResume(SavedPlan(video,audio),raw,replaced,true);});
  deny([&]{CheckResume(SavedPlan(video,audio),raw,hooks,false);});
  deny([&]{CheckResume(SavedPlan(video,audio),LocalPlan(true,false,{a,b}),hooks,true);});
  deny([&]{CheckResume(SavedPlan(video,audio),LocalPlan(true,true,{a}),hooks,true);});
  assert(CanRestore(LocalPlan(true,false,{}),{},false) && CanRestore("1",{},false));
  assert(!CanRestore(LocalPlan(false,false,{b}),hooks,true));
  assert(!open(true,11000));
  journal=open(true,20000);
  double value=0;
  char label[241]{};
  assert(journal && phub_analysis_read(journal.get(),0,0,&value,label)==1 && value==0.25);
  journal.reset();
  std::ofstream(root/"audio",std::ios::app)<<"changed";
  deny(verify);
  assert(!open(true,20000));
  journal=open(false,20000);
  assert(journal);
  journal.reset();
  std::ofstream(root/"video",std::ios::app)<<"changed";
  deny(verify);
  for (auto file:{"video.analysis-partial","video","audio"}) assert(fs::remove(root/file));
  assert(fs::remove(root));
  std::cout<<"Windows analysis: real journal, selection and cancellation passed ("<<refused<<" rejections)\n";
}
