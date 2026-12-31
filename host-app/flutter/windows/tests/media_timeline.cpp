#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../../../plugins/phub_media/windows/timeline.h"
#include "../../../plugins/phub_media/windows/session.h"
#ifdef PHUB_VIDEO_HOOKS
#include "video_hooks.h"
#endif
#include <cassert>
#include "media_publish.h"
#include <iostream>

using namespace phub::video;

#ifdef PHUB_VIDEO_HOOKS
static void Sandbox(const Json& notes) {
  // Real shared Rust ABI, Wasm interpreter and JS. The second window sees
  // completed speech, but no future summary, raw frame, or model credentials.
  const std::string source=R"(// {"apiVersion":2,"id":"test.key","name":"key","version":"1","intervalMs":5000,"hook":"tracks.analyze","permissions":["video.tracks.read"],"inputs":["dialogue","scene.description"],"output":{"id":"key","kind":"event","name":"key"}}
export function createService() {
  return {methods:{analyze(p) {
    if (p.frame || p.audio || p.secret || p.tracks.length>1) throw Error();
    const row=p.tracks[0];
    if (!row) return {};
    if (row.endMs>p.endMs || row.availableAtMs>p.endMs ||
        row.source.extension!=="builtin.preparation") throw Error();
    return {text:row.text};
  }}};
})";
  uint8_t out[2048];
  auto data=reinterpret_cast<const uint8_t*>(source.data());
  auto size=phub_hook_describe(data,source.size(),out,sizeof(out));
  assert(size>0);
  auto info=Json::parse(out,out+size);
  assert(info.at("producer")=="test.key" && info.at("digest")==info.at("id"));
  auto digest=info.at("digest").get<std::string>();
  auto worker=phub_hook_open(data,source.size(),digest.c_str());
  assert(worker);
  auto run=[&](Json window) {
    const auto input=BoundedWindow(window);
    return phub_hook_analyze(worker,reinterpret_cast<const uint8_t*>(input.data()),input.size(),out,sizeof(out));
  };
  size=run(WindowInput(info,notes,0,5000,30000));
  assert(size && Json::parse(out,out+size)["text"]=="");
  auto scene=WindowInput(info,notes,6000,11000,30000);
  assert(scene.at("tracks").at(0).at("endMs")==11000);
  size=run(scene);
  assert(size && Json::parse(out,out+size)["text"]=="room");
  auto preview=Tracks(notes,Json{}).at(1).Page(6000,11000,0,1);
  assert(preview["entries"][0]["endMs"]==14500);
  auto window=WindowInput(info,notes,10000,15000,30000);
  size=run(window);
  assert(size && Json::parse(out,out+size)["text"]=="key");
  window["tracks"][0]["availableAtMs"]=16000;
  assert(!run(window));
  phub_hook_close(worker);
}

static void AudioReuse() {
  // This target links only the JS runtime. No speech model or audio decoder
  // is available: all scores must come from the prior trace.
  const std::string source=R"(// {"apiVersion":2,"id":"test.sound","name":"sound","version":"1","intervalMs":3000,"hook":"audio.ready","permissions":["video.audio.read"],"output":{"id":"level","kind":"curve","name":"level"}}
export function createService() {
  return {methods:{analyze(p) {
    if (p.frame || p.tracks || Object.keys(p.audio).length!==3 ||
        p.audio.activity!==0.125 || p.audio.whisper!==0.25) throw Error();
    return {value:p.audio.voice};
  }}};
})";
  uint8_t out[2048];
  const auto data=reinterpret_cast<const uint8_t*>(source.data());
  auto size=phub_hook_describe(data,source.size(),out,sizeof(out));
  assert(size);
  auto info=Json::parse(out,out+size);
  const auto digest=info.at("digest").get<std::string>();
  auto worker=phub_hook_open(data,source.size(),digest.c_str());
  assert(worker && info.at("audio")==true);
  Json stored={{"duration",6000},{"values",Json::array({0.25})},{"eventSlot",1},{"fingerprint","clip:split"},
               {"audioCurves",Json::array({std::vector<double>(12,0.125),std::vector<double>(12,0.5),
                                           std::vector<double>(12,0.25)})}};
  stored["audioCurves"][1][1]=0.75;
  auto prior=ParseTrace(stored.dump(),"clip:split");
  assert(ReusableAudio(prior,"clip:split"));
  Json values=Json::array();
  for (int end:{3000,6000}) {
    auto request=WindowInput(info,Json{},end-3000,end,6000);
    request["audio"]=AudioInput(prior,end);
    const auto input=BoundedWindow(request);
    size=phub_hook_analyze(worker,reinterpret_cast<const uint8_t*>(input.data()),input.size(),out,sizeof(out));
    assert(size);
    values.push_back(Json::parse(out,out+size).at("value"));
  }
  phub_hook_close(worker);
  assert(values==Json::array({0.75,0.5}));
  Json result={{"duration",6000},{"values",Json::array()},{"fingerprint","clip:split"}};
  result["extensions"].push_back({{"id",digest},{"producer","test.sound"},{"name","sound"},{"version","1"},
                                  {"output",info.at("output")},{"values",values}});
  MergeOutputs(result,prior,false,false);
  const auto reloaded=ParseTrace(result.dump(),"clip:split");
  assert(ReusableAudio(reloaded,"clip:split") && reloaded.at("extensions").at(0).at("values")==values);
  for (auto key:{"values","eventSlot","audioCurves"}) assert(reloaded.at(key)==stored.at(key));
  std::cout<<"Rust/Wasm audio.ready: reused 3 curves without speech runtime, original curves and event slot retained\n";
}
#endif

