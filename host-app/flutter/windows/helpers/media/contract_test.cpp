#include "quality.h"
#include "hls_source.h"
#include "quality_license.h"
#include "bridge.h"
#include "clear_key_source.h"
#include "package_grant.h"
#include "projection.h"
#include "../track_pages.h"
#include "../packages.h"
#include <nlohmann/json.hpp>
#include <fstream>
#include <future>
#include <filesystem>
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
Response Send(const Request& req, const Guard& check) { check(); auto handler=server; return handler(req,check); }
void WithSecretLock(const std::string&,const Guard& work) { work(); }
std::string ReadSecret(const std::string& key) { return vault[key]; }
void WriteSecret(const std::string& key,const std::string& data) { vault[key]=data; }
void EraseSecret(const std::string& key) { vault.erase(key); }
std::string NewHandle() { static int serial=0; return "ng:"+std::to_string(++serial)+std::string(36,'a'); }
}  // namespace phub::media
namespace {
void CheckProtected(const std::shared_ptr<Bridge>& page,const std::string& src,const char* fixture) {
  ClearKeyBinding binding;
  auto caps=Json::parse(page->Invoke("getVideoSupport",{})).at("capabilities");
  Expect(!binding.Update(src,true,{}) && !binding.Protected() && !binding.Get());
  // Public fixture values from phub_media/native/tests/fixture.sh.
  auto keys=std::make_shared<PlaybackKeys>();
  keys->kid="00112233445566778899aabbccddeeff";
  keys->key="0123456789abcdef0123456789abcdef";
  Reject([&]{binding.Update(src,false,keys);});
  Expect(binding.Protected());
  Reject([&]{binding.Get();});
  auto bad=std::make_shared<PlaybackKeys>();
  bad->kid=keys->kid;
  Reject([&]{binding.Update(src,true,bad);});
  bad->key=std::string(32,'z');
  Reject([&]{binding.Update(src,true,bad);});
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
  Expect(caps.contains("clearKeyQuality") && caps.at("clearKeyQuality")==1);
  Expect(caps.at("clearKey")==1 && binding.Update(src,true,keys));
  Expect(!binding.Update(src,true,keys) && !binding.Update(src,true,{}));
  binding.Stop();
  Expect(binding.Protected());
  Reject([&]{binding.Get();});
  Expect(binding.Update(src,true,keys));
  QualityLicense levels;
  Json response={{"src",src},{"clearKey",{{"kid",keys->kid},{"key",keys->key}}}};
  Reject([&]{levels.Resolve(response,false);});
  Reject([&]{levels.Resolve({{"src",src}},true);});
  response["mediaTracks"]="{}";
  Reject([&]{levels.Resolve(response,true);});
  response.erase("mediaTracks");
  auto hd=levels.Resolve(response,true);
  Expect(hd && hd!=keys);
  levels.Begin(hd);
  Expect(levels.Current(binding)==hd);
  levels.Rollback();
  Expect(levels.Current(binding)==keys);
  levels.Begin(hd);
  levels.Commit();
  levels.Begin(levels.Resolve(response,true));
  levels.Rollback();
  Expect(levels.Current(binding)==hd);
  levels.Clear();
  Expect(levels.Current(binding)==keys);
  auto split=page->OpenSingle(src);
  split.audio=split.video;
  Reject([&]{ClearKeySource::Start(split,keys);});
  Reject([&]{page->OpenSingle("https://outside.example.org/v.mp4");});
  auto await=[](const std::function<bool()>& ready) {
    for (int i=0;i<3000;++i) {
      if (ready()) return;
      std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    throw std::runtime_error("worker timed out");
  };
  auto large=page->OpenSingle(src);
  large.video=[](uint64_t,uint32_t){return Range{"x",phub_media::ClearKeyMovie::kLimit+1};};
  auto denied=ClearKeySource::Start(large,keys);
  Reject([&]{await(denied);});
  // Hold an in-flight request while retiring the native player.
  std::promise<void> entered,release,finished;
  auto gate=release.get_future().share();
  auto late=page->OpenSingle(src);
  late.video=[&](uint64_t,uint32_t) {
    entered.set_value();
    gate.wait();
    finished.set_value();
    return Range{"x",1};
  };
  auto transient=std::make_shared<PlaybackKeys>();
  transient->kid=keys->kid;
  transient->key=keys->key;
  std::weak_ptr<const PlaybackKeys> held=transient;
  auto retire=ClearKeySource::Start(late,std::move(transient));
  entered.get_future().wait();
  retire={};
  Expect(held.expired());
  release.set_value();
  finished.get_future().wait();
  Reject([&]{late.video(0,12);});
  if (fixture) {
    auto run=[&](const char* name,KeysForPlayback license,bool playable) {
      std::ifstream file(std::string(fixture)+"/"+name,std::ios::binary);
      std::string data((std::istreambuf_iterator<char>(file)),{});
      Expect(data.size()>1024);
      size_t pos=0;
      const auto ui=std::this_thread::get_id();
      server=[&](const Request& req,const Guard&) {
        Expect(std::this_thread::get_id()!=ui && req.url.Origin()+req.url.target==src);
        Expect(req.headers.size()==1 && req.headers.at("Range")==
            "bytes="+std::to_string(pos)+"-"+std::to_string(pos+1024*1024-1));
        const auto start=pos;
        auto body=data.substr(pos,1024);
        pos+=body.size();
        return Response{206,body,"","bytes "+std::to_string(start)+"-"+std::to_string(pos-1)+
                                     "/"+std::to_string(data.size()),{}};
      };
      auto tracks=page->OpenSingle(src);
      std::atomic<bool> live{true};
      tracks.current=[&,check=tracks.current] { Require(live); check(); };
      auto ready=ClearKeySource::Start(tracks,license);
      if (playable) {
        await(ready);
        auto header=tracks.video(0,12);
        Expect(header.bytes.substr(4,4)=="ftyp" && header.total>1024);
        Expect(tracks.video(header.total-4,100).bytes.size()==4);
        live=false;
        Reject([&]{ready();});
        live=true;
      } else Reject([&]{await(ready);});
      Expect(pos==data.size());
      Reject([&]{tracks.video(0,12);});
      server={};
    };
    run("licensed.mp4",binding.Get(),true);
    bad->key=keys->key;
    bad->kid[0]='f';
    run("licensed.mp4",bad,false);
    run("plain.mp4",binding.Get(),false);
    std::cout<<"Authorized CENC MP4: worker, Range, seek, revocation, wrong KID and plaintext rejection passed\n";
  }
#else
  (void)fixture;
  Expect(!caps.contains("clearKey") && !caps.contains("clearKeyQuality"));
  Reject([&]{binding.Update(src,true,keys);});
  Expect(binding.Protected() && !binding.Update(src,true,{}));
  Reject([&]{binding.Get();});
#endif
  Expect(binding.Update(src+"?other",true,{}) && !binding.Protected() && !binding.Get());
}
}
int main(int argc,char** argv) {
  Expect(argc==2 || argc==3);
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
  CheckProtected(page,src,argc==3 ? argv[2] : nullptr);
  {
    auto child=std::make_shared<Bridge>(grant);
    const auto base="https://cdn.example.org/video.m3u8";
    int calls=0;
    server=[&](const Request& request,const Guard& check) {
      ++calls;
      check();
      Expect(request.method=="GET" && request.headers.count("Cookie")==0 && request.max_bytes==1024);
      return Response{200,"#EXTM3U","","",{}};
    };
    Expect(child->ReadHLS(base,base,1024)=="#EXTM3U");
    Reject([&]{child->ReadHLS(base,"https://other.example.org/item.ts",1024);});
    Reject([&]{child->ReadHLS("https://unapproved.example.org/a",base,1024);});
    Reject([&]{child->ReadHLS(base,base,32<<20);});
    server=[](const Request& request,const Guard& check) {
      check();
      Expect(request.headers.at("Range")=="bytes=4-6" && request.max_bytes==3);
      return Response{206,"abc","","bytes 4-6/8",{}};
    };
    Expect(child->ReadHLS(base,base,3,4)=="abc");
    server=[](const Request&,const Guard&) { return Response{206,"abc","","bytes 3-5/8",{}}; };
    Reject([&]{ child->ReadHLS(base,base,3,4); });
    server=[](const Request&,const Guard&) { return Response{200,"abc","","",{}}; };
    Reject([&]{ child->ReadHLS(base,base,3,4); });
    // Serve local media through the same worker and authorization path as
    // the native view. No installed app or live CDN is involved.
    const auto assets=std::filesystem::path(argv[1]).parent_path().parent_path().parent_path().parent_path() /
        "host-app/flutter/android/app/src/androidTest/assets/video-test";
    const auto ui=std::this_thread::get_id();
    server=[&](const Request& req,const Guard& check) {
      check();
      Expect(std::this_thread::get_id()!=ui && req.url.host=="cdn.example.org");
      if (req.url.Path()=="/video.m3u8") return Response{200,
          "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=360000,RESOLUTION=320x180\nfmp4.m3u8\n"
          "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\nhigh.m3u8\n","","",{}};
      if (req.url.Path()=="/pair.m3u8") return Response{200,
          "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group\",URI=\"audio.m3u8\",DEFAULT=YES\n"
          "#EXT-X-STREAM-INF:BANDWIDTH=360000,RESOLUTION=320x180,AUDIO=\"group\"\nvideo-only.m3u8\n","","",{}};
      if (req.url.Path()=="/audio.m3u8" || req.url.Path()=="/video-only.m3u8") return Response{200,
          "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nmpegts0.ts\n#EXT-X-ENDLIST\n","","",{}};
      std::ifstream file(assets / req.url.Path().substr(1),std::ios::binary);
      Expect(bool(file));
      return Response{200,std::string(std::istreambuf_iterator<char>(file),{}),"","",{}};
    };
    auto manual=HLSSource::Start(child,base,"180");
    for (int i=0;i<3000 && !manual.ready();++i) std::this_thread::sleep_for(std::chrono::milliseconds(2));
    Expect(manual.ready() && manual.stream->Heights()==std::vector<int>({360,180}));
    auto header=manual.fetch(0,32);
    Expect(header.bytes.substr(4,4)=="ftyp" && header.total>100000);
    Expect(!manual.tracks().audio && !manual.tracks().ended);
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
    auto pair=HLSSource::Start(child,"https://cdn.example.org/pair.m3u8","auto");
    for (int i=0;i<3000 && !pair.ready();++i) std::this_thread::sleep_for(std::chrono::milliseconds(2));
    auto audio=pair.tracks().audio;
    Expect(audio && audio(0,32).bytes.substr(4,4)=="ftyp");
    pair.ready={};
    Reject([&]{audio(0,32);});
#endif
    auto last=HLSSource::Start(child,base,"180",0,{"https://cdn.example.org/fmp4.m3u8",2,0,0,true});
    for (int i=0;i<3000 && !last.ready();++i) std::this_thread::sleep_for(std::chrono::milliseconds(2));
    Expect(last.tracks().ended);
    manual.ready={};
    Reject([&]{manual.fetch(0,32);});
    // Readiness must not block the window thread, even if the server stalls.
    std::promise<void> requested,release,finished;
    auto unblock=release.get_future();
    server=[&](const Request&,const Guard& check) {
      requested.set_value();
      unblock.wait();
      finished.set_value();
      check();
      return Response{200,"#EXTM3U","","",{}};
    };
    auto source=HLSSource::Start(child,base,"auto");
    requested.get_future().wait();
    Expect(!source.ready());
    child->Revoke();
    release.set_value();
    finished.get_future().wait();
    Reject([&]{source.ready();});
    Reject([&]{source.fetch(0,32);});
    Reject([&]{child->ReadHLS(base,base,1024);});
    Expect(calls==1);
    server={};
  }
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
    Expect(bool(pair.video) && bool(pair.audio) && bool(pair.current));
    pair.current();
    active=false;
    Reject(pair.current);
    active=true;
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
    auto installed=grant;
    installed.anonymous=installed.text_api={api,login};
    Restrict(installed,R"({"networkHosts":["api.example.com"]})");
    auto window=std::make_shared<Bridge>(installed);
    int sent=0;
    server=[&](const Request& request,const Guard& check) {
      check();
      ++sent;
      Expect(!request.headers.count("Cookie") && !request.headers.count("cookie"));
      if (request.method=="POST") {
        Expect(request.body=="{}" && request.headers.at("content-type")=="application/json");
        return Response{200,"  {\"id\":1234567890123456789}","","",{"private=1"},"application/json"};
      }
      return Response{200,"<main>ok</main>","","",{},"text/html"};
    };
    auto post=R"({"method":"POST","headers":{"Content-Type":"application/json"},"body":"{}"})";
    Expect(call(window,"authorizeService",{api})["origin"]==api);
    Expect(call(window,"request",{api})["body"]=="<main>ok</main>");
    auto res=call(window,"requestWithOptions",{api+"/create",post});
    Expect(res["body"]=="  {\"id\":1234567890123456789}" && !res.contains("cookies"));
    Expect(call(window,"requestWithOptions",{login,post})["ok"]==false);
    Expect(call(window,"requestWithOptions",{api,R"({"headers":{"Cookie":"bad"}})"})["ok"]==false);
    Expect(call(window,"requestWithOptions",{api,R"({"method":"POST","responseType":"base64"})"})["ok"]==false);
    window->Revoke();
    Expect(call(window,"request",{api})["ok"]==false && sent==2);
    server={};
  }
  auto checkPolicy=[&](const std::string& policy) {
    auto live=[&]{ return active; };
    Reject([&]{ PackageGrant(policy,"local","",live); });
    auto sampleGrant=PackageGrant(policy,"local",std::string(32,'a'),live);
    Expect(sampleGrant.app=="test.synthetic");
    Restrict(sampleGrant,R"({"networkHosts":["api.portal.example.org","passport.portal.example.org","www.portal.example.org","i0.assets.example.org","subtitle.assets.example.org"],
        "networkGroups":[{"id":"account","origins":["https://api.portal.example.org","https://passport.portal.example.org"]}],
        "mediaDomains":["*.stream.example.net"]})");
    const auto nav="https://api.portal.example.org/api/profile";
    auto preview=std::make_shared<Bridge>(sampleGrant);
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
    const auto info="https://api.portal.example.org/api/tracks?item=1";
    const auto field="data.subtitle.subtitles.subtitle_url";
    Json options={{"sessionId",session},{"responseFields",{"code","data.subtitle.subtitles.lan",field}},
                  {"resourceField",field}};
    server=[](const Request&,const Guard&) {
      return Response{200,R"({"code":0,"data":{"user":"private","subtitle":{"subtitles":[{"lan":"zh","token":"private","subtitle_url":"//subtitle.assets.example.org/test.json?private"},{"lan":"en","subtitle_url":"https://other.example.org/test"}]}}})","","",{}};
    };
    auto metadata=Json::parse(read(info,options).at("body").get<std::string>());
    auto rows=metadata.at("data").at("subtitle").at("subtitles");
    Expect(metadata.dump().find("private")==std::string::npos && !rows.at(1).contains("subtitle_url"));
    auto resource=rows.at(0).at("subtitle_url");
    auto origin=resource.at("origin").get<std::string>();
    Json ref={{"resourceRef",resource.at("ref")}};
    Expect(origin=="https://subtitle.assets.example.org/");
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
    Expect(call(preview,"requestWithOptions",{"https://api.portal.example.org/api/videos?pn=1&ps=20","{}"})["ok"]==true);
    Expect(call(preview,"requestWithOptions",{info,"{}"})["ok"]==false);
    Expect(!preview->ReadImage("https://i0.assets.example.org/images/test.webp").empty());
    Reject([&]{ preview->ReadImage("https://i1.assets.example.org/images/test.webp"); });
    Reject([&]{ preview->ReadImage("https://i0.assets.example.org/other"); });
    auto mp4=[&](std::string url) {
      return preview->OpenMp4(url,Json::array({Json{{"src",url}}}).dump());
    };
    Expect(bool(mp4("https://cdn.stream.example.net/movie.mp4")));
    Reject([&]{ mp4("https://evilstream.example.net/movie.mp4"); });
    server=[&](const Request& req,const Guard&) {
      ++reads;
      Expect(!req.headers.count("Cookie") && req.method=="GET");
      return Response{200,R"({"body":[],"extra":1})","","",{}};
    };
    auto subtitles=call(preview,"requestWithOptions",{"https://subtitle.assets.example.org/test.json","{}"});
    Expect(subtitles["body"]==R"({"body":[]})");
    Expect(!call(preview,"requestWithOptions",{"https://aisubtitle.assets.example.org/test.json","{}"})["ok"].get<bool>());
    const auto segment="https://api.portal.example.org/api/comments?item=5&page=1";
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
    Reject([&]{ preview->ReadImage("https://i0.assets.example.org/images/test.webp"); });
    Expect(reads==4);
    server={};
  };
  // Exercise the same in-memory requests even in standalone CI, where
  // no reviewed packages are installed. This fixture grants no runtime access.
  checkPolicy(R"({
    "app":"test.synthetic",
    "sites":{"api.portal.example.org":"portal.example.org","passport.portal.example.org":"portal.example.org","stream.example.net":"stream.example.net"},
    "groups":{"account":["https://api.portal.example.org","https://passport.portal.example.org"]},
    "referers":["https://www.portal.example.org"],"mediaSuffixes":["stream.example.net"],
    "images":{"https://i0.assets.example.org":"/images/","https://i1.assets.example.org":"/images/"},
    "resources":["https://aisubtitle.assets.example.org","https://subtitle.assets.example.org","https://i0.assets.example.org","https://i1.assets.example.org"],
    "resourceArray":"body","status":[],
    "anonymous":{"https://api.portal.example.org":["/api/videos","/api/comments","/api/profile"]},
    "binary":["https://api.portal.example.org/api/comments"],
    "responses":{"https://api.portal.example.org/api/tracks":"directory","https://api.portal.example.org/api/profile":"account"},
    "projections":{
      "account":{"keys":["code","data","mid"]},
      "directory":{"fields":["code","data.subtitle.subtitles.lan","data.subtitle.subtitles.subtitle_url"],
                   "resourceField":"data.subtitle.subtitles.subtitle_url"}
    }
  })");
  std::cout<<"Synthetic policy contract passed\n";
