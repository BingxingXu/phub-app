#include "../helpers/godot_status.h"
#include <cassert>

int main() {
  phub::GodotStatus page;
  page.Line("PHUB_FRAME 4.4.1");
  page.Line(R"(PHUB_PUBLISH {"seq":1,"paused":false,"actions":["unapproved"]})");
  assert(!page.Ready());
  page.Line(R"(PHUB_PUBLISH {"publicStateVersion":3,"seq":1,"paused":false,"actions":[],"room":"gate"})");
  assert(!page.Ready());
  page.Line(R"(PHUB_PUBLISH {"publicStateVersion":2,"seq":1,"paused":false,"actions":[],"room":{}})");
  assert(!page.Ready());
  page.Line(R"(PHUB_PUBLISH {"publicStateVersion":2,"seq":1,"paused":false,"actions":[],"room":"gate"})");
  assert(page.Ready());
  auto call = [&](int id, const char* op, nlohmann::json data) {
    nlohmann::json request{{"id",id},{"v",1},{"op",op},{"data",data}};
    return nlohmann::json::parse(page.Line("PHUB_AGENT " + request.dump())).at("status");
  };
  assert(call(1,"init",{{"version",1},{"description","maze"}}) == "ok");
  assert(call(2,"updateContext",{{"publicStateVersion",2}}) == "invalid_argument");
  assert(call(3,"updateContext",{{"room","vault"}}) == "invalid_argument");
  assert(call(4,"updateContext",{{"room","gate"}}) == "ok");
  assert(page.HasContext());
  page.Line(R"(PHUB_PUBLISH {"seq":1,"paused":true,"actions":[],"room":"gate"})");
  assert(page.HasContext());
  page.Line(R"(PHUB_PUBLISH {"seq":2,"paused":true,"actions":[],"room":"gate"})");
  assert(!page.HasContext() && call(5,"updateContext",{{"room","gate"}}) == "closed");
  assert(call(6,"setRecentProgress",{{"percent",0}}) == "closed");
  page.Line(R"(PHUB_PUBLISH {"seq":3,"paused":false,"actions":[],"room":"gate"})");
  assert(call(7,"setRecentProgress",{{"percent",0}}) == "ok");
  phub::RecentProgress value;
  assert(page.TakeProgress(value) && value.Text()=="p0" && !page.TakeProgress(value));
  assert(call(8,"setRecentProgress",{{"current",1},{"total",12}}) == "ok");
  assert(call(9,"setRecentProgress",{{"percent",true}}) == "invalid_argument");
  assert(call(10,"setRecentProgress",{{"current",3},{"total",2}}) == "invalid_argument");
  assert(call(11,"setRecentProgress",{{"percent",0},{"private","secret"}}) == "invalid_argument");
  assert(call(12,"setRecentProgress",{{"percent",4294967296LL}}) == "invalid_argument");
  assert(page.TakeProgress(value) && value.Text()=="r1/12" && !page.HasContext());
  assert(call(13,"setRecentProgress",{{"clear",true}}) == "ok");
  assert(page.TakeProgress(value) && value.Text()=="c");
}