static void CheckWindows() {
  Json notes;
  for (int i=0;i<32;++i) notes["dialogue"].push_back(Json::array({i*10,i*10+10,std::to_string(i)}));
  notes["narration"]=Json::array({Json::array({10,500,"room"})});
  auto rows=Inputs(notes,Json::array({"dialogue","scene.description"}),0,320);
  assert(rows.size()==16 && rows.front()["text"]=="0" && rows.back()["text"]=="14");
  assert(rows[1]["text"]=="room" && rows[1]["endMs"]==320 && notes["narration"][0][1]==500);
  auto recent=Query(Tracks(notes,Json{}),0,321,3,true);
  assert(recent[0]["text"]=="29" && recent[2]["text"]=="31");
  Json trace={{"duration",60000},{"values",Json::array()},
              {"audioCurves",std::vector<std::vector<double>>(3,std::vector<double>(120,0.5))}};
  auto tracks=Tracks(Json{},trace);
  const auto& audio=tracks.front();
  assert(audio.Page(0,2500,0,64).at("entries").empty());
  assert(audio.At(0)["availableAtMs"]==2500 && audio.At(0)["endMs"]==500);
  // At the media end the delayed last five scores share an availability
  // timestamp. Seek by row count, not by incrementing the timestamp.
  auto first=audio.Page(60000,60001,0,2);
  assert(first["nextOffset"]==2 && first["entries"][0]["startMs"]==57500);
  auto tail=audio.Page(60000,60001,2,3);
  assert(!tail.contains("nextOffset") && tail["entries"].size()==3);
  assert(tail["entries"][0]["startMs"]==58500 && tail["entries"][2]["startMs"]==59500);
  assert(audio.Page(60000,60001,SIZE_MAX,1).at("entries").empty());
  assert(Query({audio},0,60001,3,true).at(0).at("startMs")==59500);
  for (int ms:{333,500,7001,60000,86400000}) {
    const auto bins=std::clamp(ms/500,1,4096);
    auto samples=Json(std::vector<double>(bins,0.5));
    Track t{audio.spec,audio.source,&samples,ms,nullptr,false,audioDelayMs};
    for (int i=0;i<bins;++i) {
      auto at=t.Available(i);
      assert(CompletedAudioBins(at-1,ms,bins)==t.Lower(at));
      assert(CompletedAudioBins(at,ms,bins)==t.Lower(at+1));
    }
  }
  std::cout<<"Timeline: earliest 16, recent evidence, clipped scenes, stable ties and delayed audio passed\n";
}

int main() {
  CheckWindows();
  Json notes=Json::parse(R"({"dialogue":[[10000,12000,"key"]],"narration":[[10000,14500,"room"]],
      "summaries":[[0,30000,"summary"]]})");
  Json trace=Json::parse(R"({"duration":30000,"values":[0,1,0,1,0,1],
     "extensions":[{"id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
     "producer":"demo.dark","name":"dark","version":"1","output":{"id":"dark","kind":"event","name":"dark"},
     "rows":[[10000,15000,"dark!"]]}]})");
#ifdef PHUB_VIDEO_HOOKS
  Sandbox(notes);
  AudioReuse();
