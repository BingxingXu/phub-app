// Uses Flutter's actual codec types with two in-memory archives and no Windows UI.
#include "../helpers/business/game_replays.h"
#include <cassert>

using J = nlohmann::json;
using V = flutter::EncodableValue;
using Map = flutter::EncodableMap;
using List = flutter::EncodableList;
using phub::local::GameReplays;
using phub::packages::GameHandle;
namespace phub::local {
std::map<std::string,std::string> archives;
void GameArchive(const std::string& owner,const std::string& app,
                 const std::function<bool(std::string&)>& update) {
  assert(owner=="user");
  auto data=archives.at(app);
  if (update(data)) archives[app]=data;
}
}

int main() {
  using phub::local::archives;
  const std::string version(32,'a'),active(32,'b');
  for (auto name:{"red","blue"}) {
    J game={{"version",version},{"watch",false},{"time",std::string(name)=="blue" ? 200 : 100},
            {"result",{{"label","done"}}},{"steps",J::array({{{"summary",name},{"private","secret"}}})}};
    archives[name]=J::array({game,{{"version",active},{"time",99},{"records",J::array()}}}).dump();
  }
  using phub::local::PublicReplay;
  J events=J::parse(R"({"steps":[{"revision":1,"line":"start","flag":{"id":"one","private":"never"}},
    {"revision":2,"line":"end","flag":{"id":"two"}},{"revision":3,"summary":"modern","flag":{"id":"x"}}],
    "result":{"label":"done","recap":"extra","secret":"never"}})");
  assert(PublicReplay::Describe("red",events,1)=="Turn 2 end\nSeen one,two");
  assert(PublicReplay::Describe("red",events,2)=="modern");
  assert(PublicReplay::Describe("red",events,3)=="done\n\nextra");
  assert(PublicReplay::Describe("blue",events,3)=="done");
  assert(PublicReplay::Highlight("red",events.at("steps").front()));
  assert(!PublicReplay::Highlight("blue",events.at("steps").front()));
  assert(!PublicReplay::Highlight("red",events.at("steps").back()));
  events["steps"][1]["line"]={{"secret","never"}};
  assert(PublicReplay::Describe("red",events,1).find("never")==std::string::npos);
  const auto red=GameHandle("red",version),blue=GameHandle("blue",version);
  const auto list=GameReplays::Page("user",false,"list","",0);
  const auto& items=std::get<List>(std::get<Map>(list).at(V("items")));
  assert(items.size()==2 && std::get<std::string>(std::get<Map>(items[0]).at(V("id")))==blue);
  const auto read=GameReplays::Page("user",false,"read",red,0);
  assert(std::get<std::string>(std::get<Map>(read).at(V("text")))=="red");
  GameReplays::Page("user",true,"resume",GameHandle("blue",active),0);
  GameReplays::Page("user",true,"hide",red,0);
  List recent;
  std::set<std::string> played;
  GameReplays::Page("user",true,"list","",0,&recent,&played);
  assert(played.size()==2 && recent.size()==3);
  for (const auto& row:recent) assert(std::get<std::string>(std::get<Map>(row).at(V("handle")))!=red);
  const auto removed=GameReplays::Page("user",false,"delete",red,0);
  assert(std::get<List>(std::get<Map>(removed).at(V("items"))).size()==1);
  assert(J::parse(archives.at("blue")).size()==2);
  for (const auto& stale : {red,"game:"+version,"game:unknown:"+version}) {
    try { GameReplays::Page("user",false,"read",stale,0); assert(false); }
    catch (phub::local::Failure failure) { assert(std::string(failure.code)=="stale_entry"); }
  }
}
