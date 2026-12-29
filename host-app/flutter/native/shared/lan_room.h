#pragma once
// Owner-thread only. No resolver, arbitrary ports, general-purpose socket or
// game-selected namespace. Call open only after the native consent decision.
#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <sys/socket.h>
#include <unistd.h>
#endif
#include <chrono>
#include <cstdint>
#include <cstring>
#include <deque>
#include <map>
#include <random>
#include <string>
#include <utility>
#include <vector>

namespace phub {
class LanRoom {
#ifdef _WIN32
  using Socket = SOCKET;
  using AddrLen = int;
  static constexpr Socket invalid = INVALID_SOCKET;
  bool winsock_ = false;
#else
  using Socket = int;
  using AddrLen = socklen_t;
  static constexpr Socket invalid = -1;
#endif
  using Address = sockaddr_in;
  using Millis = int64_t;
  static constexpr uint16_t port = 38746;
  static constexpr size_t window = 32;
  struct Message { std::string payload; Millis sent; };
  enum class State { idle, scan, listen, join, challenge, active };
  Socket socket_ = invalid;
  bool broadcast_ = true, host_ = false;
  State state_ = State::idle;
  Address peer_{};
  std::string prefix_, local_, remote_;
  std::deque<std::pair<std::string,std::string>> events_;
  std::map<uint32_t,Message> pending_;
  std::map<uint32_t,std::string> inbox_;
  uint32_t next_ = 1, expected_ = 1;
  Millis last_ = 0, pulse_ = 0, attempt_ = -1000, budget_at_ = 0;
  unsigned budget_ = 0;

  static Millis now() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
      std::chrono::steady_clock::now().time_since_epoch()).count();
  }
  static bool permitted(uint32_t ip) {
    return (ip & 255u) != 0 && (ip & 255u) != 255 &&
      ((ip >> 24) == 10 || (ip >> 20) == 0xac1 || (ip >> 16) == 0xc0a8 ||
       (ip >> 22) == 0x191);
  }
  static std::string address(const Address &a) {
    char ip[INET_ADDRSTRLEN];
    return inet_ntop(AF_INET, &a.sin_addr, ip, sizeof ip) ? ip : "";
  }
  static bool same(const Address &a, const Address &b) {
    return a.sin_port == b.sin_port && a.sin_addr.s_addr == b.sin_addr.s_addr;
  }
  static bool utf8(const std::string &s) {
    if (s.empty() || s.size()>960) return false;
    for (size_t pos=0; pos<s.size();) {
      const unsigned char c = s[pos++];
      if (c == 0 || c < 0x80) { if (!c) return false; continue; }
      if (c < 0xc2 || c > 0xf4) return false;
      int more = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
      if (s.size()-pos < static_cast<size_t>(more)) return false;
      const unsigned char d = s[pos];
      if ((c==0xe0 && d<0xa0) || (c==0xed && d>=0xa0) ||
          (c==0xf0 && d<0x90) || (c==0xf4 && d>=0x90)) return false;
      while (more-- > 0) if ((s[pos++] & 0xc0) != 0x80) return false;
    }
    return true;
  }
  static std::string nonce() {
    std::random_device source;
    std::string bytes(16, 0);
    for (size_t i=0; i<16; i+=4) {
      const uint32_t word = source();
      std::memcpy(&bytes[i], &word, 4);
    }
    return bytes;
  }
  static std::string seq(uint32_t n) {
    n = htonl(n);
    return std::string(reinterpret_cast<const char*>(&n),4);
  }
  void emit(const std::string &key, const std::string &value) {
    if (events_.size()<64) events_.emplace_back(key,value);
  }
  void interfaces() {
    auto report = [this](sockaddr *ip) {
      if (!ip || ip->sa_family != AF_INET) return;
      const auto &a = *reinterpret_cast<Address*>(ip);
      if (permitted(ntohl(a.sin_addr.s_addr))) emit("address",address(a));
    };
#ifdef _WIN32
    ULONG bytes = 16384;
    std::vector<unsigned char> data(bytes);
    for (int retry=0; retry<3 && bytes<=1024*1024; ++retry) {
      data.resize(bytes);
      auto *list = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(data.data());
      auto result = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST |
        GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER, nullptr, list, &bytes);
      if (result == ERROR_BUFFER_OVERFLOW) continue;
      if (result == NO_ERROR) for (auto *p=list; p; p=p->Next) {
        if (p->OperStatus != IfOperStatusUp) continue;
        for (auto *u=p->FirstUnicastAddress; u; u=u->Next) report(u->Address.lpSockaddr);
      }
      break;
    }
