#include "roles.h"
#include "replay_memory.h"
#include "game_rig.h"
#include "../packages.h"
#include "../../../native/lynx/GameFeedback.h"
#include "../lynx/pilot_decision.h"
#include "scan_locator.h"
#include "playback.h"

#include <cassert>
#include <iostream>
#include <memory>
#include <nlohmann/json.hpp>

using namespace phub::local;
template<class F>
void Reject(F op) {
  try { op(); } catch (Failure) { return; }
  assert(false);
}

void CheckFeedback() {
  phub::GameFeedback library;
  const std::string base = "掉命|损失一条生命|继续 别急|歇会\n解锁|成功解锁|好样的|继续\n";
  const std::string csv = "关键词,回复\n解锁,太好了\n成功解锁,\"漂亮,继续\"\n成功解锁,真棒\n";
  using phub::lynx_host::PilotDecision;
  const auto event=PilotDecision::Headline(R"({"事件":"成功解锁","事实":"尚未过关"})");
  assert(event=="成功解锁" && PilotDecision::Headline(R"({"headline":"hit"})")=="hit");
  const auto line = library.Reply(event,csv,base);
  assert(line == "漂亮,继续");
  library.Remember(line);
  assert(library.Reply(event,csv,base) == "真棒");
  assert(library.Reply(PilotDecision::Headline("损失一条生命。成功解锁"),csv,base) == "继续。");
  assert(library.Reply(event,"",base) == "好样的。");
  assert(library.Reply("本局结束","场景,候选回复,场景检索词\n比赛,下次再见,结束|结局",base) == "下次再见");
  assert(library.Reply(PilotDecision::Headline(R"({"事实":"成功解锁"})"),csv,base).empty());
  library.Reset();
  assert(library.Reply(event,csv,base) == line);
}

void CheckPlayback() {
  Playback<std::unique_ptr<int>> playback;
  const auto generation = playback.Generation();
  playback.Begin(41, std::make_unique<int>(1));
  auto replaced = playback.Stop();
  assert(replaced && *replaced == 1 && generation != playback.Generation());
  playback.Begin(42, std::make_unique<int>(2));
  assert(!playback.End(41));
  const auto done = playback.End(42);
  assert(done && *done == 2 && !playback.End(42) && !playback.Stop());
  playback.Begin(43, std::make_unique<int>(3));
  assert(playback.Stop() && !playback.End(43));
  std::cout << "Playback replacement, stop and late callback checks passed\n";
}

void CheckProfileStorage() {
  auto guest = Guest::Read("");
  const auto id = "local:" + std::string(32, 'd');
  guest.Create(id, "春", "安静");
  guest.SetVoice(id, true);
  const auto profile = nlohmann::json::parse(guest.Write());
  assert(profile.at("version") == 1 && !profile.contains("removed"));
  for (const auto& role : profile.at("roles")) {
    assert(!role.contains("rows") && !role.contains("images") && !role.contains("threads"));
  }
  auto reopened = Guest::Read(profile.dump());
  assert(reopened.Get(id).voice && reopened.Get(id).persona == "安静");
  auto old = profile;
  old["version"] = 5;
  Reject([&] { Guest::Read(old.dump()); });
  Reject([] { Guest::Read("[]"); });
}

void CheckCompanionAccess() {
  const auto owner=std::string(64,'a');
  const auto initial=CompanionAccess::Read(owner,{});
  assert(initial.allowed && initial.Matches(CompanionAccess::Read(owner,{})));
  assert(!initial.Matches(CompanionAccess::Read("",{})));
  const CompanionAccess off{owner,std::string(32,'1'),false};
  const auto disabled=CompanionAccess::Read(owner,off.Write());
  assert(!disabled.allowed && !initial.Matches(disabled) && !disabled.Matches(disabled));
  const CompanionAccess on{owner,std::string(32,'2'),true};
  const auto enabled=CompanionAccess::Read(owner,on.Write());
  // A worker may miss the disabled interval but its old approval is stale.
  assert(enabled.allowed && on.Matches(enabled) && !initial.Matches(enabled));
  assert(!on.Matches(CompanionAccess::Read(std::string(64,'b'),on.Write())));
  Reject([&]{ CompanionAccess::Read(owner,"1"); });
  Reject([&]{ CompanionAccess::Read(owner,"2"+std::string(32,'1')); });
  Reject([&]{ CompanionAccess::Read(owner,"1"+std::string(32,'z')); });
}

