#include "../shared/phaser_progress.h"
#include <cassert>
#include <string>

static std::vector<std::string> replies;
extern "C" PhStatus ph_post(PhGame*, const PhMessage* msg) {
  assert(std::string(msg->type) == "agentResult");
  replies.emplace_back(msg->json);
  return PH_OK;
}
int main() {
  phub::PhaserProgress page;
  phub::PhaserFocus focus;
  for (auto packet : {R"({"frame":"p101","id":1})", R"({"frame":"c","id":0})",
                      R"({"frame":"c","id":1,"text":"private"})", R"({"frame":"p4","id":1.0})",
                      R"({"frame":"p4","id":9007199254740992})", R"({"frame":"c","id":01})"})
    assert(!page.Receive(focus, packet));
  assert(page.Receive(focus, R"({"frame":"r0/12","id":1})"));
  assert(!page.Receive(focus, R"({"frame":"p0","id":1})"));
  assert(page.Receive(focus, R"({"frame":"p100","id":2})"));
  std::string last;
  page.Flush(nullptr, focus, [&](const auto& value) {
    last = value.Text();
    assert(page.Receive(focus, R"({"frame":"c","id":3})"));
    return true;
  });
  assert(last == "p100" && replies.size() == 2);
  assert(replies[0] == R"({"id":1,"ok":true})");
  page.Flush(nullptr, focus,  [](const auto&){return false;});
  assert(replies.size() == 3 && replies.back().find("closed") != std::string::npos);
  // A fast task switch must invalidate both in-flight and background writes.
  assert(page.Receive(focus, R"({"frame":"p47","id":4})"));
  auto inFlight = page.Take();
  focus.Set(false);
  assert(page.Receive(focus, R"({"frame":"p48","id":5})"));
  focus.Set(true);
  assert(!inFlight.Current(focus));
  inFlight.Reply(nullptr, inFlight.Current(focus));
  page.Flush(nullptr, focus, [](const auto&){assert(false); return true;});
  assert(replies.size()==5 && replies[3].find("closed")!=std::string::npos &&
         replies[4].find("closed")!=std::string::npos);

  assert(page.Receive(focus, R"({"frame":"p49","id":6})"));
  focus.Set(false);
  focus.Set(true);
  assert(page.Receive(focus, R"({"frame":"p50","id":7})"));
  focus.Set(true);
  page.Flush(nullptr, focus, [](const auto& value){return value.Text()=="p50";});
  assert(replies.size()==7 && replies[5].find("closed")!=std::string::npos &&
         replies[6]==R"({"id":7,"ok":true})");
}
