#include "coach_protocol.h"
#include <cassert>
using namespace phub::lynx_host;
using J = nlohmann::json;

template<class F>
void Reject(const std::string& code, F op) {
  try { op(); }
  catch (phub::local::Failure error) { assert(code == error.code); return; }
  assert(false);
}

int main() {
  const J initial{{"state",J::object()}};
  CoachProtocol live(0,initial);
  Reject("invalid_value",[&]{live.Update({{"state",J::object()},{"announce",true}});});
  Reject("timeout",[&]{live.CheckTime(15000);});
  Reject("invalid_audio",[&]{live.Capture(std::string(4268,'A'));});
  const auto config = live.Receive(1,R"({"type":"session.created"})","sample");
  assert(config.packets.at(0).at("session").at("instructions").get<std::string>().find("sample") != std::string::npos);
  assert(config.packets.size() == 1 && config.packets.front().at("session").at("tools").empty());
  assert(live.Receive(2,R"({"type":"session.updated"})").listen);
  assert(live.Capture(std::string(4268,'A')).at("type") == "input_audio_buffer.append");
  live.Update({{"state",J::object()},{"event","调档"},{"announce",true}});
  const auto messages = live.Flush(500,false).packets;
  assert(messages.size() == 2 && messages.back().at("type") == "response.create");
  live.Receive(510,R"({"type":"response.created","response":{"id":"r"}})");
  const auto audio = R"({"type":"response.audio.delta","response_id":"r","delta":"AAA="})";
  assert(live.Receive(511,audio).audio == "AAA=");
  assert(live.Receive(520,R"({"type":"input_audio_buffer.speech_started"})").interrupt);
  assert(live.Receive(530,audio).audio.empty());
  live.Receive(540,R"({"type":"input_audio_buffer.speech_stopped"})");
  live.Receive(545,R"({"type":"response.created","response":{"id":"r"}})");
  assert(live.Receive(550,audio).audio.empty());
  live.Update({{"state",J::object()},{"event","投票"},{"announce",true}});
  assert(live.Flush(1200,false).packets.size() == 1);
  Reject("expired",[&]{live.CheckTime(120000);});
}
