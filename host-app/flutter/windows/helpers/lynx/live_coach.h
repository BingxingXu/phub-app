#pragma once
#include "../business/account.h"
#include "../business/live_wire.h"
#include "../business/storage.h"
#include "coach_protocol.h"
#include "game_session.h"
#include <mmsystem.h>
#include <wincrypt.h>
#include <array>
#include <list>

namespace phub::lynx_host {
// Wave headers must stay at stable addresses until the device returns them.
// The window thread owns the devices. No callback retains a page pointer.
class LiveAudio {
  struct Block {
    WAVEHDR header{};
    std::vector<BYTE> bytes;
  };
  HWAVEIN mic_ = nullptr;
  HWAVEOUT speaker_ = nullptr;
  std::array<Block,6> buffers_{};
  size_t next_ = 0, queued_ = 0;
  std::list<Block> output_;
  static void Require(bool ok) {
    if (!ok) throw local::Failure{"audio_unavailable"};
  }
  static WAVEFORMATEX Format(DWORD rate) {
    return {WAVE_FORMAT_PCM,1,rate,rate*2,2,16,0};
  }
  void Drain() {
    while (!output_.empty()) {
      auto& block = output_.front();
      if (!(block.header.dwFlags & WHDR_DONE)) break;
      Require(waveOutUnprepareHeader(speaker_, &block.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR);
      queued_ -= block.bytes.size();
      output_.pop_front();
    }
  }
 public:
  LiveAudio() = default;
  LiveAudio(const LiveAudio&) = delete;
  LiveAudio& operator=(const LiveAudio&) = delete;
  ~LiveAudio() {
    if (mic_) {
      waveInReset(mic_);
      for (auto& b : buffers_) if (b.header.dwFlags & WHDR_PREPARED)
        waveInUnprepareHeader(mic_,&b.header,sizeof(WAVEHDR));
      waveInClose(mic_);
    }
    if (speaker_) {
      waveOutReset(speaker_);
      for (auto& b : output_) if (b.header.dwFlags & WHDR_PREPARED)
        waveOutUnprepareHeader(speaker_,&b.header,sizeof(WAVEHDR));
      waveOutClose(speaker_);
    }
  }
  void Open() {
    auto input = Format(16000), output = Format(24000);
    Require(!mic_ && !speaker_ &&
      waveOutOpen(&speaker_,WAVE_MAPPER,&output,0,0,CALLBACK_NULL) == MMSYSERR_NOERROR);
    Require(waveInOpen(&mic_,WAVE_MAPPER,&input,0,0,CALLBACK_NULL) == MMSYSERR_NOERROR);
    for (auto& b : buffers_) {
      b.bytes.resize(3200);
      b.header.lpData = reinterpret_cast<LPSTR>(b.bytes.data());
      b.header.dwBufferLength = 3200;
      Require(waveInPrepareHeader(mic_,&b.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR &&
              waveInAddBuffer(mic_,&b.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR);
    }
    Require(waveInStart(mic_) == MMSYSERR_NOERROR);
  }
  bool Playing() { Drain(); return !output_.empty(); }
  void Interrupt() {
    Require(speaker_ && waveOutReset(speaker_) == MMSYSERR_NOERROR);
    Drain();
  }
  void Play(const std::string& encoded) {
    Drain();
    Block& b = output_.emplace_back();
    DWORD size = static_cast<DWORD>(encoded.size());
    Require(speaker_ && size && size <= 65536 && encoded.find_first_not_of(
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=") == std::string::npos);
    b.bytes.resize(size);
    Require(CryptStringToBinaryA(encoded.data(),size,CRYPT_STRING_BASE64 | CRYPT_STRING_STRICT,
      b.bytes.data(),&size,nullptr,nullptr) && size > 0 && size % 2 == 0 && queued_ + size <= 480000);
    b.bytes.resize(size);
    b.header.lpData = reinterpret_cast<LPSTR>(b.bytes.data());
    b.header.dwBufferLength = size;
    Require(waveOutPrepareHeader(speaker_,&b.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR &&
            waveOutWrite(speaker_,&b.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR);
    queued_ += size;
  }
  std::string Capture() {
    auto& b = buffers_[next_];
    if (!mic_ || !(b.header.dwFlags & WHDR_DONE)) return {};
    std::string text(4269,'\0');
    DWORD size = static_cast<DWORD>(text.size());
    Require(b.header.dwBytesRecorded == 3200 &&
      CryptBinaryToStringA(b.bytes.data(),3200,CRYPT_STRING_BASE64 | CRYPT_STRING_NOCRLF,text.data(),&size));
    text.resize(size);
    b.header.dwBytesRecorded = 0;
    Require(waveInAddBuffer(mic_,&b.header,sizeof(WAVEHDR)) == MMSYSERR_NOERROR);
    next_ = (next_ + 1) % buffers_.size();
    return text;
  }
};

class LiveCoach {
  using J = nlohmann::json;
  CoachProtocol protocol_;
  LiveAudio audio_;
  std::shared_ptr<local::LiveWire> wire_;
  int64_t seq_ = 0;
  ULONGLONG check_ = 0;
  void Send(J packet) {
    packet["event_id"] = "evt_" + local::Scope();
    if (!wire_->Send(packet.dump())) throw local::Failure{"backpressure"};
  }
 public:
  const std::string handle, stream;
  LiveCoach(const std::string& owner, const std::string& title, const J& input)
    : protocol_(GetTickCount64(),input.at("snapshot")), handle(input.at("handle").get<std::string>()),
      stream(local::Scope()) {
    wire_ = local::LiveWire::Start(owner,title);
  }
  ~LiveCoach() { wire_->Close(); }
  void Update(const J& request) {
    const auto seq = request.at("seq").get<int64_t>();
    if (!request.at("seq").is_number_integer() || seq <= seq_) throw local::Failure{"stale_turn"};
    protocol_.Update(request.at("snapshot"));
    seq_ = seq;
  }
  std::string Tick(GameSession& game) {
    const auto now = GetTickCount64();
    if (wire_->closed) throw local::Failure{"closed"};
    if (now >= check_) {
      game.ValidateLive(handle);
      check_ = now + 500;
    }
    protocol_.CheckTime(now);
    std::string caption;
    for (int i=0; i<64; ++i) {
      std::string background;
      auto frame = wire_->Read(background);
      if (frame.empty()) break;
      auto delta = protocol_.Receive(now,frame,background);
      for (auto& packet : delta.packets) Send(std::move(packet));
      if (delta.listen) audio_.Open();
      if (delta.interrupt) audio_.Interrupt();
      if (!delta.audio.empty()) audio_.Play(delta.audio);
      if (!delta.caption.empty()) caption = std::move(delta.caption);
    }
    for (auto& packet : protocol_.Flush(now,audio_.Playing()).packets) Send(std::move(packet));
    for (int i=0; i<6; ++i) {
      auto captured = audio_.Capture();
      if (captured.empty()) break;
      Send(protocol_.Capture(captured));
    }
    return caption;
  }
};
}  // namespace phub::lynx_host
