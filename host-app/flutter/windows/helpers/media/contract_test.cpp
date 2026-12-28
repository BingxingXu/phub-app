#include "quality.h"
#include "bridge.h"
#include "package_grant.h"
#include "projection.h"
#include "../track_pages.h"
#include "../packages.h"
#include <nlohmann/json.hpp>
#include <fstream>
#include <iostream>
#include <stdexcept>

using namespace phub::media;
using Json=nlohmann::json;
namespace {
void Expect(bool ok) { if (!ok) throw std::runtime_error("contract assertion"); }
template<class Work> void Reject(Work work) {
  try { work(); } catch (const Denied&) { return; }
  throw std::runtime_error("expected denial");
}
std::map<std::string,std::string> vault;
std::function<Response(const Request&,const Guard&)> server;
}  // namespace
namespace phub::media {
Response Send(const Request& req, const Guard& check) { check(); return server(req,check); }
void WithSecretLock(const std::string&,const Guard& work) { work(); }
std::string ReadSecret(const std::string& key) { return vault[key]; }
void WriteSecret(const std::string& key,const std::string& data) { vault[key]=data; }
void EraseSecret(const std::string& key) { vault.erase(key); }
std::string NewHandle() { static int serial=0; return "ng:"+std::to_string(++serial)+std::string(36,'a'); }
}  // namespace phub::media
int main(int argc,char** argv) {
  Expect(argc==2);
  {
    phub::video::TrackPages pages;
    const auto data=Json::parse(R"({"status":{"video":"ready"},"video":{"episode":"opaque","title":"ok","secret":"ignore"},"trackSegments":{"subtitles":1,"danmaku":2}})");
    Expect(!pages.Start(data,"different",true));
    Expect(pages.Start(data,"opaque",false) && !pages.Pending());
    Expect(pages.Start(data,"opaque",true) && pages.Arguments()["kind"]=="subtitles");
    auto part=Json::parse(R"({"episode":"opaque","rows":[{"text":"line","from":3,"token":"ignore"}],"next":1})");
    auto bad=part;
    bad["episode"]="different";
    Expect(!pages.Append(bad));
    bad=part;
    bad["next"]=2u;
    Expect(!pages.Append(bad));
    Expect(pages.Append(part) && pages.Arguments()["cursor"]==1);
    part["next"]=0u;
    Expect(pages.Append(part) && pages.Arguments()["kind"]=="danmaku");
    Expect(pages.Append(part) && pages.Arguments()["segment"]==2);
    Expect(pages.Append(part) && !pages.Pending());
    auto output=Json::parse(pages.Finish());
    Expect(output["subtitles"].size()==2 && output["trackStatus"]["danmaku"]=="ready");
    Expect(pages.Finish().find("ignore")==std::string::npos);
  }
  std::ifstream file(argv[1]);
  auto fixture=Json::parse(file);
  auto manifest=fixture.at("manifest");
  auto login=fixture["open"]["url"].get<std::string>();
  auto api=std::string("https://api.example.com");
  auto open=fixture.at("open").at("options").dump();
  auto sources=fixture.at("sources");
  auto src=sources[0].at("src").get<std::string>();
  bool active=true;
  Approved grant;
  grant.account="local";
  grant.app="example";
  grant.epoch="grant-a";
  grant.preview=true;
  grant.network={login,api,"https://app.example.com"};
  grant.groups["account"]={login,api};
  grant.remembered={"account"};
  grant.current=[&]{ return active; };
  grant.media={"https://cdn.example.org","https://other.example.org","https://undeclared.example.org"};
  grant.registrable=PublicSuffixList(
      "// ===BEGIN ICANN DOMAINS===\ncom\norg\nco.uk\n*.ck\n!www.ck\n"
      "// ===BEGIN PRIVATE DOMAINS===\nusers.example.org\n");
  Expect(grant.registrable("api.example.com")=="example.com");
  Expect(grant.registrable("co.uk").empty());
  Expect(grant.registrable("api.host.co.uk")=="host.co.uk");
  Expect(grant.registrable("sub.users.example.org")=="sub.users.example.org");
  Expect(grant.registrable("x.y.ck")=="x.y.ck");
  Expect(grant.registrable("x.www.ck")=="www.ck");
  Expect(grant.registrable("unregistered.host").empty());
  Restrict(grant,manifest.dump());
  Expect(grant.media.size()==2);
  auto disabled=std::make_shared<Bridge>(grant);
  Expect(Json::parse(disabled->Invoke("getNetworkSupport",{}))["capabilities"].empty());
  Expect(!Json::parse(disabled->Invoke("createNetworkSession",{login,open}))["ok"].get<bool>());
  Reject([&]{disabled->OpenMp4(src,sources.dump());});
  grant.validated=true;
  auto page=std::make_shared<Bridge>(grant);
  {
    Expect(!Json::parse(disabled->Invoke("getVideoSupport",{})).contains("qualityVersion"));
    Expect(Json::parse(page->Invoke("getVideoSupport",{}))["qualityVersion"]==1);
    const auto menu=Json::parse(R"({"current":"low","options":[{"id":"low","label":"360P"},{"id":"hd","label":"\u9ad8\u6e05"}]})");
    auto parsed=QualityMenu::Parse(menu.dump());
    Expect(parsed.Contains("hd") && Json::parse(parsed.List())==menu);
    Expect(Json::parse(QualityMenu{}.List()).at("current").is_null());
    for (const auto& id:{"","auto","low","hd?"}) {
      auto bad=menu;
      bad["options"][1]["id"]=id;
      Expect(QualityMenu::Parse(bad.dump()).options.empty());
    }
    for (const auto& label:{" ","\xE3\x80\x80","a\nb","\r","\xC2\x85"}) {
      auto bad=menu;
      bad["options"][1]["label"]=label;
      Expect(QualityMenu::Parse(bad.dump()).options.empty());
    }
    auto bad=menu;
    bad["current"]="unknown";
    Expect(QualityMenu::Parse(bad.dump()).options.empty());
    bad=menu;
    bad["options"][1]["label"]=std::string(33,'a');
    Expect(QualityMenu::Parse(bad.dump()).options.empty());
    bad["options"][1]["label"]=std::string(32,'a');
    Expect(QualityMenu::Parse(bad.dump()).Contains("hd"));
    QualityRequest request,other;
    auto token=request.Begin("hd");
    Expect(!other.Take(token) && !request.Take("wrong"));
    request.Cancel();
    Expect(!request.Take(token));
    auto latest=request.Begin("hd");
    Expect(!request.Take(token) && request.Take(latest) && !request.Take(latest));
    Expect(request.Preparing() && request.target=="hd");
    Reject([&]{request.Begin("low");});
    Expect(QualityError("timeout")=="timeout" && QualityError("private URL")=="video_error");
    const auto direct=QualitySource::Resolve({{"src",src}});
    Expect(bool(page->OpenTracks(direct.src,direct.sources,direct.tracks).video));
    const auto blocked=QualitySource::Resolve({{"src","https://unapproved.example.org/bad.mp4"}});
    Reject([&]{page->OpenTracks(blocked.src,blocked.sources,blocked.tracks);});
    Reject([&]{QualitySource::Resolve({{"src",src},{"mediaSources",sources.dump()},{"mediaTracks","{}"}});});
    active=false;
    Reject([&]{page->OpenTracks(direct.src,direct.sources,direct.tracks);});
    Expect(!Json::parse(page->Invoke("getVideoSupport",{})).contains("qualityVersion"));
    active=true;
  }
  {
    const auto tracks=fixture.at("splitTracks");
    auto video=tracks.at("videoSrc").at("src").get<std::string>();
    auto audio=tracks.at("audioSrc").at("src").get<std::string>();
    Expect(Json::parse(page->Invoke("getVideoSupport",{}))["capabilities"]["splitTracks"]==1);
    const auto resolved=QualitySource::Resolve({{"src",video},{"mediaTracks",tracks.dump()}});
    auto pair=page->OpenTracks(resolved.src,resolved.sources,resolved.tracks);
    Expect(bool(pair.video) && bool(pair.audio));
    Reject([&]{page->OpenTracks(video,sources.dump(),tracks.dump());});
    Reject([&]{page->OpenTracks(audio,"",tracks.dump());});
    server=[](const Request& request,const Guard& check) {
      check();
      const bool picture=request.url.host=="cdn.example.org";
      Expect(request.headers.count("Referer")==static_cast<size_t>(picture));
      Expect(request.headers.count("User-Agent")==static_cast<size_t>(!picture));
      Expect(!request.headers.count("Cookie"));
      return Response{206,"1234ftypisom","",picture ? "bytes 0-11/50" : "bytes 0-11/40",{}};
    };
    Expect(pair.video(0,12).total==50 && pair.audio(0,12).total==40);
    auto bad=tracks;
    bad["audioSrc"]["src"]="https://CDN.example.org:443/720p.m4s";
    Reject([&]{page->OpenTracks(video,"",bad.dump());});
    bad["audioSrc"]["src"]="https://other.example.org/stream.MPD?redirect=1";
    Reject([&]{page->OpenTracks(video,"",bad.dump());});
    bad["audioSrc"]["src"]="https://other.example.org/hls.m3u8";
    Reject([&]{page->OpenTracks(video,"",bad.dump());});
    bad["audioSrc"]["src"]=video;
    Reject([&]{page->OpenTracks(video,"",bad.dump());});
    bad["audioSrc"]["src"]="https://unapproved.example.org/audio.m4a";
    Reject([&]{page->OpenTracks(video,"",bad.dump());});
  }
  auto call=[](auto bridge,std::string method,std::vector<std::string> args) {
    return Json::parse(bridge->Invoke(method,args));
  };
  {
    auto live=[&]{ return active; };
    std::ifstream input(std::string(argv[1]).substr(0,std::string(argv[1]).find_last_of("/"))+"/../../../../miniapps/bililite/resources/windows.json");
    const auto policy=Json::parse(input).dump();
    Reject([&]{ PackageGrant(policy,"local","",live); });
    auto bili=PackageGrant(policy,"local",std::string(32,'a'),live);
    Expect(phub::packages::Media(bili.app)!=nullptr);
    Restrict(bili,R"({"networkHosts":["api.bilibili.com","passport.bilibili.com","www.bilibili.com","i0.hdslb.com","subtitle.hdslb.com"],
        "networkGroups":[{"id":"account","origins":["https://api.bilibili.com","https://passport.bilibili.com"]}],
        "mediaDomains":["*.bilivideo.com"]})");
    const auto nav="https://api.bilibili.com/x/web-interface/nav";
    auto preview=std::make_shared<Bridge>(bili);
    auto session=call(preview,"createNetworkSession",{nav,R"({"group":"account"})"}).at("sessionId");
    auto read=[&](const std::string& url,Json options) {
      return call(preview,"requestWithOptions",{url,options.dump()});
    };
    server=[](const Request&,const Guard&) {
      return Response{200,R"({"code":0,"data":{"mid":98,"token":"secret"}})","","",{}};
    };
    auto safe=Json::parse(read(nav,{{"sessionId",session}}).at("body").get<std::string>());
    Expect(safe["data"]["mid"]==98 && !safe["data"].contains("token"));
    const Jar cookies={{"UserID","12345678","example.com","/"},{"session","topsecret","example.com","/"}};
    projection::CheckOutput(Json{{"uid",12345678u}},cookies);
    Reject([&]{projection::CheckOutput(Json{{"uid","12345678"}},cookies);});
    Reject([&]{projection::CheckOutput(Json{{"title","topsecret"}},cookies);});
    Reject([&]{projection::CheckSecrets(projection::Decode("https://example.com/file?key=%74opsecret"),cookies);});
    const auto info="https://api.bilibili.com/x/player/wbi/v2?cid=1";
    const auto field="data.subtitle.subtitles.subtitle_url";
    Json options={{"sessionId",session},{"responseFields",{"code","data.subtitle.subtitles.lan",field}},
                  {"resourceField",field}};
    server=[](const Request&,const Guard&) {
      return Response{200,R"({"code":0,"data":{"user":"private","subtitle":{"subtitles":[{"lan":"zh","token":"private","subtitle_url":"//subtitle.hdslb.com/test.json?private"},{"lan":"en","subtitle_url":"https://other.example.org/test"}]}}})","","",{}};
    };
    auto metadata=Json::parse(read(info,options).at("body").get<std::string>());
    auto rows=metadata.at("data").at("subtitle").at("subtitles");
    Expect(metadata.dump().find("private")==std::string::npos && !rows.at(1).contains("subtitle_url"));
    auto resource=rows.at(0).at("subtitle_url");
    auto origin=resource.at("origin").get<std::string>();
    Json ref={{"resourceRef",resource.at("ref")}};
    Expect(origin=="https://subtitle.hdslb.com/");
    auto bad=options;
    bad.erase("resourceField");
    Expect(read(info,bad)["ok"]==false);
    bad=options;
    bad["responseFields"].push_back("data");
    Expect(read(info,bad)["ok"]==false);
    auto another=Json::parse(read(info,options).at("body").get<std::string>());
    auto stale=another["data"]["subtitle"]["subtitles"][0]["subtitle_url"]["ref"];
    server=[](const Request& req,const Guard&) {
      Expect(!req.headers.count("Cookie") && req.url.target=="/test.json?private");
      return Response{200,R"({"body":[],"private":1})","","",{}};
    };
    Expect(read(origin,ref)["body"]==R"({"body":[]})");
    Expect(read(origin,ref)["ok"]==false);
    Expect(call(preview,"clearNetworkSession",{session.get<std::string>()})["ok"]==true);
    Expect(read(origin,{{"resourceRef",stale}})["ok"]==false);
    auto caps=call(preview,"getNetworkSupport",{})["capabilities"];
    Expect(caps["networkGroups"]==1 && !caps.contains("securePersistence"));
    Expect(call(preview,"createNetworkSession",{nav,R"({"group":"account","persist":true})"})["ok"]==false);
    int reads=0;
    server=[&](const Request& req,const Guard&) {
      ++reads;
      Expect(!req.headers.count("Cookie") && req.method=="GET");
      return Response{200,R"({"code":0})","","",{}};
    };
    Expect(call(preview,"requestWithOptions",{"https://api.bilibili.com/x/web-interface/popular?pn=1&ps=20","{}"})["ok"]==true);
    Expect(call(preview,"requestWithOptions",{info,"{}"})["ok"]==false);
    Expect(!preview->ReadImage("https://i0.hdslb.com/bfs/test.webp").empty());
    Reject([&]{ preview->ReadImage("https://i1.hdslb.com/bfs/test.webp"); });
    Reject([&]{ preview->ReadImage("https://i0.hdslb.com/other"); });
    auto mp4=[&](std::string url) {
      return preview->OpenMp4(url,Json::array({Json{{"src",url}}}).dump());
    };
    Expect(bool(mp4("https://cdn.bilivideo.com/movie.mp4")));
    Reject([&]{ mp4("https://evilbilivideo.com/movie.mp4"); });
    server=[&](const Request& req,const Guard&) {
      ++reads;
      Expect(!req.headers.count("Cookie") && req.method=="GET");
      return Response{200,R"({"body":[],"extra":1})","","",{}};
    };
    auto subtitles=call(preview,"requestWithOptions",{"https://subtitle.hdslb.com/test.json","{}"});
    Expect(subtitles["body"]==R"({"body":[]})");
    Expect(!call(preview,"requestWithOptions",{"https://aisubtitle.hdslb.com/test.json","{}"})["ok"].get<bool>());
    const auto segment="https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=5&segment_index=1";
    const auto binary=R"({"responseType":"base64"})";
    server=[&](const Request& req,const Guard&) {
      ++reads;
      Expect(req.max_bytes==256*1024 && !req.headers.count("Cookie"));
      return Response{200,std::string("\0\xff",2),"","",{}};
    };
    Expect(!call(preview,"requestWithOptions",{nav,binary})["ok"].get<bool>());
    auto packet=call(preview,"requestWithOptions",{segment,binary});
    Expect(packet["body"]=="AP8=" && packet["encoding"]=="base64");
    preview->Close();
    Reject([&]{ preview->ReadImage("https://i0.hdslb.com/bfs/test.webp"); });
    Expect(reads==4);
    server={};
  }
  auto start=[&](auto bridge) {
    return call(bridge,"createNetworkSession",{login,open}).at("sessionId").template get<std::string>();
  };
  for (const auto* value : {"http://api.example.com","https://api.example.com:444",
          "https://a@api.example.com","https://127.0.0.1","https://[::1]/",
          "https://api.example.com/../x","https://api.example.com/a#b",
          "https://api.example.com/space here","https://api.example.com\\x"})
    Reject([&]{Parse(value);});
  Expect(Parse("https://API.example.com:443/ok").Origin()==api);
  for (auto ip : {0x7f000001U,0x0a000001U,0xc0a80001U,0x64400001U,0xa9fea9feU,0xc6120001U,0x00000000U})
    Expect(!PublicV4(ip));
  Expect(PublicV4(0x08080808));
  Reject([&]{CheckGroup({login,"https://other.example.org"},{login,"https://other.example.org"},grant.registrable);});
  Reject([&]{CheckGroup({api,login},{login},grant.registrable);});
  Jar jar;
  auto u=Parse(login+"/account/qr");
  Accept(jar,"example.com",u,"local=1; Secure",10);
  Accept(jar,"example.com",u,"wide=2; Domain=.example.com; Path=/; Max-Age=10; Secure",10);
  Accept(jar,"example.com",u,"bad=3; Domain=com; Path=/; Secure",10);
  Accept(jar,"example.com",u,"other=4; Domain=example.org; Path=/",10);
  Accept(jar,"example.com",u,"__Host-bad=5; Domain=example.com; Path=/; Secure",10);
  Expect(Header(jar,u,12)=="local=1; wide=2");
  Expect(Header(jar,Parse(api+"/account"),12)=="wide=2");
  Expect(Header(jar,Parse(login+"/accounting"),12)=="wide=2");
  Expect(Header(jar,Parse(api),20).empty());
  auto handle=start(page);
  Json options={{"sessionId",handle},{"responseType","status"}};
  server=[&](const Request& req,const Guard&) {
    Expect(!req.headers.count("Cookie"));
    return Response{200,R"({"code":0,"token":"hidden","data":{"code":1,"cookie":"hidden"}})","","",
      {"session=test; Domain=example.com; Max-Age=3600; Secure; Path=/","local=1; Path=/"}};
  };
  auto exchange=call(page,"requestWithOptions",{login,options.dump()});
  Expect(exchange["body"]==fixture["status"]["response"]["body"]);
  Expect(exchange.dump().find("hidden")==std::string::npos);
  auto old=options;
  old["headers"]={{"Cookie","malicious"}};
  Expect(!call(page,"requestWithOptions",{api,old.dump()})["ok"].get<bool>());
  page->Close();
  auto next=std::make_shared<Bridge>(grant);
  options["sessionId"]=start(next);
  server=[](const Request& req,const Guard&) {
    Expect(req.headers.at("Cookie")=="session=test");
    return Response{200,R"({"code":0})","","",{}};
  };
  Expect(call(next,"requestWithOptions",{api,options.dump()})["ok"]);
  auto cancellable=options;
  cancellable["requestId"]="request-test";
  server=[&](const Request&,const Guard&) {
    Expect(call(next,"cancelRequest",{"request-test"})["ok"]);
    return Response{200,R"({"code":0})","","",{"late=1; Domain=example.com; Max-Age=20"}};
  };
  auto cancelled=call(next,"requestWithOptions",{api,cancellable.dump()});
  Expect(cancelled["error"]["code"]=="cancelled");
  auto other=grant;
  other.account="other";
  auto other_page=std::make_shared<Bridge>(other);
  auto isolated=options;
  isolated["sessionId"]=start(other_page);
  server=[](const Request& req,const Guard&) {
    Expect(!req.headers.count("Cookie"));
    return Response{200,R"({"code":0})","","",{}};
  };
  Expect(call(other_page,"requestWithOptions",{api,isolated.dump()})["ok"]);
  auto second=std::make_shared<Bridge>(grant);
  auto key=start(second);
  server=[&](const Request&,const Guard&) {
    Expect(call(second,"clearNetworkSession",{key})["ok"]);
    return Response{200,R"({"code":0})","","",{"late=1; Secure; Max-Age=200"}};
  };
  Expect(!call(next,"requestWithOptions",{api,options.dump()})["ok"].get<bool>());
  Expect(!call(second,"requestWithOptions",{api,Json{{"sessionId",key}}.dump()})["ok"].get<bool>());
  auto bad=sources;
  bad.at(0)["headers"]["Cookie"]="bad";
  Reject([&]{next->OpenMp4(src,bad.dump());});
  bad=sources;
  bad.at(0)["sessionId"]=key;
  Reject([&]{next->OpenMp4(src,bad.dump());});
  Reject([&]{next->OpenMp4("https://undeclared.example.org/",sources.dump());});
  auto fetch=next->OpenMp4(src,sources.dump());
  int calls=0;
  server=[&](const Request& r,const Guard&) {
    ++calls;
    Expect(!r.headers.count("Cookie"));
    if (r.url.host=="cdn.example.org") {
      Expect(r.headers.count("Referer") && r.headers.at("Range")=="bytes=0-11");
      return Response{403,"denied","","",{}};
    }
    Expect(!r.headers.count("Referer") && !r.headers.count("User-Agent"));
    if (r.headers.at("Range")=="bytes=0-11") return Response{206,"1234ftypisom","","bytes 0-11/50",{}};
    Expect(r.headers.at("Range")=="bytes=25-29");
    return Response{206,"12345","","bytes 25-29/50",{}};
  };
  Expect(fetch(0,12).total==50 && fetch(25,5).bytes=="12345" && calls==3);
  server=[](const Request&,const Guard&) { return Response{302,"","https://evil.example.org/","",{}}; };
  Reject([&]{fetch(0,12);});
  active=false;
  Reject([&]{fetch(0,12);});
  Expect(!call(next,"createNetworkSession",{login,open})["ok"].get<bool>());
  std::cout << "Windows host contract PASS (in-memory transport/vault)" << std::endl;
}