#endif
  assert(ParseTrace(trace.dump(),"current")==trace);
  auto previous=trace;
  previous["eventSlot"]=1;
  previous["audioCurves"]=std::vector<std::vector<double>>(3,std::vector<double>(60,0.3));
  Json rerun={{"duration",30000},{"values",Json::array({0.1,0.2,0.3})}};
  MergeOutputs(rerun,previous,true,false);
  assert(rerun["values"].size()==3 && rerun["eventSlot"]==1 && rerun["audioCurves"]==previous["audioCurves"]);
  assert(rerun["extensions"]==previous["extensions"]);
  auto updated=trace;
  updated["extensions"][0]["id"]=std::string(64,'b');
  updated["extensions"][0]["version"]="2";
  MergeOutputs(updated,previous,false,false);
  assert(updated["extensions"].size()==1 && updated["extensions"][0]["version"]=="2");
  auto invalid=trace;
  invalid["fingerprint"]="other media";
  assert(ParseTrace(invalid.dump(),"current").is_null());
  invalid=trace;
  invalid["extensions"][0]["producer"]=audioId;
  assert(ParseTrace(invalid.dump(),"current").is_null());
  invalid=trace;
  invalid["extensions"][0]["rows"][0][1]=31000;
  assert(ParseTrace(invalid.dump(),"current").is_null());
  auto tracks=Tracks(notes,trace);
  for (const auto& track:tracks) assert(track.Describe()["source"]==track.At(0)["source"]);
  auto local=Tracks(Json{},trace);
  assert(Query(local,10000,15001,12,true).size()==2);
  assert(Query(local,15001,20000,12,true).empty());
  assert(tracks.size()==5);
  auto completed=[&](int at) { return Query(tracks,0,at+1,16); };
  assert(completed(9999).size()==1);
  assert(completed(10000).size()==3);
  assert(completed(11999).size()==3);
  assert(completed(12000).size()==4);
  assert(completed(14999).size()==4);
  assert(completed(15000).size()==6);
  assert(completed(29999).size()==8);
  auto all=completed(30000);
  assert(all.size()==10);
  assert(Query(tracks,30000,30001,16).size()==2);
  assert(Query(tracks,12001,15000,16).empty());
  assert(Query(tracks,0,30001,2).size()==2);
  auto inputs=Inputs(notes,Json::array({"dialogue"}),10000,12000);
  assert(inputs.size()==1 && inputs[0]["track"]=="dialogue");
  assert(Inputs(notes,Json::array({"dialogue"}),12000,13000).empty());
  auto legacy=trace;
  auto& old=legacy["extensions"][0];
  for (auto key:{"producer","output","version","rows"}) old.erase(key);
  old["values"]=Json::array({0.1,0.2});
  old["labels"]={{"1","legacy"}};
  assert(ParseTrace(legacy.dump(),"current")==legacy);
  auto last=Tracks(Json{},legacy).back();
  assert(last.At(1)["label"]=="legacy" && last.At(1)["availableAtMs"]==30000);
  assert(RemoveOutput(trace,"demo.dark") && trace["values"].size()==6);
  assert(!RemoveOutput(trace,"demo.dark"));
  trace["eventSlot"]=1;
  trace["audioCurves"]=std::vector<std::vector<double>>(3,std::vector<double>(60,0.3));
  assert(RemoveOutput(trace,brightnessId) && trace.at("eventSlot")==1);
  assert(ParseTrace(trace.dump(),"current")==trace);
  assert(RemoveOutput(trace,audioId) && !trace.contains("eventSlot") && Tracks(Json{},trace).empty());
  auto bounded=WindowInput(Json{{"inputs",{"dialogue"}},{"apiVersion",2}},notes,10000,15000,30000);
  bounded["frame"]={{"rgb",std::string(96*96*6,'a')},{"width",96},{"height",96}};
  auto row=bounded.at("tracks").at(0);
  row["text"]=std::string(1280,'q');
  bounded["tracks"]=std::vector<Json>(16,row);
  assert(BoundedWindow(bounded).size()<=65000 && bounded.at("tracks").size()<16);
  // Account for escaped text, multibyte characters and the final comma
  // exactly, matching a reference implementation which reserializes the array.
  for (int size:{61000,63000,64900,64980,65000}) {
    Json sample={{"frame",std::string(size,'0')},{"tracks",Json::array()}};
    for (int i=0;i<16;++i)
      sample["tracks"].push_back({{"text",std::string(i*40,'"')+"\n多字节"},{"startMs",i}});
    auto expected=sample;
    while (expected.dump().size()>windowBudget && !expected.at("tracks").empty())
      expected.at("tracks").erase(expected.at("tracks").size()-1);
    assert(BoundedWindow(sample)==expected.dump() && sample==expected);
  }
  Session session("native-handle");
  assert(!session.Valid("wrong",1,true));
  assert(session.Valid("native-handle",1,false));
  session.duration=30000;
  session.Emit("ready");
  session.Emit("playing");
  for (int i=0;i<100;++i) { session.position=i; session.Emit("progress"); }
  assert(session.Read(0)["events"].size()==4);
  assert(session.Read(103)["events"].empty());
  session.Emit("seeked",true);
  assert(!session.Valid("native-handle",1,false) && session.Valid("native-handle",1,true));
  assert(!session.Valid("native-handle",3,true));
  for (int i=0;i<50;++i) session.Emit("watch",true);
  assert(session.Read(0)["events"].size()==32);
  session.Emit("closed",true);
  assert(session.Valid("native-handle",1,true) && !session.Valid("native-handle",53,false));
  std::cout<<"Windows media timeline and session passed\n";
}