#else
    ifaddrs *list = nullptr;
    if (getifaddrs(&list)==0) {
      for (auto *p=list; p; p=p->ifa_next) if (p->ifa_flags & IFF_UP) report(p->ifa_addr);
      freeifaddrs(list);
    }
#endif
  }
  bool bind_socket() {
    socket_ = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (socket_ == invalid) return false;
#ifdef _WIN32
    u_long nonblock = 1;
    if (ioctlsocket(socket_, FIONBIO, &nonblock)!=0) return false;
#else
    if (fcntl(socket_,F_SETFL,O_NONBLOCK)<0 || fcntl(socket_,F_SETFD,FD_CLOEXEC)<0)
      return false;
#endif
    Address bind_addr{};
    bind_addr.sin_family = AF_INET;
    bind_addr.sin_port = htons(host_ ? port : 0);
    if (::bind(socket_, reinterpret_cast<sockaddr*>(&bind_addr),sizeof bind_addr)!=0)
      return false;
    if (state_ == State::scan) {
      const int one = 1;
      if (setsockopt(socket_,SOL_SOCKET,SO_BROADCAST,
          reinterpret_cast<const char*>(&one),sizeof one)!=0) return false;
    }
    return true;
  }
  void send_to(const Address &to, char kind, const std::string &body) {
    const std::string packet = prefix_ + kind + body;
    ::sendto(socket_,packet.data(),static_cast<int>(packet.size()),0,
             reinterpret_cast<const sockaddr*>(&to),sizeof to);
  }
  void send_peer(char kind, const std::string &body = {}) {
    send_to(peer_,kind,local_+remote_+body);
  }
  void stop(bool notify) {
    if (socket_ != invalid) {
      if (notify && state_ == State::active) send_peer('X');
#ifdef _WIN32
      closesocket(socket_);
#else
      ::close(socket_);
#endif
    }
    socket_ = invalid;
    state_ = State::idle;
    peer_ = {};
    next_ = expected_ = 1;
    pending_.clear();
    inbox_.clear();
    remote_.clear();
    local_.clear();
  }
  void connected(Millis t) {
    state_ = State::active;
    last_ = t;
    pulse_ = t+750;
    emit("connected",host_ ? "host" : "guest");
  }
  // Q/R discovery, J/C/K handshake (nonce in each direction), P heartbeat,
  // D/A selective repeat, X leave. Tokens distinguish sessions, not identities.
  void receive(const Address &from, char kind, const std::string &body, Millis t) {
    if (state_==State::scan) {
      if (kind=='R' && body==local_ && from.sin_port==htons(port)) emit("room",address(from));
      return;
    }
    if (state_==State::listen) {
      if (body.size()!=16) return;
      if (kind=='Q' && broadcast_) send_to(from,'R',body);
      if (kind=='J') {
        peer_ = from;
        remote_ = body;
        state_ = State::challenge;
        last_ = t;
        pulse_ = t + 300;
        send_peer('C');
      }
      return;
    }
    if (!same(from,peer_)) return;
    if (host_ && kind=='J' && body==remote_) { send_peer('C'); return; }
    if (body.size()<32 || body.compare(16,16,local_)!=0) return;
    if (!host_ && kind=='C' && body.size()==32) {
      if (state_==State::join) {
        remote_ = body.substr(0,16);
        connected(t);
      }
      if (body.compare(0,16,remote_)==0) send_peer('K');
      return;
    }
    if (remote_.empty() || body.compare(0,16,remote_)!=0) return;
    if (host_ && state_==State::challenge && kind=='K' && body.size()==32)
      connected(t);
    if (state_!=State::active) return;
    if (kind=='X' && body.size()==32) {
      stop(false);
      emit("closed","peer");
      return;
    }
    if (kind=='P' && body.size()==32) last_ = t;
    if (body.size()<36) return;
    uint32_t n;
    std::memcpy(&n,body.data()+32,4);
    n = ntohl(n);
    if (!n) return;
    if (kind=='A' && body.size()==36 && pending_.erase(n)) last_ = t;
    if (kind!='D' || n>=expected_+window || !utf8(body.substr(36))) return;
    last_ = t;
    if (n>=expected_) inbox_.emplace(n,body.substr(36));
    send_peer('A',seq(n));
  }
  void tick(Millis t) {
    if (state_==State::challenge && t-last_>=1800) {
      state_ = State::listen;
      remote_.clear();
    }
    if ((state_==State::join || state_==State::active) && t-last_>8000) {
      stop(true);
      emit("closed","timeout");
      return;
    }
    if (t>=pulse_) {
      if (state_==State::challenge) send_peer('C');
      if (state_==State::scan) send_to(peer_,'Q',local_);
      if (state_==State::join) send_to(peer_,'J',local_);
      if (state_==State::active) send_peer('P');
      pulse_ = t+(state_==State::join ? 350 : state_==State::scan ? 1500 : 750);
    }
    for (auto &entry: pending_) if (t-entry.second.sent>=160) {
      send_peer('D',seq(entry.first)+entry.second.payload);
      entry.second.sent = t;
    }
  }