void CheckLexicon() {
  auto state = Lexicon::Read({});
  assert(!state.enabled && state.csv.empty());
  const std::string source = "加油,稳住";
  const std::vector<uint8_t> csv(source.begin(), source.end());
  state.Update("install", false, csv);
  state.Update("set", true, {});
  state = Lexicon::Read(state.Write());
  Reject([&] { state.Update("install", false, {}); });
  Reject([&] { state.Update("install", false, std::vector<uint8_t>(Lexicon::limit + 1)); });
  Reject([&] { state.Update("unknown", false, {}); });
  Reject([] { Lexicon::Read("invalid"); });
  assert(state.enabled && state.csv == csv);
  state.Update("remove", false, {});
  state = Lexicon::Read(state.Write());
  assert(state.enabled && state.csv.empty());
}

void CheckScan() {
  const std::string origin = "https://workbench.example:8443";
  const std::string id = "00000000-0000-0000-0000-000000000001";
  const std::string path = "/distribution/v1/apps/" + id;
  const auto scan = ScanLocator::Parse(origin + path + "/manifest", origin);
  Reject([&] { ScanLocator::Parse("https://workbench.example" + path + "/manifest", origin); });
  Reject([&] { ScanLocator::Parse(origin + path + "/manifest?token=x", origin); });
  const auto dev = origin + "/development/v2/apps/" + id + "/" + id + "/" + id + ".123." + std::string(43, 'A');
  assert(ScanLocator::Parse(dev + ".4/manifest", origin).build == id);
  Reject([&] { ScanLocator::Parse(dev + ".16/manifest", origin); });
  const auto url = origin + path + "/assets/" + id + "/main.lynx.bundle";
  nlohmann::json file{{"path", "main.lynx.bundle"}, {"url", url}, {"bytes", 123}, {"sha256", std::string(64, 'a')}};
  nlohmann::json manifest{{"schemaVersion", 1}, {"public", true}, {"entrypoint", "main.lynx.bundle"},
                           {"appId", id}, {"releaseId", id}, {"buildId", id}, {"files", {file}}};
  assert(scan.Entry(manifest, origin, false).second == 123);
  manifest["files"].push_back(file);
  Reject([&] { scan.Entry(manifest, origin, false); });
}

void CheckCloud() {
  auto guest = Guest::Read("");
  assert(guest.engine == "local");
  guest.engine = "cloud";
  auto fresh = Guest::Read("");
  assert(fresh.systemVoice == "LTVOX" && Guest::Read(fresh.Write()).systemVoice == "LTVOX");
  assert(guest.systemVoice == "LTVOX");
  fresh.systemVoice = "MALE";
  fresh.roleVoices[kBuiltin] = "MALE";
  const auto migrated = Guest::Read(fresh.Write());
  assert(migrated.systemVoice == "NEUTTS" && migrated.Narration(kBuiltin) == "NEUTTS");
  assert(!migrated.ValidNarration("MALE"));
  const std::string sampleKey(32,'a');
  guest.voiceSamples[sampleKey] = "录音";
  guest.systemVoice = "NEUTTS:" + sampleKey;
  const auto savedVoice = Guest::Read(guest.Write());
  assert(savedVoice.systemVoice == guest.systemVoice && savedVoice.voiceSamples == guest.voiceSamples);
  guest.voiceSamples.clear();
  guest.systemVoice = std::string(64, 'c');
  assert(Guest::Read(guest.Write()).systemVoice == guest.systemVoice);
  guest.localModel = "phub-v4";
  assert(Guest::Read(guest.Write()).localModel == "phub-v4");
  guest.catalogDefault = "recommended";
  guest.catalogUpdated = 1800000000000LL;
  const auto cached = Guest::Read(guest.Write());
  assert(cached.catalogDefault == "recommended" && cached.catalogUpdated == guest.catalogUpdated);
  assert(cached.cloudModel.empty());
  guest.cloudModel = "id";
  assert(Guest::Read(guest.Write()).cloudModel == "id");
  assert(Guest::Read(guest.Write()).engine == "cloud");
  guest.engine = "custom";
  assert(Guest::Read(guest.Write()).engine == "custom");
}

