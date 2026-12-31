#include "../helpers/business/owner_market.h"
#include <cassert>
using namespace phub::local;
using Json = nlohmann::json;

int main() {
  const std::string site = "https://example.invalid";
  const std::string app = "aaaaaaaa-1111-2222-3333-444444444444";
  const std::string release = "bbbbbbbb-1111-2222-3333-444444444444";
  const std::string build = "cccccccc-1111-2222-3333-444444444444";
  const auto login = HostCore("grant", {{"action","password"},{"email","test@example.invalid"},{"password"," p "}});
  assert(login.at("path") == "auth/v1/token?grant_type=password" && login.at("body").at("password") == " p ");
  Json identity{{"user",{{"id",app}}},{"access_token","a"},{"refresh_token","r"},{"expires_in",3600}};
  const auto session = HostCore("session", {{"response",identity},{"now",1}});
  assert(session.at("expiry") == 3601 && session.at("id") == app);
  identity["user"]["id"] = release;
  try {
    HostCore("session", {{"response",identity},{"previous",session},{"now",2}});
    assert(false);
  } catch (const Failure& error) { assert(std::string(error.code) == "invalid"); }
  const auto path = "/distribution/v1/apps/"+app;
  const auto asset = site+path+"/assets/"+release+"/main.lynx.bundle";
  Json row{{"id",app},{"name","Renamed"},{"manifestUrl",site+path+"/manifest"},
           {"releaseId",release},{"buildId",build}};
  Json file{{"path","main.lynx.bundle"},{"bytes",4},{"sha256",std::string(64,'a')},{"url",asset}};
  Json manifest{{"appId",app},{"buildId",build},{"releaseId",release},{"schemaVersion",1},
                {"entrypoint","main.lynx.bundle"},{"files",Json::array({file})}};
  const auto locator = ScanLocator::Parse(site+path+"/manifest",site);
  auto web=manifest;
  web["entrypoint"]="index.html";
  web["public"]=true;
  web["artifactType"]="minigame";
  web["miniGame"]={{"protocol",1},{"engine","none"},{"renderer","web"},{"mode","html"},
                   {"deviceOrientation","portrait"},{"webOnly",true}};
  web["files"][0]["path"]="index.html";
  web["files"][0]["url"]=site+path+"/assets/"+release+"/index.html";
  assert(locator.Entry(web,site,false,true).second==4);
  auto reject=[&](const Json& value,bool isWeb=true) {
    try { locator.Entry(value,site,false,isWeb); assert(false); } catch (Failure) {}
  };
  reject(web,false);
  for (auto key:{"engine","renderer","mode","deviceOrientation","webOnly","protocol"}) {
    auto bad=web;
    bad["miniGame"][key]="invalid";
    reject(bad);
  }
  auto bad=web;
  bad["files"][0]["url"]=asset;
  reject(bad);
  bad=web;
  bad["public"]=false;
  reject(bad);
  bool revoked=false, loop=false;
  int reads=0;
  auto fetch = [&](const std::string& requested) -> Json {
    if (requested==path+"/manifest") { ++reads; return manifest; }
    if (requested=="/api/host/market/private?limit=50" || loop)
      return {{"apps",Json::array()},{"nextCursor",release}};
    assert(requested=="/api/host/market/private?limit=50&after="+release);
    return {{"apps",revoked ? Json::array() : Json::array({row})}};
  };
  auto resolve = [&](const std::string& project) -> std::string { return project==app ? "local" : ""; };
  auto pinned = [](const std::string& target, const std::pair<std::string,int>& entry) {
    return target=="local" && entry.first==std::string(64,'a') && entry.second==4;
  };
  auto list = OwnerListings(site,fetch,resolve);
  assert(list.size()==1 && list[0].target=="local");
  auto open = [&]() { return OpenOwner(site,list[0],fetch,resolve,pinned); };
  auto denied = [&]() { try { open(); assert(false); } catch (const Failure&) {} };
  assert(open()=="local" && reads==1);
  revoked=true;
  denied();
  revoked=false;
  row["buildId"]=app;
  denied();
  row["buildId"]=build;
  row["manifestUrl"]="https://other.invalid"+path+"/manifest";
  denied();
  row["manifestUrl"]=site+path+"/manifest";
  assert(reads==1);
  manifest["public"]=true;
  denied();
  manifest.erase("public");
  manifest["releaseId"]=build;
  denied();
  manifest["releaseId"]=release;
  manifest["files"][0]["sha256"]=std::string(64,'b');
  denied();
  loop=true;
  denied();
}
