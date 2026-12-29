#include "../helpers/web_session.h"
#include "../helpers/lan_session.h"

#include <nlohmann/json.hpp>
#include <cassert>
#include <fstream>
#include <iostream>
#include <iterator>
using namespace phub::web;
using Json = nlohmann::json;

namespace {
Json Packet(int seq, const std::string& kind, const Json& payload) {
  return {{"v", 1}, {"seq", seq}, {"sessionId", "abc"}, {"type", kind}, {"payload", payload}};
}
void Policy() {
  std::string saved;
  int writes = 0;
  Session s("abc", "abc", [&](const std::string& value) {
    if (++writes == 2) return false;
    saved = value;
    return true;
  });
  const auto& entry = s.Entry();
  assert(!s.Serve(entry, "GET", true));
  assert(!s.Navigate(entry, false));
  assert(s.Bootstrap("sdk", "[]").empty());
  assert(s.Bootstrap("sdk", "{}").find(R"(\"lanV1\":false)") != std::string::npos);
  assert(s.Bootstrap("sdk", std::string(kMaxSave + 1, ' ')).empty());
  assert(s.Bootstrap("sdk", "{\"a\":true,\"a\":false}").empty());
  for (const auto& bad : std::vector<std::string>{"about:blank", "file:///tmp", "https://another.invalid/",
      "null", entry + "?foreign", entry + "#hash", entry + "../x", entry + "sw.js", entry + "%2E%2E/x"}) {
    assert(!s.Navigate(bad, true));
  }
  assert(s.Navigate(entry, true) && !s.Navigate(entry, true));
  assert(!s.Serve(entry, "POST", true) && !s.Serve(entry, "GET", false));
  assert(!s.Serve(entry + "sw.js", "GET", true));
  assert(s.Serve(entry, "GET", true) && !s.Serve(entry, "GET", true));
  auto accept = [&](Json packet) { return s.Receive(entry, true, packet.dump()); };
  auto hello = Packet(1, "lifecycle", {{"type", "attached"}});
  auto boot = Packet(2, "ready", {{"orientation", "portrait"}});
  assert(accept(boot) == Result::Rejected);
  assert(s.Receive(entry, false, hello.dump()) == Result::Rejected);
  assert(s.Receive("https://elsewhere.invalid/", true, hello.dump()) == Result::Rejected);
  assert(s.Receive(entry, true, std::string(kMaxPacket + 1, ' ')) == Result::Rejected);
  assert(s.Receive(entry, true, std::string(50000, '[')) == Result::Rejected);
  for (auto invalid : Json::array({true, false, -1, 0, 1.5, "1", 9007199254740992ULL, nullptr})) {
    auto bad = hello;
    bad["seq"] = invalid;
    assert(accept(bad) == Result::Rejected);
  }
  for (auto key : {"sessionId", "v", "type", "scope", "path", "credentials"}) {
    auto bad = hello;
    bad[key] = "other";
    assert(accept(bad) == Result::Rejected);
  }
  assert(accept(hello) == Result::Accepted && accept(hello) == Result::Rejected);
  assert(accept(boot) == Result::Ready);
  auto storage = Packet(3, "storage", {{"revision", 1}, {"json", "{\"score\":7}"}});
  auto invalid = storage;
  invalid["payload"]["path"] = "other.json";
  assert(accept(invalid) == Result::Rejected);
  invalid = storage;
  invalid["payload"]["revision"] = 2;
  assert(accept(invalid) == Result::Rejected);
  for (auto data : std::vector<std::string>{"[]", "null", "{", "{\"x\":1,\"x\":2}",
      "{\"x\":\"" + std::string(kMaxSave, ' ') + "\"}"}) {
    invalid = storage;
    invalid["payload"]["json"] = data;
    assert(accept(invalid) == Result::Rejected);
  }
  assert(!writes && accept(storage) == Result::Accepted && writes == 1);
  assert(accept(storage) == Result::Rejected);
  auto reply = Json::parse(s.Drain().back());
  assert(reply["payload"]["type"] == "storageSaved" && reply["payload"]["revision"] == 1);
  storage["seq"] = 4;
  assert(accept(storage) == Result::Rejected && writes == 1);
  storage["payload"]["revision"] = 2;
  assert(accept(storage) == Result::Accepted && writes == 2);
  assert(Json::parse(s.Drain().back())["payload"]["type"] == "storageError");
  auto flushed = Packet(5, "flushed", Json::object());
  assert(accept(flushed) == Result::Rejected);
  s.Visibility(true);
  assert(s.Close() && s.Close());
  auto events = s.Drain();
  assert(events.size() == 3 && Json::parse(events[2])["payload"]["type"] == "flush");
  // The last write failed, so a JS flush cannot report a successful close.
  assert(accept(flushed) == Result::Error && !s.Close());
  storage["seq"] = 6;
  storage["payload"]["revision"] = 3;
  assert(accept(storage) == Result::Rejected && writes == 2);
  Session next("new", "new", [](const auto&) { assert(false); return false; });
  assert(next.Navigate(next.Entry(), true) && next.Serve(next.Entry(), "GET", true));
  assert(next.Receive(next.Entry(), true, hello.dump()) == Result::Rejected);
  assert(!next.Close() && !next.Close());
  int changes = 0;
  Session progress("abc","abc",[](auto&){return false;},
                   [&](const phub::RecentProgress&){ ++changes; return true; });
  assert(progress.Navigate(entry,true) && progress.Serve(entry,"GET",true));
  auto send = [&](Json packet) { return progress.Receive(entry,true,packet.dump()); };
  auto report = Packet(2,"recentProgress",{{"id",1},{"frame","p42"}});
  assert(send(report)==Result::Rejected);
  assert(send(hello)==Result::Accepted);
  assert(send(report)==Result::Accepted && !changes);
  assert(Json::parse(progress.Drain().back())["payload"]["error"]["code"]=="closed");
  progress.Visibility(true);
  report["seq"]=3;
  report["payload"]["frame"]="p101";
  assert(send(report)==Result::Rejected);
  report["payload"]["frame"]="r0/5";
  report["payload"]["other"]=true;
  assert(send(report)==Result::Rejected);
  report["payload"].erase("other");
  assert(send(report)==Result::Accepted && changes==1);
  assert(send(report)==Result::Rejected && changes==1);
  assert(progress.Close());
  report["seq"]=4;
  assert(send(report)==Result::Accepted && changes==1);
}

struct TestRoom {
  int opens = 0, closes = 0, writes = 0, reads = 0;
  static bool valid_address(const std::string& ip) { return ip == "100.64.1.2"; }
  bool open(const std::string& id) { assert(id == "trusted"); ++opens; return true; }
  void close() { ++closes; }
  void command(const std::string&, const std::string&) { ++writes; }
  bool poll(std::string& event, std::string& value) {
    ++reads;
    event = "data";
    value = "test";
    return true;
  }
};

void Lan() {
  TestRoom room;
  phub::LanSession<TestRoom> lan(room, "trusted");
  int prompts = 0, denials = 0;
  auto ask = [&]() { ++prompts; return true; };
  auto reply = [&](const std::string& event, const std::string& value) {
    ++denials;
    assert(event == "error" && value == "denied");
    return true;
  };
  for (auto raw : {R"({"op":"host"})", R"({"op":"host","value":"","id":"untrusted"})",
                   R"({"op":"host","op":"scan","value":""})", R"({"op":"join","value":2})",
                   R"({"op":"join","value":"8.8.8.8"})", R"({"op":"host","value":"extra"})",
                   R"({"op":"data","value":""})", R"({"op":"send","value":"x"})"})
    assert(!lan.FromGame(raw));
  assert(!lan.Receive("data","message") && lan.Receive("close",""));
  lan.Tick(ask,reply);
  assert(prompts == 0 && !room.opens);
  assert(lan.FromGame(R"({"op":"scan","value":""})"));
  lan.Tick(ask,reply);
  assert(prompts == 1 && !room.opens);
  lan.Answer(false);
  lan.Tick(ask,reply);
  assert(lan.Receive("host",""));
  lan.Tick(ask,reply);
  assert(prompts == 1 && denials == 2 && !room.opens && !room.reads);

  phub::LanSession<TestRoom> allowed(room, "trusted");
  Session s("abc","abc",[](auto&){return false;},{},
            [&](const auto& op, const auto& value){return allowed.Receive(op,value);});
  const auto& entry = s.Entry();
  assert(s.Bootstrap("sdk","{}").find(R"(\"lanV1\":true)") != std::string::npos);
  assert(s.Navigate(entry,true) && s.Serve(entry,"GET",true));
  auto send = [&](Json packet){return s.Receive(entry,true,packet.dump());};
  auto join = Packet(3,"lan",{{"op","join"},{"value","100.64.1.2"}});
  assert(send(Packet(1,"lifecycle",{{"type","attached"}})) == Result::Accepted);
  assert(send(join) == Result::Rejected);
  assert(send(Packet(2,"ready",{{"orientation","portrait"}})) == Result::Ready);
  assert(send(join) == Result::Rejected);
  s.Visibility(true);
  s.Drain();
  auto invalid = join;
  invalid["payload"]["project"] = "fake";
  assert(send(invalid) == Result::Rejected);
  assert(send(join) == Result::Accepted && send(join) == Result::Rejected);
  auto post = [&](auto& event, auto& value){return s.LanEvent(event,value);};
  allowed.Tick(ask,post);
  assert(prompts == 2 && !room.opens);
  // The owned Windows permission dialog temporarily takes foreground focus.
  allowed.Suspend();
  assert(allowed.Busy());
  allowed.Answer(true);
  allowed.Tick(ask,post);
  assert(room.opens == 1 && room.writes == 1 && room.reads == 16);
  auto out = s.Drain();
  assert(out.size() == 16);
  const auto first = Json::parse(out[0]);
  assert(first["sessionId"] == "abc" && first["type"] == "lifecycle");
  assert(first["payload"] == Json({{"type","lan"},{"event","data"},{"value","test"}}));
  assert(!allowed.Receive("data",std::string(958,'x')+"界"));
  assert(allowed.Receive("data",std::string(957,'x')+"界"));
  assert(room.writes == 2);
  allowed.Suspend();
  assert(room.closes == 1);
  s.Visibility(false);
  assert(!s.LanEvent("data","hidden"));
  s.Visibility(true);
  allowed.Tick(ask,post);
  const auto closed = Json::parse(s.Drain().back());
  assert(closed["payload"]["event"] == "closed" && closed["payload"]["value"] == "hidden");
  assert(!allowed.Busy());
  assert(allowed.Receive("host",""));
  allowed.Tick(ask,post);
  assert(prompts == 2 && room.opens == 2 && room.reads == 32);
  assert(allowed.Receive("close",""));
  assert(room.closes == 2 && !allowed.Receive("data","after-close"));
  allowed.Tick(ask,post);
  assert(Json::parse(s.Drain().back())["payload"]["value"] == "self");
  assert(s.Close() && !s.LanEvent("data","closed"));
  join["seq"] = 4;
  assert(send(join) == Result::Rejected);
}

// Duplex line transport for exercising the actual bundled MiniGame SDK in
// Node. The production EXE exposes only the WebView2 events.
void Exchange(const char* path) {
  std::ifstream file(path);
  std::string sdk((std::istreambuf_iterator<char>(file)), {});
  std::string saved, line;
  std::getline(std::cin, saved);
  std::string progress;
  Session s("game", "secret", [&](const std::string& value) { saved = value; return true; },
            [&](const phub::RecentProgress& value) { progress = value.Text(); return true; });
  const auto& entry = s.Entry();
  auto script = s.Bootstrap(sdk, saved);
  assert(!script.empty() && s.Navigate(entry, true) && s.Serve(entry, "GET", true));
  s.Visibility(true);
  std::cout << Json{{"entry", entry}, {"script", script}}.dump() << std::endl;
  while (std::getline(std::cin, line)) {
    bool closed = false;
    if (line == "show") s.Visibility(true);
    else if (line == "hide") s.Visibility(false);
    else if (line == "close") assert(s.Close());
    else {
      auto result = s.Receive(entry, true, line);
      assert(result != Result::Error && result != Result::Rejected);
      closed = result == Result::Closed;
    }
    std::cout << Json{{"progress", progress}, {"out", s.Drain()}, {"saved", saved}, {"closed", closed}}.dump() << std::endl;
  }
}
}  // namespace

int main(int argc, char** argv) {
  if (argc == 2) Exchange(argv[1]);
  else {
    Policy();
    Lan();
    std::cout << "PASS Windows Web navigation, framing, replay, packet shape, save quota and close\n";
  }
}
