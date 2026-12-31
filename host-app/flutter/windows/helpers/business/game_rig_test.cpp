#include "game_rig.h"
#include "cloud_chat.h"
#include <cassert>
#include <iostream>

// The remote callback test links the real Rust runtime, without a GGUF.
// Neither admission nor a remote turn may request the local function table.
extern "C" const phub::LlamaApi* phub_llama_v2() { assert(false); return nullptr; }

static void CheckProvider(bool cloud) {
  std::atomic<bool> cancelled{false};
  phub::local::GameProvider provider(cancelled,cloud);
  auto fails=[&](auto action,const std::string& expected={}) {
    try { action(); assert(false); }
    catch (phub::local::Failure error) { assert(expected.empty() || expected==error.code); }
  };
  const auto body=provider.Body("game-model","persona","event");
  assert(body.at("model")=="game-model" && body.at("stream")==true && body.at("messages").size()==2);
  assert(body.at("messages").front().at("content")=="persona");
  assert(body.at("messages").back().at("content")=="event");
  fails([&]{ provider.Body("game-model","persona","/score"); },"invalid");
  const std::string chunks="data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n";
  assert(provider.Response(200,chunks+"data: [DONE]\n\n")=="你好");
  fails([&]{ provider.Response(200,chunks); },"incomplete_stream");
  assert(provider.Response(200,R"({"choices":[{"message":{"content":"answer"}}]})")=="answer");
  fails([&]{ provider.Response(429,""); },"rate_limited");
  const std::string url="https://chat.example/v1/chat/completions";
  provider.Bind(url,"game-model");
  assert(!provider.Refresh(200));
  fails([&]{ provider.Refresh(429); },"rate_limited");
  if (cloud) {
    assert(provider.Refresh(401));
    fails([&]{ provider.Bind(url,"another"); },"cancelled");
    fails([&]{ provider.Bind("https://different.example/v1","game-model"); },"cancelled");
    provider.Bind(url,"game-model");
    fails([&]{ provider.Refresh(401); },"unauthorized");
  } else {
    fails([&]{ provider.Refresh(401); },"unauthorized");
  }
  cancelled=true;
  fails([&]{ provider.Body("game-model","persona","event"); },"cancelled");
  fails([&]{ provider.Response(200,chunks); },"cancelled");
}

int main() {
  CheckProvider(false);
  CheckProvider(true);
  using phub::local::GameRig;
  using J = GameRig::Json;
  phub::local::GamePolicy policy;
  uint64_t ticket=0, deadline=0;
  assert(policy.Begin(100,false,false,false,20000,ticket,deadline)=="inactive");
  assert(policy.Begin(100,true,true,false,20000,ticket,deadline)=="busy");
  assert(policy.Begin(100,true,false,false,20000,ticket,deadline)=="accepted");
  assert(ticket && deadline==20100);
  auto first=ticket;
  assert(policy.Begin(101,true,false,true,60000,ticket,deadline)=="busy");
  policy.Cancel();
  assert(policy.Begin(101,true,false,false,20000,ticket,deadline)=="rate_limited");
  assert(policy.Begin(101,true,false,true,60000,ticket,deadline)=="accepted");
  assert(ticket!=first && deadline==60101);
  assert(!policy.Finish(first,102,true) && policy.Finish(ticket,102,true));
  assert(!policy.Finish(ticket,103,true));
  assert(policy.Begin(104,true,false,true,1000,ticket,deadline)=="accepted");
  assert(!policy.Finish(ticket,deadline,true));
  assert(policy.Begin(2000,true,false,true,1000,ticket,deadline)=="accepted");
  assert(!policy.Finish(ticket,2001,false) && !policy.Finish(ticket,2002,true));
  assert(policy.Begin(8100,true,false,false,20000,ticket,deadline)=="accepted");
  assert(policy.Finish(ticket,8101,true));

  phub::local::GamePolicy publication;
  J state{{"seq",1},{"paused",false},{"observation","go"},
          {"actions",J::array({{{"id","east"},{"label","向东"}}})}};
  assert(publication.Publish(state).at("observation")=="go");
  assert(publication.Arm()==3000);
  state["seq"]=2;
  state["paused"]=true;
  assert(publication.Publish(state).is_object());
  assert(!publication.Consume(1,"east",true));
  const auto command=J::parse(publication.Commit(2,"east",true));
  assert(command.at("type")=="act" && command.at("seq")==2 && command.at("id")=="east");
  assert(publication.Commit(2,"east",true).empty());
  state["seq"]=3;
  state["paused"]=false;
  assert(publication.Publish(state).is_object());
  state["seq"]=4;
  state["paused"]=true;
  assert(publication.Publish(state).is_object());
  publication.Resume();
  assert(!publication.Consume(4,"east",true));

  std::atomic<bool> cancelled{false};
  J request{{"op","turn"},{"engine","custom"},{"task","companion"},{"name","阿白"},
            {"event","上岸"},{"context",{{"score",4}}}};
  int calls=0;
  GameRig reply{cancelled,[&](const std::string& system,const std::string& input) {
    ++calls;
    assert(system.find("阿白")!=system.npos && J::parse(input).at("context").at("score")==4);
    // Real calls enter the provider from inside the active Rig callback.
    phub::local::GameProvider provider(cancelled,false);
    const auto body=provider.Body("game-model",system,input);
    assert(body.at("messages").back().at("content")==input);
    return provider.Response(200,R"({"choices":[{"message":{"content":"稳稳落地。"}}]})");
  }};
  assert(reply.Run(request)=="稳稳落地。" && calls==1);
  request["task"]="decision";
  request["actions"]=J::array({{{"id","left"},{"label","向左"}},{{"id","right"},{"label","向右"}}});
  GameRig choice{cancelled,[&](const std::string&,const std::string& input) {
    const auto actions=J::parse(input).at("actions");
    assert(actions.at(1).at("label")=="向右" && actions.at(1).at("id")==2);
    return "2";
  }};
  assert(choice.Run(request)=="right");
  for (const auto* invalid : {"right","3","02",""}) {
    GameRig bad{cancelled,[&](const std::string&,const std::string&) { return invalid; }};
    try { bad.Run(request); assert(false); } catch (phub::local::Failure) {}
  }
  GameRig stop{cancelled,[&](const std::string&,const std::string&) { cancelled=true; return "1"; }};
  try { stop.Run(request); assert(false); }
  catch (phub::local::Failure e) { assert(std::string(e.code)=="cancelled"); }
  std::cout<<"Rig game session, publication, cloud/custom providers, action mapping and cancellation passed\n";
}
