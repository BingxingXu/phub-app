#include "lan_room.h"
#include <cassert>
#include <cstdio>
#include <thread>
#include <vector>

using phub::LanRoom;
struct Side {
  LanRoom room;
  std::vector<std::string> data;
  bool connected = false;
  bool gone = false;
  void pump() {
    std::string ev, body;
    for (int i = 0; i < 16 && room.poll(ev, body); ++i) {
      if (ev == "connected") connected = true;
      if (ev == "closed") gone = true;
      if (ev == "data") data.push_back(body);
    }
  }
};

// Optional integration run: "host" on one machine, "scan" or private IPv4
// on the other. The caller chooses the machines, never a port or app ID.
int pair(const std::string &mode) {
  bool host = mode=="host", joining = mode!="scan";
  assert(host || !joining || LanRoom::valid_address(mode));
  LanRoom room;
  assert(room.open("phub-lan-acceptance"));
  if (host) room.command("host","");
  else if (!joining) room.command("scan","");
  else room.command("join",mode);
  int next = 0;
  bool seen = false;
  for (int i=0; i<8000; ++i) {
    std::string event,value;
    while (room.poll(event,value)) {
      if (event=="room" && !joining) {
        joining = true;
        room.command("join",value);
        std::puts("PASS discovery");
      } else if (event=="connected") {
        for (int n=0; n<24; ++n)
          room.command("data",(host ? "主" : "客")+std::to_string(n));
        // Force retransmissions by delaying receipt of the acknowledgements.
        std::this_thread::sleep_for(std::chrono::milliseconds(230));
      } else if (event=="data") {
        if (value=="complete") {
          assert(next==24);
          seen = true;
        } else {
          assert(value==(host ? "客" : "主")+std::to_string(next));
          if (++next==24) room.command("data","complete");
        }
      } else if (event=="error") return 3;
    }
    if (seen) {
      for (int j=0;j<120;++j) {
        while (room.poll(event,value)) assert(event!="data");
        std::this_thread::sleep_for(std::chrono::milliseconds(3));
      }
      std::puts("PASS LAN cross-device ordered retransmission");
      return 0;
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(2));
  }
  return 4;
}
int main(int argc, char **argv) {
  if (argc==2) return pair(argv[1]);
  for (const auto *ip: {"192.168.42.1","172.16.0.1","172.31.3.1","10.0.0.2","100.64.0.1","100.127.255.254"})
    assert(LanRoom::valid_address(ip));
  for (const auto *ip: {"1.1.1.1","0.0.0.0","172.32.0.1","100.63.9.1","100.128.1.1","localhost",
                       "127.0.0.1","169.254.169.254","::1","10.0.0.255","10.0.0.1:5","010.2.3.4"})
    assert(!LanRoom::valid_address(ip));
  assert(!LanRoom::valid_address(std::string("10.1.2.3\0evil",13)));
  Side a,b,c;
  assert(!a.room.open("game|B"));
  assert(a.room.open("demo-553"));
  assert(b.room.open("demo-553",false));
  assert(c.room.open("other"));
  std::string e,v;
  b.room.command("join","8.8.8.8");
  assert(b.room.poll(e,v) && e=="error");
  b.room.command("scan","");
  assert(b.room.poll(e,v) && e=="error" && v=="manual");
  a.room.command("host","");
  std::string target;
  while (a.room.poll(e,v)) if(e=="address" && target.empty()) target=v;
  if (target.empty()) { std::puts("Missing private interface"); return 2; }
  c.room.command("join",target);
  for(int i=0;i<10;++i){a.pump(); c.pump();}
  assert(!a.connected && !c.connected);
  b.room.command("join",target);
  auto spin = [&](auto done){
    for(int i=0;i<2000 && !done();++i){
      a.pump(); b.pump(); std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    assert(done());
  };
  spin([&]{return a.connected && b.connected;});
  for(int i=0;i<24;++i) {
    a.room.command("data",std::to_string(i));
    b.room.command("data","交单"+std::to_string(i));
  }
  spin([&]{return a.data.size()==24 && b.data.size()==24;});
  for(int i=0;i<24;++i) {
    assert(a.data[i]=="交单"+std::to_string(i) && b.data[i]==std::to_string(i));
  }
  b.room.command("data",std::string(961,'x'));
  assert(b.room.poll(e,v) && e=="error");
  for (const auto &bad: {std::string("\xed\xa0\x80"),std::string("a\0b",3),std::string("\xf4\x90\x80\x80")}) {
    b.room.command("data",bad);
    assert(b.room.poll(e,v) && e=="error");
  }
  b.room.command("close","");
  spin([&]{return a.gone;});
  a.room.close(); b.room.close(); c.room.close();
  std::puts("PASS LAN bounds, application isolation, 48 ordered messages, closing");
}