void CheckPilot() {
  using phub::lynx_host::PilotDecision;
  using J = nlohmann::json;
  auto guest = Guest::Read("");
  const auto id = "local:" + std::string(32,'f');
  guest.Create(id,"小冬","冷静");
  guest.RolesFor("game").companion = id;
  Card fallback;
  fallback.id="description-only";
  fallback.name="角色";
  fallback.description="简介";
  guest.InstallCard(fallback);
  const auto& profile=guest.Get(fallback.id);
  assert(profile.persona=="简介" && profile.Prompt().empty() && profile.original.empty());
  for (const auto& engine : {"cloud","custom","local"}) {
    guest.engine = engine;
    GameGrant active{engine,"private-revision",id,"小冬","冷静","game"};
    auto step = active.LocalStep(true);
    assert(step.engine=="local" && step.revision.empty());
    J request{{"task","decision"}};
    step.Apply(guest,request);
    assert(request.at("name")=="小冬" && request.at("persona")=="" && request.at("override")=="冷静");
    assert(request.at("engine")=="local" && request.at("context").is_object());
    assert(request.dump().find("private-revision")==std::string::npos);
    if (guest.engine!="local") Reject([&]{ active.Apply(guest,request); });
    J advice{{"task","companion"}};
    step.Apply(guest,advice);
    assert(advice.at("engine")=="local" && advice.at("name")=="小冬");
    active.Apply(guest,advice);
    assert(advice.at("engine")==engine);
    J off{{"task","decision"}};
    active.LocalStep(false).Apply(guest,off);
    assert(off.at("engine")=="local" && !off.contains("persona") && !off.contains("name"));
    guest.RolesFor("game").companion = kBuiltin;
    Reject([&]{ step.Apply(guest,request); });
    guest.RolesFor("game").companion = id;
    request["context"] = J::array();
    Reject([&]{ step.Apply(guest,request); });
  }
  Card card;
  card.id="demo";
  card.name="海";
  card.persona="原始";
  card.description="公开介绍";
  card.scenario="私密场景";
  guest.InstallCard(card);
  assert(guest.Get(card.id).Prompt().empty());
  guest.Edit(card.id,guest.Get(card.id).revision,"海风","编辑","私密问候");
  guest.SetScenario(card.id,"私密改动");
  guest.RolesFor("game").seats[card.id]={"A","v1"};
  GameGrant seat;
  seat.role=card.id;
  seat.appId="game";
  seat.seat="A";
  seat.seatVersion="v1";
  J sealed{{"task","decision"},{"context",{{"seatId","A"}}}};
  seat.Apply(guest,sealed);
  assert(sealed.at("persona")=="原始" && sealed.at("override")=="编辑" && sealed.at("name")=="海风");
  assert(sealed.at("description")=="公开介绍" && sealed.dump().find("私密")==std::string::npos);
  assert(!sealed.contains("role") && !sealed.contains("history") && !sealed.contains("scenario"));
  guest.RolesFor("game").seats[card.id].second="v2";
  Reject([&]{ seat.Apply(guest,sealed); });
  guest.RolesFor("game").companion=card.id;
  GameGrant active{"local","",card.id,"海风","编辑","game"};
  J listening{{"task","companion"}};
  active.Apply(guest,listening);
  assert(listening.at("override")=="编辑" && listening.dump().find("私密")==std::string::npos);
  guest.Edit(card.id,guest.Get(card.id).revision,"海风","","");
  assert(guest.Get(card.id).Prompt().empty());
  Reject([&]{ active.Apply(guest,listening); });
  const std::string decision = R"({"observation":"ice","actions":[{"id":"up","label":"上"}]})";
  auto frame = nlohmann::json{{"handle","seat"},{"decision", nlohmann::json::parse(decision)}}.dump();
  assert(PilotDecision::Parse("act", decision, "").actions.front().at("id") == "up");
  assert(PilotDecision::Parse("seatAction", frame, "seat").prompt.find("handle") == std::string::npos);
  Reject([&] { PilotDecision::Parse("seatAction", frame, "other"); });
  Reject([&] { PilotDecision::Parse("play", std::string(2001, 'a'), ""); });
  Reject([&] { PilotDecision::Parse("act", R"({"observation":"ice","actions":[{"id":"a|b","label":"x"}]})", ""); });
}

