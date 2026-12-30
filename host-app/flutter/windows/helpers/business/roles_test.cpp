#include "roles.h"
#include "../packages.h"
#include "../../../native/lynx/GameFeedback.h"
#include "cloud_chat.h"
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
  Transcript history;
  for (int i = 0; i < 101; ++i) {
    history.rows.push_back("user");
    history.rows.push_back("answer" + std::to_string(i));
  }
  assert(history.Replay("answer1") == "answer1");
  assert(history.Replay("answer100") == "answer100");
  Reject([&] { history.Replay("answer0"); });
  Reject([&] { history.Replay("user"); });
  Reject([&] { history.Replay("answer1 "); });
  Reject([&] { history.Replay(""); });
  assert(history.StoredMessage("user", "user") == "user");
  Reject([&] { history.StoredMessage("user", "answer1"); });
  Reject([&] { history.StoredMessage("system", "user"); });
  Reject([&] { history.StoredMessage("assistant", "answer0"); });
  std::cout << "Replay eligibility, replacement, stop and late callback checks passed\n";
}

void CheckThreads() {
  const std::string role = "local:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  const Target home{role, {}};
  auto guest = Guest::Read(R"({"version":2,"roles":[
    {"id":"phub.builtin.xiaopi","voice":false,"revision":1,"rows":["小皮","默认"]},
    {"id":"local:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","name":"春","persona":"安静",
     "voice":true,"revision":4,"rows":["旧问题","旧回答"]}
  ]})", false);
  Drafts drafts;
  assert(guest.Get(role).voice && guest.History(home, drafts).rows.back() == "旧回答");
  const auto before = guest.Write();
  const Target first{role, drafts.NewThread(guest, role, std::string(32, '1'))};
  assert(drafts.NewThread(guest, role, std::string(32, '2')) == first.thread);
  assert(guest.Conversations().size() == 2 && before == guest.Write());
  assert(guest.History(first, drafts).Recent(18).empty());
  Reject([&] { guest.History(first, Drafts{}); });
  Reject([&] { guest.History({kBuiltin, first.thread}, drafts); });
  Reject([&] { drafts.NewThread(guest, kBuiltin, first.thread); });
  Reject([&] { drafts.NewThread(guest, "missing", std::string(32, '8')); });
  Reject([&] { drafts.NewThread(guest, kBuiltin, "../other"); });
  // An unsuccessful send keeps the ephemeral handle available for retry.
  Reject([&] { guest.Append(first, drafts, 4, "失败", "", 10); });
  assert(before == guest.Write() && drafts.Contains(first));
  const std::string image(32, 'a');
  guest.Append(first, drafts, 4, "会话一", "回答一", 10, image);
  drafts.Forget(first);
  const Target second{role, drafts.NewThread(guest, role, std::string(32, '2'))};
  const auto parallel = guest.Get(role).revision;
  guest.Append(second, drafts, parallel, "会话二", "回答二", 20);
  drafts.Forget(second);
  // An unrelated write must not invalidate the first conversation's context.
  std::string prefix;
  for (int i = 0; i < 160; ++i) prefix += "🌙";
  guest.Append(first, drafts, parallel, "继续一", prefix + "后缀", 30);
  Reject([&] { guest.Append(first, drafts, parallel, "迟到", "回写", 40); });
  guest = Guest::Read(guest.Write(), false);
  assert(guest.History(first, drafts).Recent(4).front().image == image);
  assert(guest.History(first, drafts).Recent(3).front().image.empty());
  assert(guest.History(second, drafts).Recent(2).front().image.empty());
  auto cleared = guest;
  cleared.Clear(first);
  assert(cleared.Images().empty());
  const auto previews = guest.Conversations();
  assert(previews.size() == 4 && previews[0].target == first && previews[0].updated_at == 30);
  assert(previews[0].text == prefix && previews[1].target == second && previews[1].text == "回答二");
  assert(previews[2].target.thread.empty() && previews[3].target == home);
  assert(guest.History(first, drafts).rows.size() == 4);
  assert(guest.History(first, drafts).Replay("回答一") == "回答一");
  Reject([&] { guest.History(first, drafts).Replay("会话一"); });
  Reject([&] { guest.History(second, drafts).Replay("回答一"); });
  Reject([&] { guest.History(home, drafts).Replay("回答一"); });
  assert(guest.History(second, drafts).rows.size() == 2);
  assert(guest.History(home, drafts).rows.back() == "旧回答");
  Reject([&] { guest.History({role, "unknown"}, drafts); });
  Reject([&] { guest.History({kBuiltin, first.thread}, drafts); });
  Reject([&] { guest.Append({kBuiltin, first.thread}, drafts, 1, "x", "y", 50); });
  Reject([&] { guest.Clear({kBuiltin, first.thread}); });
  Reject([&] { drafts.NewThread(guest, kBuiltin, first.thread); });
  const auto pending = guest.Get(role).revision;
  guest.Clear(first);
  Reject([&] { guest.Append(first, drafts, pending, "迟到", "回写", 60); });
  Reject([&] { guest.History(first, drafts); });
  Reject([&] { guest.Clear(first); });
  guest.Clear(home);
  Reject([&] { guest.Append(home, drafts, pending, "迟到", "回写", 60); });
  assert(guest.History(home, drafts).rows.empty());
  assert(guest.History(second, drafts).rows.back() == "回答二");
  const auto editing = guest.Get(role).revision;
  guest.Edit(role, editing, "夏", "开朗");
  Reject([&] { guest.Append(second, drafts, editing, "迟到", "回写", 70); });
  auto invalid = nlohmann::json::parse(guest.Write());
  auto& threads = invalid["roles"][1]["threads"];
  threads.push_back(threads.front());
  Reject([&] { Guest::Read(invalid.dump(), false); });
  threads.back()["id"] = "bad";
  Reject([&] { Guest::Read(invalid.dump(), false); });
  const Target cancelled{role, drafts.NewThread(guest, role, std::string(32, '3'))};
  drafts.Forget(cancelled);
  Reject([&] { guest.Append(cancelled, drafts, guest.Get(role).revision, "迟到", "回写", 80); });
  const Target orphan{role, drafts.NewThread(guest, role, std::string(32, '4'))};
  guest.Remove(role, guest.Get(role).revision);
  drafts.Prune(guest);
  assert(!drafts.Contains(orphan) && guest.Conversations().size() == 1);
  assert(guest.Write().find("回答二") == std::string::npos);
  std::cout << "Windows v2 migration, threads, drafts, previews, stale commits and isolation passed\n";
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
  auto guest = Guest::Read("[]", false);
  assert(guest.engine == "local");
  guest.engine = "cloud";
  auto fresh = Guest::Read("", false);
  assert(fresh.systemVoice == "LTVOX" && Guest::Read(fresh.Write(),false).systemVoice == "LTVOX");
  assert(guest.systemVoice.empty());
  fresh.systemVoice = "MALE";
  fresh.roleVoices[kBuiltin] = "MALE";
  const auto migrated = Guest::Read(fresh.Write(), false);
  assert(migrated.systemVoice == "NEUTTS" && migrated.Narration(kBuiltin) == "NEUTTS");
  assert(!migrated.ValidNarration("MALE"));
  const std::string sampleKey(32,'a');
  guest.voiceSamples[sampleKey] = "录音";
  guest.systemVoice = "NEUTTS:" + sampleKey;
  const auto savedVoice = Guest::Read(guest.Write(),false);
  assert(savedVoice.systemVoice == guest.systemVoice && savedVoice.voiceSamples == guest.voiceSamples);
  guest.voiceSamples.clear();
  guest.systemVoice = std::string(64, 'c');
  assert(Guest::Read(guest.Write(), false).systemVoice == guest.systemVoice);
  guest.localModel = "phub-v4";
  assert(Guest::Read(guest.Write(), false).localModel == "phub-v4");
  guest.cloudModel = "id";
  assert(Guest::Read(guest.Write(), false).cloudModel == "id");
  assert(Guest::Read(guest.Write(), false).engine == "cloud");
  guest.engine = "custom";
  assert(Guest::Read(guest.Write(), false).engine == "custom");
  for (const auto& model : {"", "custom-id"}) {
    const auto media = ChatBody(kBuiltin, "", {{"user","prior"}}, "photo", "", model, "data:image/jpeg;base64,AQID");
    const auto& messages = media.at("messages");
    assert(messages.front().at("content") == "prior");
    const auto& parts = messages.back().at("content");
    assert(parts[0]["text"] == "photo");
    assert(parts[1]["image_url"]["url"] == "data:image/jpeg;base64,AQID");
  }
  auto body = ChatBody(kBuiltin, "test", {{"assistant","orphan"},{"user","q","private"},{"assistant","a"}},
                       "next", "scene");
  assert(body.at("messages").size() == 3 && body.dump().find("private") == std::string::npos);
  Reject([] { ChatBody("local:abc", "", {}, "a", ""); });
  Reject([] { ChatBody(kBuiltin, "", {}, "/score", ""); });
  std::atomic<bool> cancelled{false};
  std::string text;
  auto delta = [&](std::string value) { text += value; };
  ChatStream stream(cancelled, delta);
  stream.sse = true;
  std::string data = "event: delta\r\ndata: {\"text\":\"测试\"}\r\n\r\nevent: done\n\n";
  for (char c : data) stream.Feed(&c, 1);
  assert(stream.Finish() == "测试" && text == "测试");
  ChatStream partial(cancelled, delta);
  partial.sse = true;
  partial.Feed(data.data(), data.find("event: done"));
  Reject([&] { partial.Finish(); });
  ChatStream plain(cancelled, delta);
  const std::string json = R"({"reply":"plain"})";
  plain.Feed(json.data(), json.size());
  assert(plain.Finish() == "plain");
  const auto external = ChatBody("local:abc", "persona", {}, "next", "scene", "custom-id");
  assert(!external.contains("characterId") && external.at("messages").size() == 3);
  Reject([] { ChatBody("local:abc", "", {}, "/score", "", "model"); });
  ChatStream custom(cancelled, delta, true);
  custom.sse = true;
  const std::string chunks = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\ndata: [DONE]\n\n";
  for (char c : chunks) custom.Feed(&c, 1);
  assert(custom.Finish() == "你好");
  ChatStream unfinished(cancelled, delta, true);
  unfinished.sse = true;
  unfinished.Feed(chunks.data(), chunks.find("data: [DONE]"));
  Reject([&] { unfinished.Finish(); });
  ChatStream message(cancelled, delta, true);
  const std::string fallback = R"({"choices":[{"message":{"content":"answer"}}]})";
  message.Feed(fallback.data(), fallback.size());
  assert(message.Finish() == "answer");
  cancelled = true;
  Reject([&] { partial.Feed(data.data(), data.size()); });
}

