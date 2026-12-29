#ifdef NDEBUG
#undef NDEBUG
#endif
#include "../../../plugins/phub_media/windows/watch_agent.h"
#include "../helpers/business/video_profile.h"
#ifdef PHUB_TEST_RIG
#include "rig.h"
#include <future>
#endif
#include <cassert>
#include <iostream>

using namespace phub::video;
namespace {
void Profile() {
  phub::local::Guest guest;
  phub::local::Card card;
  card.id="test.catalog";
  card.name="Actor";
  card.persona="first-persona";
  guest.InstallCard(card);
  WatchProfile grant(guest.Get(card.id));
  assert(grant.Matches(guest.Get(card.id)));
  guest.ArchiveRole(card.id,guest.Get(card.id).revision);
  card.persona="second-persona";
  guest.InstallCard(card);
  assert(guest.Get(card.id).profile_revision==grant.revision);
  assert(!grant.Matches(guest.Get(card.id)));
  WatchProfile installed(guest.Get(card.id));
  guest.Edit(card.id,guest.Get(card.id).revision,card.name,card.persona,"new greeting");
  assert(!installed.Matches(guest.Get(card.id)));
}

struct Reply : WatchClock::Reply {
  bool Current() const override { return true; }
  void Finish(std::string text) { answer=std::move(text); finished=true; }
};

void DelayedAudio() {
  Json trace={{"duration",60000},{"values",Json::array()},
              {"audioCurves",std::vector<std::vector<double>>(3,std::vector<double>(120,0.9))}};
  for (auto& curve:trace["audioCurves"]) curve[0]=0.1;
  WatchClock clock({{"dialogue",Json::array()},{"narration",Json::array()},{"analysis",std::move(trace)}});
  Json request;
  auto begin=[&](int64_t at,Json input) {
    request=std::move(input);
    auto reply=std::make_shared<Reply>();
    reply->at=at;
    return reply;
  };
  assert(clock.Tick(500,begin).empty() && request.is_null());
  assert(clock.Tick(2499,begin).empty() && request.is_null());
  clock.Tick(2500,begin);
  const auto& rows=request.at("state").at("analysis");
  assert(rows.size()==3);
  for (const auto& row:rows) assert(row.at("availableAtMs")==2500 && row.at("value")==0.1);
  std::cout<<"Watch: no audio before 2500 ms, only completed bins at 2500 ms\n";
}

Json Fixture() {
  return Json::parse(R"({"dialogue":[[10000,12000,"late-dialogue"]],
    "narration":[[11000,14500,"visible-frame"]],"summaries":[[0,30000,"late-summary"]],
    "analysis":{"duration":60000,"values":[],
      "extensions":[{"id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "producer":"test.scene","version":"1","name":"scene",
      "output":{"id":"cue","name":"cue","kind":"event"},"rows":[[10000,15000,"late-event"]]}]}})");
}

Json EvidenceAt(int64_t ms) {
  auto notes=Fixture();
  notes["narration"].insert(notes["narration"].begin(),Json::array({0,2500,"opening-frame"}));
  WatchClock clock(notes);
  Json request;
  clock.Tick(ms,[&](int64_t at,Json input) {
    request=std::move(input);
    auto reply=std::make_shared<Reply>();
    reply->at=at;
    return reply;
  });
  const auto& scene=request.at("evidence").at("narration").at(0);
  assert(scene.at(0)==(ms==0 ? 0 : 11000));
  assert(scene.at(1)==std::min<int64_t>(ms,14500));
  const auto& speech=request.at("evidence").at("dialogue");
  if (ms<12000) assert(speech.empty());
  else assert(speech.size()==1 && speech.at(0)==notes.at("dialogue").at(0));
  // Only this request is bounded. A preview or a subsequent turn can still
  // read the original interval from the immutable timeline.
  auto preview=Tracks(notes,Json{}).at(1).Page(11000,11001,0,1);
  assert(preview.at("entries").at(0).at("endMs")==14500);
  return request;
}

void Rewind() {
  WatchClock clock(Fixture());
  std::shared_ptr<Reply> pending;
  Json input;
  auto begin=[&](int64_t ms,Json row) {
    input=std::move(row);
    pending=std::make_shared<Reply>();
    pending->at=ms;
    return pending;
  };
  assert(clock.Tick(30000,begin).empty() && pending);
  assert(input.dump().find("late-summary")!=std::string::npos);
  pending->Finish("late-answer");
  assert(clock.Tick(30100,begin)=="late-answer");
  // The media clock can jump before a delayed seek notification reaches the UI.
  auto old=pending;
  assert(clock.Tick(11000,begin).empty());
  assert(old!=pending && input.at("history")=="" && input.dump().find("late-")==std::string::npos);
  assert(input.dump().find("visible-frame")!=std::string::npos);
  clock.Cancel(true);
  assert(pending->cancelled);
  clock.Tick(15000,begin);
  assert(input.dump().find("late-event")!=std::string::npos);
  old=pending;
  old->Finish("late-finished");
  assert(clock.Tick(11000,begin).empty() && old->cancelled && pending!=old);
  assert(input.dump().find("late-")==std::string::npos);
  old=pending;
  assert(clock.Tick(10000,begin).empty() && old->cancelled);
  assert(clock.Tick(11000,begin).empty() && pending!=old);
}
#ifdef PHUB_TEST_RIG
// Exercise the production exchange adapter and real Rig agent. Only replace
// the Windows network boundary, never send video data to a remote service.
struct RigTurn final : WatchAgentTurn {
  std::function<std::string(const Json&)> model;
  std::function<bool()> current=[] { return true; };
  bool Current() const override { return !cancelled && current(); }
  std::string Model(const Json& body) override { return model(body); }
};

