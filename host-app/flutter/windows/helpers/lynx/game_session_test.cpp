#include "game_session.h"
#include "../business/public_replay.h"
#include <cassert>
#include <map>

namespace phub::local {
std::string Scope() {
  static int next = 0;
  return std::to_string(++next);
}
std::map<std::string,std::string> archives;
std::map<std::string,SeatRole> roles;
std::string backup;
bool failBackup = false;
void BackupGameSave(const std::string& owner,const std::string& app,const std::string& version,
                    const std::string& image) {
  assert(owner=="alice" && app=="alpha" && !version.empty());
  if (failBackup) throw Failure{"storage_error"};
  assert(backup.empty());
  backup=image;
}
std::map<std::string,SeatRole> GameCast(const std::string& owner, const std::string& app) {
  return owner == "alice" && app=="alpha" ? roles : std::map<std::string,SeatRole>{};
}
void GameArchive(const std::string& owner, const std::string& app, const std::function<bool(std::string&)>& update) {
  auto snapshot = archives[owner+":"+app];
  if (update(snapshot)) archives[owner+":"+app] = snapshot;
}
}  // namespace phub::local

using namespace phub::lynx_host;
using J = nlohmann::json;

template<class F>
void Reject(const std::string& code, F op) {
  try { op(); }
  catch (phub::local::Failure error) { assert(code == error.code); return; }
  assert(false);
}

