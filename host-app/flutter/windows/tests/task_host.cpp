#include "../helpers/business/task_host.h"
#include "../helpers/business/task_download.h"
#include "../helpers/godot_tasks.h"
#include <cassert>
#include <filesystem>
#include <iostream>
using Host=phub::local::TaskHost;
using J=Host::Json;
using namespace std::chrono_literals;

static void Frames() {
  using phub::local::TaskImageUrl;
  const std::string host="0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
  const std::string path="/x.jpg?foo=bar&X-Amz-Signature=abc";
  assert(TaskImageUrl("https://"+host+path) && TaskImageUrl("https://"+host+":443"+path));
  for (const auto& invalid:{"http://"+host+path,"https://user@"+host+path,"https://"+host+":80"+path,
        "https://"+host+".example"+path,"https://"+host+path+"#x","https://"+host+"/x?extraX-Amz-Signature=abc",
        "https://"+host+"@example.org"+path,"https://"+host+path+"\r\nHost: example.org",
        "https://"+host+path+std::string(8192,'x')}) assert(!TaskImageUrl(invalid));
  phub::GodotTasks page;
  assert(!page.Receive(R"(PHUB_RIG {"id":"1","raw":"v3:{}","owner":"x"})"));
  assert(!page.Receive(R"(PHUB_RIG {"id":"x","raw":"authorizeAgent"})"));
  assert(page.Receive(R"(PHUB_RIG {"id":"1","raw":"authorizeAgent"})"));
  assert(page.consent==phub::GodotTasks::Consent::none && page.incoming.front().id=="1");
  page.Respond("1",{{"ok",true},{"granted",true}});
  const auto response=J::parse(page.outgoing.front());
  assert(response.at("type")=="rig_v3" && response.at("id")=="1" && response.at("result").at("granted")==true);
  page.Respond("2",{{"ok",true},{"output",std::string(65536,'x')}});
  assert(J::parse(page.outgoing.back()).at("result").at("error")=="too_large");
}

static void Await(const std::function<bool()>& done) {
  const auto deadline=std::chrono::steady_clock::now()+5s;
  while (!done()) {
    assert(std::chrono::steady_clock::now()<deadline);
    std::this_thread::sleep_for(2ms);
  }
}

int main(int argc,char** argv) {
  assert(argc==2);
  Frames();
  const auto root=std::filesystem::absolute(argv[1]).string();
  std::atomic<int> sent{0},stopped{0};
  Host service(root,[&](const std::string& owner,const J& job,const std::atomic<bool>& cancelled,const Host::Reply& chunk){
    assert(owner=="userA" && job.at("op")=="stream" && job.at("mime")=="application/json");
    assert(job.at("body").is_string() && !job.at("body").empty());
    if (++sent==1) {
      chunk("data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n");
      chunk("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n");
      chunk("data: [DONE]\n\n");
    } else {
      Await([&]{return cancelled.load();});
      ++stopped;
    }
    return J::object();
  },[]{});
  auto request=[&](const J& req,bool active=true,std::string owner="userA",std::string app="test-app",std::string id="page1") {
    J result;
    service.Request(owner,app,id,req.dump(),active,[&](std::string text){result=J::parse(text);});
    Await([&]{service.Drain(); return !result.is_null();});
    return result;
  };
  assert(request({{"op","run"}},false).at("error")=="background");
  assert(request({{"op","pump"},{"cmd","pump"}}).at("ok")==false);
  const J skill{{"op","install"},{"id","demo"},{"owner","userB"},{"cmd","close"},{"instance","page2"},
                {"files",{{"SKILL.md","---\nname: demo\ndescription: test\n---\nAnswer briefly."}}}};
  assert(request(skill).at("ok")==true);
  const J list{{"op","list"}};
  assert(request(list).at("skills").size()==1);
  assert(request(list,true,"userB").at("ok")==false);
  assert(request(list,true,"userB","test-app","page2").at("skills").empty());
  assert(request(list,true,"userA","other","page3").at("skills").empty());
  const J run{{"op","run"},{"skill","demo"},{"prompt","test"},{"stream",true}};
  auto task=request(run).at("task");
  bool done=false;
  Await([&]{
    auto row=request({{"op","poll"},{"task",task}},false);
    for (const auto& event:row.at("events")) {
      if (event.at("type")=="error") std::cerr<<event.dump()<<"\n";
      assert(event.at("type")!="error");
      if (event.at("type")=="done") {
        assert(event.at("text")=="hello");
        done=true;
      }
    }
    return done;
  });
  task=request(run).at("task");
  Await([&]{return sent==2;});
  const auto other=request(run).at("task");
  assert(task!=other);
  Await([&]{return sent==3;}); // Two separate HTTP jobs are now waiting.
  assert(request({{"op","cancel"},{"task",task}},false).at("ok")==true);
  Await([&]{return stopped==1;});
  assert(request({{"op","poll"},{"task",other}},false).at("ok")==true && stopped==1);
  service.Close("page1");
  Await([&]{return stopped==2;});
  assert(request(list,false).at("error")=="background");
  std::cout<<"PASS Windows Rust task scopes, stream, background, cancel, close, R2 policy and Godot frames\n";
}