public:
  LanRoom() = default;
  LanRoom(const LanRoom&) = delete;
  LanRoom& operator=(const LanRoom&) = delete;
  ~LanRoom() { close(); }
  static bool valid_address(const std::string &ip) {
    if (ip.empty() || ip.size()>15 || ip.find('\0')!=std::string::npos) return false;
    Address a{};
    return inet_pton(AF_INET,ip.c_str(),&a.sin_addr)==1 &&
      permitted(ntohl(a.sin_addr.s_addr)) && address(a)==ip;
  }
  bool open(const std::string &gameId, bool allow_broadcast=true) {
    close();
    if (gameId.empty() || gameId.size()>64 ||
        gameId.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.")
          !=std::string::npos) return false;
#ifdef _WIN32
    WSADATA info{};
    if (WSAStartup(MAKEWORD(2,2),&info)!=0) return false;
    winsock_ = true;
#endif
    prefix_ = "PHL1|"+gameId+"|";
    broadcast_ = allow_broadcast;
    return true;
  }
  void close() {
    stop(true);
    events_.clear();
    prefix_.clear();
#ifdef _WIN32
    if (winsock_) WSACleanup();
    winsock_ = false;
#endif
  }
  void command(const std::string &op, const std::string &value) {
    const Millis t = now();
    if (prefix_.empty()) { emit("error","denied"); return; }
    if (op=="data") {
      if (state_!=State::active) { emit("error","offline"); return; }
      if (!utf8(value)) { emit("error","invalid"); return; }
      if ((!pending_.empty() && next_-pending_.begin()->first>=window) || next_>=0xfffffff0u) {
        emit("error","busy"); return;
      }
      pending_.emplace(next_,Message{value,t});
      send_peer('D',seq(next_++)+value);
      return;
    }
    if ((op=="join" && !valid_address(value)) || (op!="join" && !value.empty()) ||
        (op!="scan" && op!="host" && op!="join" && op!="close")) {
      emit("error","invalid");
      return;
    }
    if (op=="close") {
      stop(true);
      events_.clear();
      emit("closed","self");
      return;
    }
    if (op=="scan" && !broadcast_) { emit("error","manual"); return; }
    if (op=="scan" && state_==State::scan) return;
    if (t-attempt_<300 && state_!=State::scan) { emit("error","busy"); return; }
    stop(true);
    events_.clear();
    attempt_ = last_ = t;
    pulse_ = 0;
    host_ = op=="host";
    state_ = host_ ? State::listen : op=="scan" ? State::scan : State::join;
    if (!bind_socket()) { stop(false); emit("error","socket"); return; }
    local_ = nonce();
    if (host_) interfaces();
    else {
      peer_.sin_family = AF_INET;
      peer_.sin_port = htons(port);
      if (op=="scan") peer_.sin_addr.s_addr = htonl(INADDR_BROADCAST);
      else inet_pton(AF_INET,value.c_str(),&peer_.sin_addr);
    }
    tick(t);
  }
  bool poll(std::string &event, std::string &value) {
    const Millis t = now();
    if (socket_!=invalid) tick(t);
    if (t-budget_at_>=10) { budget_at_ = t; budget_ = 0; }
    while (socket_!=invalid && events_.empty() && !inbox_.count(expected_) && budget_<48) {
      char packet[1200];
      Address from{};
      AddrLen len = sizeof from;
      auto count = recvfrom(socket_,packet,sizeof packet,0,reinterpret_cast<sockaddr*>(&from),&len);
      if (count<0) break;
      ++budget_;
      const size_t n = static_cast<size_t>(count), skip = prefix_.size();
      if (n<=skip || n>skip+997 || std::memcmp(packet,prefix_.data(),skip)!=0 ||
          !permitted(ntohl(from.sin_addr.s_addr)) || !from.sin_port) continue;
      receive(from,packet[skip],std::string(packet+skip+1,n-skip-1),t);
    }
    if (!events_.empty()) {
      event = std::move(events_.front().first);
      value = std::move(events_.front().second);
      events_.pop_front();
      return true;
    }
    auto msg = inbox_.find(expected_);
    if (msg==inbox_.end()) return false;
    event = "data";
    value = std::move(msg->second);
    inbox_.erase(msg);
    ++expected_;
    return true;
  }
};
}  // namespace phub