void CheckPilot() {
  using phub::lynx_host::PilotDecision;
  const std::string decision = R"({"observation":"ice","actions":[{"id":"up","label":"上"}]})";
  auto frame = nlohmann::json{{"handle","seat"},{"decision", nlohmann::json::parse(decision)}}.dump();
  assert(PilotDecision::Parse("act", decision, "").actions.front() == "up");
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
  CheckThreads();
  CheckFeedback();
  CheckPlayback();
  Drafts drafts;
  const auto a = "local:" + std::string(32, 'a');
  const auto b = "local:" + std::string(32, 'b');
  auto guest = Guest::Read(R"(["你好","欢迎回来"])", true);
  assert(guest.Get(kBuiltin).home.rows.size() == 2 && guest.Get(kBuiltin).voice);
  Reject([&] { guest.Remove(kBuiltin, 0); });
  Reject([&] { guest.Edit(kBuiltin, 0, "x", "y"); });
  Reject([&] { guest.Create("local:../", "x", "y"); });
  Reject([&] { guest.Create(a, "　 ", "y"); });
  Reject([&] { guest.Create(a, "x", " \t "); });
  Reject([&] { guest.Create(a, std::string(65, 'x'), "y"); });
  Reject([&] { guest.Create(a, "x", std::string(2001, 'p')); });
  Reject([&] { Guest::Read(R"(["orphan"])", false); });
  guest.Create(a, "　太阳 ", " 慢慢说 ");
  assert(guest.Get(a).name == "太阳" && guest.Get(a).persona == "慢慢说");
  Reject([&] { guest.Create(a, "duplicate", "y"); });
  std::string persona;
  for (int i = 0; i < 60; ++i) persona += "🌙";
  guest.Create(b, "月亮", persona + "private");
  assert(guest.Get(b).Description() == persona);
  guest.SetVoice(a, true);
  guest.models[a] = {std::string(32,'b'),.85,.65,true,{.93,.78,1,0}};
  const auto loadedModel = Guest::Read(guest.Write(),false).models.at(a);
  assert(loadedModel.key == guest.models.at(a).key && loadedModel.scale == .85 &&
         loadedModel.motion == .65 && loadedModel.live && loadedModel.position == guest.models.at(a).position);
  guest.models[a].key = "../bad";
  Reject([&] { Guest::Read(guest.Write(),false); });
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
    auto selected = Guest::Read(played.Write(),false);
    assert(selected.RolesFor("sample-companion").companion == a);
    selected.Remove(a,selected.Get(a).revision);
    assert(selected.RolesFor("sample-companion").companion == kBuiltin);
    played.RolesFor("sample-table").seats[a] = {"A",std::string(32,'a')};
    const auto game = "game:" + std::string(32,'b');
    for (char i='1'; i<='4'; ++i)
      played.AddExperience({std::string(32,i),game,a,std::string("line") + i,true});
    played.RolesFor("other").seats[b] = {"A",std::string(32,'b')};
    played.RolesFor("other").seats[a] = {"blue",std::string(32,'c')};
    auto restored = Guest::Read(played.Write(),false);
    assert(restored.RolesFor("other").seats.at(a).first == "blue");
    assert(restored.RolesFor("other").companion == kBuiltin);
    auto legacy = nlohmann::json::parse(played.Write());
    legacy.erase("appRoles");
    legacy["iceRole"] = a;
    for (auto& role : legacy["roles"]) if (role.at("id") == a) {
      role["sevenSeat"] = seat;
      role["seatVersion"] = std::string(32,'a');
    }
    const auto migrated = Guest::Read(legacy.dump(),false);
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
    assert(restored.ChatScene(b,"rain") == "rain");
    assert(restored.ChatScene(a,"rain").find("line4\nline3\nline2") != std::string::npos);
    assert(restored.ChatScene(a,"").find("line1") == std::string::npos);
    restored.experiences.front().approved = false;
    assert(restored.ChatScene(a,"").find("line4") == std::string::npos);
    Reject([&] { restored.AddExperience({std::string(32,'5'),game,a,std::string(121,'x'),true}); });
    const auto otherGame = "game:another:"+std::string(32,'c');
    restored.AddExperience({std::string(32,'6'),otherGame,a,"independent",true});
    assert(Guest::Read(restored.Write(),false).experiences.front().game==otherGame);
    Reject([&] { restored.AddExperience({std::string(32,'7'),"game:../app:"+std::string(32,'c'),a,"wrong",true}); });
    played.RolesFor("sample-table").seats[b] = {"A",std::string(32,'b')};
    Reject([&] { Guest::Read(played.Write(),false); });
  }
  guest.roleVoices[a] = "TINY_MALE";
  assert(Guest::Read(guest.Write(),false).Narration(a) == "TINY_MALE");
  assert(!guest.ValidNarration("NEUTTS:missing") && !guest.ValidNarration("CHAT:sample"));
  assert(guest.Narration(b).empty());
  guest.Append({a, {}}, drafts, 0, "第一句", "答复甲", 100);
  guest.Append({b, {}}, drafts, 0, "第二句", "答复乙", 100);
  guest.Edit(a, 1, "新太阳", "快点说");
  Reject([&] { guest.Append({a, {}}, drafts, 1, "stale", "answer", 100); });
  Reject([&] { guest.Remove(a, 1); });
  guest = Guest::Read(guest.Write(), false);
  assert(guest.Get(kBuiltin).voice && guest.Get(a).voice && !guest.Get(b).voice);
  assert(guest.Get(a).name == "新太阳" && guest.Get(a).persona == "快点说");
  assert(guest.Get(a).home.Recent(1).front().role == "assistant");
  assert(guest.Get(a).home.Recent(1).front().text == "答复甲");
  assert(guest.Get(b).home.Recent(2).front().text == "第二句");
  Reject([&] { guest.Get(a).home.Recent(201); });
  guest.Clear({b, {}});
  Reject([&] { guest.Append({b, {}}, drafts, 1, "stale", "answer", 100); });
  assert(guest.Get(b).home.Recent(50).empty());
  auto archived = guest;
  archived.ArchiveRole(a, 2);
  archived = Guest::Read(archived.Write(), false);
  assert(archived.Write().find("快点说") == std::string::npos);
  const auto source = archived.Archives().front().first;
  assert(source.removed && source.name == "新太阳");
  auto discarded = archived;
  discarded.ChangeArchive(source, {});
  assert(discarded.Write().find("答复甲") == std::string::npos);
  const Target moved{b, std::string(32, 'd')};
  archived.ChangeArchive(source, moved);
  Reject([&] { archived.ChangeArchive(source, {}); });
  assert(Guest::Read(archived.Write(), false).History(moved, drafts).rows.back() == "答复甲");
  guest.Remove(a, 2);
  assert(guest.Write().find("答复甲") == std::string::npos);
  Reject([&] { guest.Get(a); });
  Reject([&] { guest.Append({a, {}}, drafts, 2, "stale", "answer", 100); });
  assert(guest.Get(kBuiltin).home.rows.size() == 2);
  for (int i = 0; i < 31; ++i) {
    auto suffix = std::to_string(100 + i);
    guest.Create("local:" + std::string(29, '0') + suffix, "n", "p");
  }
  Reject([&] { guest.Create(a, "x", "y"); });
  assert(Guest::Read(guest.Write(), false).Roles().size() == 33);
  Card card;
  card.id = "public.one";
  card.name = "海风";
  card.persona = "真诚";
  card.tags = {"海"};
  card.greeting = "欢迎";
  card.portrait = std::string(64, 'a');
  card.voice_hash = std::string(64, 'b');
  assert(!CardId("local:one") && !CardId("../bad") && !CardId(kBuiltin));
  guest.InstallCard(card);
  guest.InstallCard(card);
  assert(guest.Roles().size() == 34);
  guest.Edit(card.id, guest.Get(card.id).revision, "个性化", "修改", "新的开场白");
  Reject([&] { guest.SetPhoto(card.id, "file:///tmp/not-allowed"); });
  guest.SetPhoto(card.id, "data:image/jpeg;base64,AQID");
  guest.Append({card.id, {}}, drafts, guest.Get(card.id).revision, "你好", "旧记录", 500);
  guest.ArchiveRole(card.id, guest.Get(card.id).revision, false);
  guest = Guest::Read(guest.Write(), false);
  Reject([&] { guest.Get(card.id); });
  guest.InstallCard(card);
  guest = Guest::Read(guest.Write(), false);
  assert(guest.Get(card.id).home.rows.back() == "旧记录");
  assert(guest.Get(card.id).name == "个性化" && guest.Get(card.id).original == "真诚");
  assert(guest.Get(card.id).greeting == "新的开场白");
  assert(guest.Get(card.id).voice_hash == card.voice_hash);
  assert(guest.Get(card.id).photo == "data:image/jpeg;base64,AQID");
  guest.ArchiveRole(card.id, guest.Get(card.id).revision, true);
  guest.InstallCard(card);
  assert(guest.Get(card.id).photo.empty() && guest.Get(card.id).name == card.name);
  assert(guest.Get(card.id).portrait == card.portrait && guest.Get(card.id).tags == card.tags);
  std::cout << "Guest migration, limits, editing, isolation, stale turns, deletion and reopen passed\n";
}