#ifdef PHUB_TEST_REVIEWED_MEDIA
  const char* policies[]={
#include "contract_policy.inc"
  };
  for (const auto* policy:policies) {
    auto grant=PackageGrant(policy,"local",std::string(32,'a'),[&]{ return active; });
    Expect(phub::packages::Media(grant.app)!=nullptr);
  }
  std::cout<<"Reviewed media policies passed\n";
#endif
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
  {
    // The general request allowlist does not extend the media source policy.
    Json all=Json::object();
    for (const auto* name:{"Accept","Accept-Language","User-Agent","X-Requested-With","Content-Type",
        "X-Khronos","X-Helios","X-Medusa","X-SS-Stub","X-SS-Req-Ticket","X-Gorgon",
        "X-Argus","X-Ladon","X-XS-From-Web","X-SS-DP","X-TT-Request-Tag","X-TT-Store-Region",
        "X-TT-Store-Region-Src","X-VC-BDTuring-SDK-Version","LC","SDK-Version","X-Reading-Request",
        "Content-Encoding"}) all[name]="sample";
    all["ReFeReR"]=login+"/page";
    Expect(all.size()==24);
    int sent=0;
    auto request=[&](Json headers) {
      auto input=options;
      input["headers"]=std::move(headers);
      return call(page,"requestWithOptions",{login,input.dump()}).at("ok").get<bool>();
    };
    server=[&](const Request& req,const Guard&) {
      ++sent;
      if (sent==1) {
        Expect(req.headers.size()==25 && req.headers.at("referer")==login+"/page" &&
               req.headers.at("x-requested-with")=="sample");
        return Response{302,"","/next","",{}};
      }
      if (sent==2) {
        Expect(req.headers.size()==25 && req.headers.at("sdk-version")=="sample");
        return Response{302,"",api+"/next","",{}};
      }
      Expect(sent==3 && req.headers.size()==1 && req.headers.at("Cookie")=="session=test");
      return Response{200,R"({"code":0})","","",{}};
    };
    Expect(request(all) && sent==3);
    server=[&](const Request&,const Guard&) {
      ++sent;
      return Response{200,R"({"code":0})","","",{}};
    };
    Json limit=Json::object();
    size_t remaining=16384;
    for (const auto* name:{"accept","accept-language","user-agent","content-type"}) {
      size_t count=std::min<size_t>(4096,remaining-std::string(name).size());
      limit[name]=std::string(count,'x');
      remaining-=std::string(name).size()+count;
    }
    Expect(remaining==0 && request(limit));
    limit["content-type"]=limit["content-type"].get<std::string>()+"x";
    Expect(!request(limit));
    all["accept"]="duplicate";
    Expect(!request(all) && !request({{"SDK-version","a"},{"sdk-version","b"}}));
    auto duplicate=options.dump();
    duplicate.pop_back();
    duplicate+=R"(,"headers":{"Accept":"a","Accept":"b"}})";
    Expect(!call(page,"requestWithOptions",{login,duplicate}).at("ok").get<bool>());
    for (const auto* name:{"Cookie","authorization","Host","Range","Origin","Proxy-Authorization",
                          "Content-Length","Transfer-Encoding","Accept ","x-other"})
      Expect(!request({{name,"invalid"}}));
    for (const Json& value:Json::array({1,nullptr,false,"a\rb","a\nb","a\tb","\x7f","\xc3\xa9",
                                       std::string(4097,'x')})) Expect(!request({{"Accept",value}}));
    for (const auto* url:{"https://other.example.org/","http://login.example.com/",
                          "https://login.example.com/?private","https://login.example.com/#fragment"})
      Expect(!request({{"REFERER",url}}));
    for (const auto* name:{"Accept","X-Requested-With","LC","referer","user-agent"}) {
      auto extra=sources;
      extra.at(0)["headers"][name]="sample";
      Reject([&]{page->OpenMp4(src,extra.dump());});
    }
    auto oversized=sources;
    oversized.at(0)["headers"]["User-Agent"]=std::string(1025,'x');
    Reject([&]{page->OpenMp4(src,oversized.dump());});
    Expect(sent==4);
  }
  // A revoked audio-only session must also revoke control of the pair.
  {
    auto tied=grant;
    tied.media.insert(api);
    tied.cookie_media.insert(api);
    tied.remembered.clear();
    auto child=std::make_shared<Bridge>(tied);
    auto token=call(child,"createNetworkSession",{login,R"({"group":"account"})"}).at("sessionId").get<std::string>();
    auto split=fixture.at("splitTracks");
    split["audioSrc"]={{"src",api+"/sound.m4a"},{"sessionId",token}};
    auto control=child->OpenTracks(split["videoSrc"]["src"],"",split.dump()).current;
    control();
    Expect(call(child,"clearNetworkSession",{token})["ok"]);
    Reject(control);
  }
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
