#include "../helpers/business/score_session.h"
#include "../helpers/business/cloud_chat.h"
#include <cassert>
#include <cstring>

namespace phub::local {
bool CardId(const std::string&) { return false; }
std::map<std::string, ScoreInstall> records;
std::string Scope() { static int n = 0; return std::to_string(++n); }
Guest LoadGuest(const std::string&) { return {}; }
int SelectedWeight(const std::string&) { return 0; }
ScoreInstall ScorePackage(const std::string& owner, const std::string& slug,
                          const ScoreInstall* expected, int next) {
  auto& current = records[owner + ":" + slug];
  if (expected) {
    assert(current.token == expected->token);
    current = {next, Scope()};
  }
  return current;
}
// A deterministic stand-in for the Windows QuickJS library.
struct ScoreWorker { int value = 0, revision = 0; };
std::string last;
ScoreWorker* ph_score_open(const char* id) { last = id;
  for (const auto& profile : phCounters)
    if (profile.id == last) return new ScoreWorker{profile.minimum,0};
  return nullptr; }
void ph_score_close(ScoreWorker* w) { delete w; }
int ph_score_state(ScoreWorker* w, int next, int expected, int* value, int* revision) {
  if (expected != w->revision) return 0;
  if (next >= 0) { w->value = next; ++w->revision; }
  *value = w->value;
  *revision = w->revision;
  return 1;
}
}

int main() {
  using namespace phub::local;
  using V = flutter::EncodableValue;
  using Map = flutter::EncodableMap;
  using List = flutter::EncodableList;
  assert(!PhCounterCommand("/score"));
  assert(!PhCounterCommand("/lap-count_2"));
  (void)ChatBody(kBuiltin, "", {}, "/unrelated", "");
  for (auto command : {"/score", "/points", "/Lap-count_2", " /SCORE ", "/lap-count_2", "\t/points\n"}) {
    try { ChatBody(kBuiltin, "", {}, command, ""); assert(false); }
    catch (const Failure&) {}
  }
  ScoreSession a("owner", *PhCounterCommand("/points")), b("owner", *PhCounterCommand("/Lap-count_2"));
  for (auto* s : {&a, &b}) {
    for (auto action : {"install","authorize","start","increment"}) s->Perform(action, s->sequence);
    assert(last == s->Profile().id);
    auto state = std::get<Map>(s->Snapshot());
    assert(std::get<std::string>(state.at(V("serviceId"))) == last);
    assert(std::get<int>(state.at(V("score"))) == s->Profile().minimum + s->Profile().step);
  }
  assert(std::get<List>(ServiceList("owner",&b)).size() == 2);
  assert(std::get<List>(ServiceList("guest",nullptr)).empty());
  b.Perform("grantRead", b.sequence);
  assert(!a.Granted() && b.Granted());
  b.Claim();
  assert(b.Read().first == 5);
  try { b.Read(); assert(false); } catch (const Failure&) {}
  b.Release("");
  b.Perform("increment", b.sequence);
  try { b.Perform("increment", b.sequence); assert(false); } catch (const Failure&) {}
  b.Perform("reset", b.sequence);
  assert(std::get<int>(std::get<Map>(b.Snapshot()).at(V("score"))) == 3);
  b.Perform("uninstall",b.sequence);
  assert(!b.Granted() && a.Running());
  assert(std::get<List>(ServiceList("owner",&a)).size() == 1);
}
