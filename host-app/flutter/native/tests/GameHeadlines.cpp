#include <cassert>
#include <iostream>
#include <string>
#ifdef __OBJC__
#import "../lynx/PHGameHeadline.h"
static std::string headline(const char* prompt) {
  @autoreleasepool { return PHGameHeadline(@(prompt)).UTF8String; }
}
#else
#include "../../windows/helpers/lynx/pilot_decision.h"
static std::string headline(const char* prompt) {
  return phub::lynx_host::PilotDecision::Headline(prompt);
}
#endif

int main() {
  assert(headline("rules。not a match\n" R"({"操作方":"玩家","本次事件":"hit","事实":"miss","上次事件":"miss"})") == "hit");
  assert(headline(R"({"操作方":"对手","事件":"hit"})").empty());
  assert(headline(R"({"操作方":"玩家","事件":["hit"],"本次事件":"miss"})").empty());
  assert(headline(R"({"操作方":"玩家","本次事件":{"内容":"hit"}})").empty());
  assert(headline(R"({"操作方":"玩家","事件":"  ","本次事件":"hit"})") == "hit");
  assert(headline(R"({"操作方":"玩家","headline":"hit","事件":"miss"})") == "hit");
  assert(headline("{\n  \"事件\": \"hit\"\n}") == "hit");
  assert(headline("rules\n{}").empty());
  assert(headline("rules\nnot JSON").empty());
  assert(headline("{invalid").empty());
  assert(headline(R"({"事件":"hit"})") == "hit");
  assert(headline("hit。miss") == "hit");
  std::cout << "PASS public game headlines and legacy single-line events\n";
}