int main() {
  CheckPilot();
  CheckCloud();
  CheckScan();
  CheckLexicon();
  CheckCompanionAccess();
  CheckProfileStorage();
  CheckFeedback();
  CheckPlayback();
  const auto a = "local:" + std::string(32, 'a');
  const auto b = "local:" + std::string(32, 'b');
  auto guest = Guest::Read("");
  guest.SetVoice(kBuiltin, true);
  Reject([&] { guest.Remove(kBuiltin, 0); });
  Reject([&] { guest.Edit(kBuiltin, 0, "x", "y"); });
  Reject([&] { guest.Create("local:../", "x", "y"); });
  Reject([&] { guest.Create(a, "　 ", "y"); });
  Reject([&] { guest.Create(a, "x", " \t "); });
  Reject([&] { guest.Create(a, std::string(65, 'x'), "y"); });
  Reject([&] { guest.Create(a, "x", std::string(2001, 'p')); });
  Reject([&] { Guest::Read(R"(["orphan"])"); });
  guest.Create(a, "　太阳 ", " 慢慢说 ");
  assert(guest.Get(a).name == "太阳" && guest.Get(a).persona == "慢慢说");
  Reject([&] { guest.Create(a, "duplicate", "y"); });
  std::string persona;
  for (int i = 0; i < 60; ++i) persona += "🌙";
  guest.Create(b, "月亮", persona + "private");
  assert(guest.Get(b).Description() == persona);
  guest.SetVoice(a, true);
  guest.models[a] = {std::string(32,'b'),.85,.65,true,{.93,.78,1,0}};
  const auto loadedModel = Guest::Read(guest.Write()).models.at(a);
  assert(loadedModel.key == guest.models.at(a).key && loadedModel.scale == .85 &&
         loadedModel.motion == .65 && loadedModel.live && loadedModel.position == guest.models.at(a).position);
  guest.models[a].key = "../bad";
  Reject([&] { Guest::Read(guest.Write()); });
  guest.models.clear();
  {
    using namespace phub::packages;
    const auto* table = Table(legacyTableID);
    assert(!*legacyTableID || (table && !table->seats.empty()));
    const std::string seat = table ? table->seats.front() : "sample";
    const std::string unrelated = std::string(legacyTableID) == "other" ? "second" : "other";
    auto played = guest;
    played.RolesFor("sample-companion").companion = a;
    auto encoded = nlohmann::json::parse(played.Write());
    assert(!encoded.contains("iceRole"));
    assert(encoded.at("appRoles").at("sample-companion").at("companion") == a);
    auto selected = Guest::Read(played.Write());
    assert(selected.RolesFor("sample-companion").companion == a);
    selected.Remove(a,selected.Get(a).revision);
    assert(selected.RolesFor("sample-companion").companion == kBuiltin);
    played.RolesFor("sample-table").seats[a] = {"A",std::string(32,'a')};
    nlohmann::json archive = {{"bindings",{{"A",std::string(32,'a')}}},
        {"steps",nlohmann::json::array({{{"seat","A"},{"line","最后一次"}}})}};
    auto page = ReplayMemory(played,"sample-table","棋局",archive,false,"","");
    assert(page.at("offers").size()==1 && !page.contains("write"));
    auto approved = ReplayMemory(played,"sample-table","棋局",archive,true,"A"," 新经历 ");
    assert(approved.at("write").at("role")==a && approved.at("write").at("text")=="新经历");
    Reject([&] { ReplayMemory(played,"other","棋局",archive,true,"A","经历"); });
    const auto game = "game:" + std::string(32,'b');
    for (char i='1'; i<='4'; ++i)
      played.AddExperience({std::string(32,i),game,a,std::string("line") + i,true});
    played.RolesFor("other").seats[b] = {"A",std::string(32,'b')};
    played.RolesFor("other").seats[a] = {"blue",std::string(32,'c')};
    auto restored = Guest::Read(played.Write());
    assert(restored.RolesFor("other").seats.at(a).first == "blue");
    assert(restored.RolesFor("other").companion == kBuiltin);
    auto legacy = nlohmann::json::parse(played.Write());
    legacy.erase("appRoles");
    legacy["iceRole"] = a;
    for (auto& role : legacy["roles"]) if (role.at("id") == a) {
      role["sevenSeat"] = seat;
      role["seatVersion"] = std::string(32,'a');
    }
    const auto migrated = Guest::Read(legacy.dump());
    const auto after = nlohmann::json::parse(migrated.Write());
    if (*legacyCompanionID) {
      assert(migrated.RolesFor(legacyCompanionID).companion == a);
      assert(!after.contains("iceRole"));
    } else assert(after.at("iceRole") == a);
    if (table) {
      assert(migrated.RolesFor(legacyTableID).seats.at(a).first == seat);
      assert(migrated.Write().find("sevenSeat") == std::string::npos);
    } else assert(migrated.Write().find("sevenSeat") != std::string::npos);
    assert(migrated.RolesFor(unrelated).seats.empty());
    assert(restored.RolesFor("sample-table").seats == played.RolesFor("sample-table").seats);
    assert(restored.ApprovedMemories(b).empty());
    assert(restored.ApprovedMemories(a) == std::vector<std::string>({"line4", "line3", "line2", "line1"}));
    restored.experiences.front().approved = false;
    assert(restored.ApprovedMemories(a) == std::vector<std::string>({"line3", "line2", "line1"}));
    Reject([&] { restored.AddExperience({std::string(32,'5'),game,a,std::string(121,'x'),true}); });
    const auto otherGame = "game:another:"+std::string(32,'c');
    restored.AddExperience({std::string(32,'6'),otherGame,a,"independent",true});
    assert(Guest::Read(restored.Write()).experiences.front().game==otherGame);
    Reject([&] { restored.AddExperience({std::string(32,'7'),"game:../app:"+std::string(32,'c'),a,"wrong",true}); });
    played.RolesFor("sample-table").seats[b] = {"A",std::string(32,'b')};
    Reject([&] { Guest::Read(played.Write()); });
  }
  guest.roleVoices[a] = "TINY_MALE";
  assert(Guest::Read(guest.Write()).Narration(a) == "TINY_MALE");
  assert(!guest.ValidNarration("NEUTTS:missing") && !guest.ValidNarration("CHAT:sample"));
  assert(guest.Narration(b).empty());
  guest.Edit(a, 0, "新太阳", "快点说");
  Reject([&] { guest.Remove(a, 0); });
  guest = Guest::Read(guest.Write());
  assert(guest.Get(kBuiltin).voice && guest.Get(a).voice && !guest.Get(b).voice);
  assert(guest.Get(a).name == "新太阳" && guest.Get(a).persona == "快点说");
  guest.ArchiveRole(a, 1);
  guest = Guest::Read(guest.Write());
  assert(guest.Write().find("快点说") == std::string::npos);
  Reject([&] { guest.Get(a); });
  for (int i = 0; i < 31; ++i) {
    auto suffix = std::to_string(100 + i);
    guest.Create("local:" + std::string(29, '0') + suffix, "n", "p");
  }
  Reject([&] { guest.Create(a, "x", "y"); });
  assert(Guest::Read(guest.Write()).Roles().size() == 33);
  Card card;
  card.id = "public.one";
  card.name = "海风";
  card.persona = "真诚";
  card.scenario = "原场景";
  card.tags = {"海"};
  card.greeting = "欢迎";
  card.portrait = std::string(64, 'a');
  card.voice_hash = std::string(64, 'b');
  assert(!CardId("local:one") && !CardId("../bad") && !CardId(kBuiltin));
  {
    auto market = guest;
    market.InstallCard(card);
    market = Guest::Read(market.Write());
    market.ArchiveRole(card.id, market.Get(card.id).revision, false);
    market = Guest::Read(market.Write());
    auto changed = card;
    changed.name = "新名字";
    changed.greeting = "市场新问候";
    market.InstallCard(changed);
    assert(market.Get(card.id).name == changed.name && market.Get(card.id).greeting == changed.greeting);
  }
  guest.InstallCard(card);
  guest.InstallCard(card);
  assert(guest.Roles().size() == 34);
  guest.Edit(card.id, guest.Get(card.id).revision, "个性化", "修改", "新的开场白");
  guest.SetScenario(card.id,"编辑场景");
  Reject([&] { guest.SetScenario(card.id,std::string(2001, 'a')); });
  Reject([&] { guest.SetPhoto(card.id, "file:///tmp/not-allowed"); });
  guest.SetPhoto(card.id, "data:image/jpeg;base64,AQID");
  guest.ArchiveRole(card.id, guest.Get(card.id).revision, false);
  guest = Guest::Read(guest.Write());
  Reject([&] { guest.Get(card.id); });
  guest.InstallCard(card);
  guest = Guest::Read(guest.Write());
  assert(guest.Get(card.id).name == "个性化" && guest.Get(card.id).original == "真诚");
  assert(guest.Get(card.id).greeting == "新的开场白");
  assert(guest.Get(card.id).scenario=="原场景" && guest.Get(card.id).scenarioEdit=="编辑场景");
  assert(guest.Get(card.id).voice_hash == card.voice_hash);
  assert(guest.Get(card.id).photo == "data:image/jpeg;base64,AQID");
  guest.ArchiveRole(card.id, guest.Get(card.id).revision, true);
  guest.InstallCard(card);
  assert(guest.Get(card.id).photo.empty() && guest.Get(card.id).name == card.name);
  assert(guest.Get(card.id).portrait == card.portrait && guest.Get(card.id).tags == card.tags);
  std::cout << "Role storage, limits, editing, isolation, stale revisions, deletion and reopen passed\n";
}
