#include "../helpers/business/roles.h"
#include "../helpers/business/public_replay.h"
#include "../helpers/packages.h"
#include <cassert>
#include <fstream>
#include <nlohmann/json.hpp>

int main(int argc,char** argv) {
  using namespace phub::local;
  using namespace phub::packages;
  using J=nlohmann::json;
  assert(argc==3);
  const std::string stage=argv[2], id="local:"+std::string(32,'a'), version(32,'b');
  J data;
  if (stage=="empty") {
    auto guest=Guest::Read("",false);
    guest.Create(id,"Player","P");
    data=J::parse(guest.Write());
    data["roles"][1]["sevenSeat"]="blue";
    data["roles"][1]["seatVersion"]=version;
    data["iceRole"]=id;
  } else std::ifstream(argv[1])>>data;
  auto guest=Guest::Read(data.dump(),false);
  if (stage=="other") guest.RolesFor("other").companion=id;
  auto removed=guest;
  removed.Remove(id,removed.Get(id).revision);
  const auto cleared=J::parse(removed.Write());
  assert(!cleared.contains("iceRole") && !cleared.contains("appRoles"));
  const auto saved=J::parse(guest.Write());
  const bool migrated=stage=="both" || stage=="removed" || stage=="restored";
  const bool bound=stage=="partial" || migrated;
  const bool installed=stage=="both" || stage=="restored";
  assert(std::string(legacyTableID)==(installed?"puzzle":""));
  assert(std::string(legacyCompanionID)==(installed || stage=="partial"?"runner":""));
  assert(saved.contains("iceRole")==!bound);
  assert(saved.at("roles")[1].contains("sevenSeat")==!migrated);
  assert(guest.RolesFor("runner").companion==(bound?id:kBuiltin));
  assert(guest.RolesFor("other").companion==(stage=="empty"?kBuiltin:id));
  assert(guest.RolesFor("twin").seats.empty());
  assert(guest.RolesFor("puzzle").seats.empty()==!migrated);
  assert((TableForHandle("game:"+version)!=nullptr)==installed);
  if (migrated) assert(guest.RolesFor("puzzle").seats.at(id).second==version);
  // Only the reviewed owner may interpret this historic record. Its twin
  // has identical code, seat names and release hashes.
  const auto archive=J::parse(R"({"steps":[{"detail":{"name":"gate","hidden":"secret"},"line":"private"}],
      "result":{"label":"end","hidden":"secret"}})");
  assert(PublicReplay::Describe("puzzle",archive,0)==(installed?"Found gate":"第 1 步"));
  assert(PublicReplay::Describe("puzzle",archive,1)=="end");
  assert(PublicReplay::Highlight("puzzle",archive["steps"][0])==installed);
  assert(PublicReplay::Describe("twin",archive,0)=="第 1 步");
  assert(!PublicReplay::Highlight("twin",archive["steps"][0]));
  if (installed) {
    assert(guest.RolesFor("puzzle").seats.at(id).first=="blue");
    assert(TableForHandle("game:"+version)==Table("puzzle"));
    assert(GameHandle("puzzle",version)=="game:"+version);
    assert(GameHandle("twin",version)=="game:twin:"+version);
    assert(Guest::Read(saved.dump(),false).Write()==guest.Write());
    auto conflict=saved;
    conflict["iceRole"]=kBuiltin;
    conflict["roles"][1]["sevenSeat"]="red";
    conflict["roles"][1]["seatVersion"]=std::string(32,'c');
    assert(Guest::Read(conflict.dump(),false).Write()==guest.Write());
  }
  std::ofstream(argv[1])<<saved.dump();
}