void AgentEvidence() {
  for (int ms:{0,11000,11999,12000,14501}) {
    auto request=EvidenceAt(ms);
    request["persona"]="viewer";
    RigTurn turn;
    bool dispatched=false;
    turn.model=[&](const Json& model){
      dispatched=true;
      auto messages=model.at("messages").dump();
      assert(messages.find(ms==0 ? "opening-frame" : "visible-frame")!=std::string::npos);
      assert((messages.find("late-dialogue")!=std::string::npos)==(ms>=12000));
      if (ms==0) assert(messages.find("2500")==std::string::npos);
      if (ms<14500) assert(messages.find("14500")==std::string::npos);
      return Json{{"local","SILENT"}}.dump();
    };
    turn.Run(request,phub_rig_run);
    assert(dispatched && turn.finished && !turn.failed);
  }
  std::cout<<"Rig evidence: frame start 0/11000, bounded end, dialogue hidden at 11999 and visible at 12000 ms\n";
}

void Agent() {
  auto clock=std::make_unique<WatchClock>(Fixture());
  std::shared_ptr<RigTurn> turn;
  Json request;
  std::string persona="first-persona";
  int calls=0;
  auto begin=[&](int64_t at,Json input) {
    request=std::move(input);
    request["persona"]=persona;
    turn=std::make_shared<RigTurn>();
    turn->at=at;
    return turn;
  };
  auto inspect=[&](const Json& model,const std::string& text){
    ++calls;
    assert(model.at("stream")==false && model.at("tools").empty() && model.size()==3);
    const auto messages=model.at("messages").dump();
    assert(messages.find(persona)!=std::string::npos);
    if (request.at("state").at("positionMs")==11000) {
      assert(messages.find("late-")==std::string::npos);
      assert(messages.find("visible-frame")!=std::string::npos);
      assert(messages.find("first-persona")==std::string::npos || persona=="first-persona");
    }
    return Json{{"local",text}}.dump();
  };

  assert(clock->Tick(9000,begin).empty() && !turn);
  assert(clock->Tick(30000,begin,33000).empty() && !turn);
  clock->Tick(30000,begin,60000);
  turn->model=[&](const Json& model){
    assert(model.dump().find("late-summary")!=std::string::npos);
    return inspect(model,"late-answer");
  };
  turn->Run(request,phub_rig_run);
  assert(turn->finished && !turn->failed && clock->Tick(30100,begin)=="late-answer");
  assert(clock->Tick(11000,begin).empty());
  turn->model=[&](const Json& model){ return inspect(model,"SILENT"); };
  turn->Run(request,phub_rig_run);
  assert(!turn->failed && clock->Tick(11001,begin).empty());

  // Replace the role while its previous call is still inside the model.
  clock->Cancel(true);
  clock->Tick(11000,begin);
  std::promise<void> started,resume;
  auto gate=resume.get_future();
  auto previous=turn;
  previous->model=[&](const Json& model){
    auto response=inspect(model,"late-cancelled");
    started.set_value();
    gate.wait();
    return response;
  };
  auto worker=std::async(std::launch::async,[previous,request]{previous->Run(request,phub_rig_run);});
  assert(started.get_future().wait_for(std::chrono::seconds(10))==std::future_status::ready);
  clock=std::make_unique<WatchClock>(Fixture());
  assert(previous->cancelled);
  persona="second-persona";
  clock->Tick(11000,begin);
  assert(request.at("history")=="");
  turn->model=[&](const Json& model){return inspect(model,"new-reply");};
  turn->Run(request,phub_rig_run);
  resume.set_value();
  worker.get();
  assert(previous->answer.empty() && previous->finished && !turn->failed);
  assert(clock->Tick(11001,begin)=="new-reply");

  // Revoke the role before dispatch, and again after the response but before
  // the UI can consume it. Neither path may publish the revoked character.
  phub::local::Guest guest;
  phub::local::Card card;
  card.id="test.pending";
  card.name="Actor";
  card.persona=persona;
  guest.InstallCard(card);
  auto check=[&] {
    turn->current=[&,grant=WatchProfile(guest.Get(card.id))] { return grant.Matches(guest.Get(card.id)); };
  };
  clock->Cancel(true);
  clock->Tick(11000,begin);
  check();
  guest.ArchiveRole(card.id,guest.Get(card.id).revision);
  turn->model=[](const Json&)->std::string {std::abort();};
  turn->Run(request,phub_rig_run);
  assert(turn->finished && turn->answer.empty());
  guest.InstallCard(card);
  clock->Cancel(true);
  clock->Tick(11000,begin);
  check();
  turn->model=[&](const Json& model){return inspect(model,"revoked");};
  turn->Run(request,phub_rig_run);
  assert(turn->answer=="revoked");
  guest.ArchiveRole(card.id,guest.Get(card.id).revision);
  card.persona="replacement";
  guest.InstallCard(card);
  assert(clock->Tick(11001,begin)!="revoked");
  assert(calls==5);
  std::cout<<"Rig watch: 5 local model exchanges, rewind, silence, delayed role swap, revocation passed\n";
}
#endif
}  // namespace

int main() {
  Profile();
  DelayedAudio();
  Rewind();
#ifdef PHUB_TEST_RIG
  AgentEvidence();
  Agent();
#else
  for (int ms:{0,11000,11999,12000,14501}) EvidenceAt(ms);
#endif
  std::cout<<"Windows watch rewind and history isolation passed\n";
}