int main() {
  GameSession table, other;
  table.Init("alice","","alpha","test","old-reviewed");
  other.Init("bob","","alpha","test","old-reviewed");
  bool consent = false;
  int ballots = 0;
  size_t votes = 0;
  GameSession::Host host{
    [&](const std::wstring&) { return consent; },
    [&](const J& actions) {
      ++ballots;
      assert(actions.size() == 3);
      return "vote:C";
    },
    []{return true;},
    [&](const J& event) {
      assert(event.size() == 4 && event.contains("turnId") && event.contains("handle"));
      if (event.at("total") == 4) {
        ++votes;
        assert(event.at("received") == votes);
      }
    }
  };
  auto spec = J::parse(R"({
    "protocolVersion":1,"rulesVersion":"radio-v1","seed":711,
    "expressions":["lines","action"],"budget":{"ttlMs":1800000,"maxRequests":11},
    "seats":[{"seatId":"A","controller":"agent"},{"seatId":"B","controller":"agent"},
             {"seatId":"C","controller":"agent"},{"seatId":"D","controller":"human"}]})");
  PilotDecision job;
  auto call = [&](GameSession& session, const char* op, J input) {
    job = {};
    input["protocolVersion"] = 1;
    return session.Invoke(host,op,input.dump(),job);
  };
  Reject("cancelled",[&]{call(table,"createSession",spec);});
  assert(phub::local::archives.empty());
  consent = true;
  phub::local::roles["A"] = {"version1",L"sun","private-style"};
  phub::local::roles["D"] = {"version2",L"human","unused-style"};
  const auto created = call(table,"createSession",spec).at("session");
  GameSession independent;
  independent.Init("alice","","beta","second","");
  Reject("closed",[&]{call(independent,"resumeSession",J::object());});
  call(independent,"createSession",spec);
  assert(J::parse(phub::local::archives.at("alice:beta")).front().at("release")=="second");
  GameSession upgrade;
  upgrade.Init("alice","","beta","upgrade","");
  Reject("version_mismatch",[&]{call(upgrade,"resumeSession",J::object());});
  call(upgrade,"createSession",spec);
  auto& betaArchive = phub::local::archives.at("alice:beta");
  const auto newer=J::parse(betaArchive).front();
  GameSession wrong;
  wrong.Init("alice",newer.at("version"),"beta","second","");
  Reject("version_mismatch",[&]{call(wrong,"resumeSession",J::object());});
  GameSession rollback;
  rollback.Init("alice","","beta","second","");
  call(rollback,"resumeSession",J::object());
  assert(J::parse(betaArchive).at(1)==newer);
  GameSession restored;
  restored.Init("alice","","beta","upgrade","");
  call(restored,"resumeSession",J::object());
  assert(J::parse(betaArchive).size()==2 && J::parse(betaArchive).front().at("release")=="upgrade");
  assert(!created.contains("bindings") && created.dump().find("private-style") == std::string::npos);
  auto handle = created.at("handle");
  phub::local::roles["A"].version = "changed";
  Reject("version_mismatch",[&]{call(table,"resumeSession",J::object());});
  phub::local::roles["A"].version = "version1";
  Reject("closed",[&]{call(other,"resumeSession",J::object());});
  const J outcome{{"label","test"},{"summary","public recap"}};
  for (int n=0;n<9;++n) {
    const bool vote = n == 8;
    const J actors = vote ? J::array({"A","B","C","D"}) : J::array({std::string(1,"ABCDABCD"[n])});
    J turn{{"turnId","turn-" + std::to_string(n+1)},{"expectedRevision",n},{"actors",actors},{"handle",handle}};
    for (const auto& actor : actors) {
      const auto seat = actor.get<std::string>();
      J actions = J::array();
      if (vote) {
        for (auto id : {"A","B","C"}) if (seat != id)
          actions.push_back({{"id",std::string("vote:")+id},{"label",id}});
      } else {
        actions.push_back({{"id","speak"},{"label","发言"},{"lineIds",J::array({"line"})}});
        if (seat == "D") turn["humanChoice"] = {{"actionId","speak"},{"lineId","line"}};
      }
      turn["inputs"][seat] = {{"observation","private-"+seat},{"actions",actions},{"expression",vote?"action":"lines"}};
    }
    auto result = call(table,"collect",turn);
    if (vote) {
      assert(ballots == 1 && result.is_null());
      assert(job.prompt.find("private-D") == std::string::npos);
      auto previous = table;
      auto& raw = phub::local::archives.at("alice:alpha");
      auto saved = J::parse(raw);
      saved.front()["release"] = "unrelated";
      raw = saved.dump();
      Reject("version_mismatch",[&]{call(table,"resumeSession",J::object());});
      saved.front()["release"] = "old-reviewed";
      raw = saved.dump();
      consent = false;
      Reject("cancelled",[&]{call(table,"resumeSession",J::object());});
      assert(J::parse(raw) == saved && phub::local::backup.empty());
      consent = true;
      phub::local::failBackup = true;
      Reject("storage_error",[&]{call(table,"resumeSession",J::object());});
      assert(J::parse(raw) == saved && phub::local::backup.empty());
      phub::local::failBackup = false;
      const auto resumed = call(table,"resumeSession",J::object()).at("session");
      assert(J::parse(phub::local::backup) == saved.front());
      assert(J::parse(raw).front().at("release") == "test");
      assert(resumed.at("pending").at("received") == 1 && !resumed.contains("sealedHumanChoice"));
      assert(resumed.dump().find("vote:C") == std::string::npos);
      Reject("stale_turn",[&]{ PilotDecision next; previous.Complete(host,"0",next); });
      handle = resumed.at("handle");
      turn["handle"] = handle;
      result = call(table,"collect",turn);
      assert(ballots == 1);
    }
    while (result.is_null()) {
      assert(!job.actions.empty());
      assert((job.seatRole == "private-style") == (job.context.at("seatId") == "A"));
      assert((job.seatVersion=="version1") == (job.context.at("seatId")=="A"));
      assert(job.prompt == "private-" + job.context.at("seatId").get<std::string>());
      assert(job.actions.front().at("id") == "0" && job.actions.front().contains("label"));
      if (!vote) assert(job.context.at("lineIds").at("1")=="line");
      assert(job.prompt.find("unused-style") == std::string::npos);
      job = {};
      result = table.Complete(host,"0",job);
    }
    const auto& proposal = result.at("proposal");
    if (vote) assert(proposal.at("choices").at("D").at("actionId") == "vote:C");
    J event{{"revision",n+1},{"kind",vote?"vote":"statement"}};
    if (vote) event["result"] = outcome;
    J commit{{"handle",handle},{"proposalId",proposal.at("proposalId")},{"expectedRevision",n},
             {"publicEvents",J::array({event})}};
    const auto receipt = call(table,"commit",commit);
    assert(call(table,"commit",commit) == receipt);
    commit["proposalId"] = "wrong";
    Reject("stale_turn",[&]{call(table,"commit",commit);});
  }
  assert(votes == 4);
  J finish{{"handle",handle},{"result",outcome}};
  const auto final = call(table,"finish",finish);
  assert(call(table,"finish",finish) == final);
  const auto archive = J::parse(phub::local::archives.at("alice:alpha")).front();
  assert(archive.at("steps").size() == 9 && !archive.contains("records") && !archive.contains("handle"));
  assert(archive.at("result").at("summary")=="public recap");
  assert(archive.at("bindings").size() == 1 && archive.at("bindings").at("A") == "version1");
  assert(archive.dump().find("private-") == std::string::npos);
  Reject("closed",[&]{call(table,"resumeSession",J::object());});

  auto trio = J::parse(R"({
    "protocolVersion":1,"rulesVersion":"path-v2","seed":3,
    "expressions":["action"],"budget":{"ttlMs":60000,"maxRequests":2},
    "seats":[{"seatId":"blue","controller":"human"},{"seatId":"red","controller":"agent"},
             {"seatId":"green","controller":"agent"}]})");
  const auto game = call(other,"createSession",trio).at("session");
  J move = J::parse(R"({"turnId":"start","expectedRevision":0,"actors":["blue"],
    "inputs":{"blue":{"expression":"action","observation":"private-blue",
      "actions":[{"id":"move","label":"Go"}]}},"humanChoice":{"actionId":"move"}})");
  move["handle"] = game.at("handle");
  auto invalid = move;
  invalid["actors"] = J::array({"blue","blue"});
  Reject("invalid_value",[&]{call(other,"collect",invalid);});
  invalid = move;
  invalid["humanChoice"]["actionId"] = "unknown";
  Reject("invalid_action",[&]{call(other,"collect",invalid);});
  const auto decision = call(other,"collect",move).at("proposal");
  J event{{"revision",1},{"summary","Reached exit"},{"result",outcome}};
  auto oversized = event;
  oversized["summary"] = std::string(8193,'a');
  Reject("invalid_value",[&]{call(other,"commit",{{"handle",game.at("handle")},{"expectedRevision",0},
    {"proposalId",decision.at("proposalId")},{"publicEvents",J::array({oversized})}});});
  call(other,"commit",{{"handle",game.at("handle")},{"expectedRevision",0},
    {"proposalId",decision.at("proposalId")},{"publicEvents",J::array({event})}});
  finish["handle"] = game.at("handle");
  assert(call(other,"finish",finish).at("receipt").at("revision") == 1);
  assert(call(other,"finish",finish).at("receipt").at("revision") == 1);
  assert(phub::local::archives.at("bob:alpha").find("private-blue") == std::string::npos);
  using phub::local::PublicReplay;
  const auto recent = J::parse(phub::local::archives.at("bob:alpha")).front();
  assert(PublicReplay::Describe("maze",recent,0) == "Reached exit");
  assert(PublicReplay::Describe("maze",recent,1) == "public recap");
  assert(PublicReplay::Highlight("maze",{{"highlight",true}}));
  // No application-specific projection is implied by the presence of
  // archived fields. Reviewed projections are covered by game_migrations.
  const auto legacy = J::parse(R"({"steps":[{"line":"private","hidden":"secret"}],
      "result":{"label":"end","hidden":"secret"}})");
  assert(PublicReplay::Describe("",legacy,0) == "第 1 步");
  assert(PublicReplay::Describe("",legacy,1) == "end");
  assert(!PublicReplay::Highlight("",legacy.at("steps").front()));
}
