#include "speech.h"
#include "../../android/app/src/main/cpp/ltvox/engine/live8.h"
#include <array>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>
#ifdef _WIN32
#include <windows.h>
#include <bcrypt.h>
#include <filesystem>
#else
#include <CommonCrypto/CommonDigest.h>
#endif

namespace {
using Data = std::vector<uint8_t>;
Data Read(const char* directory, const char* name, size_t size, const char* digest) {
  const auto path = std::string(directory) + "/" + name;
#ifdef _WIN32
  std::ifstream file(std::filesystem::u8path(path), std::ios::binary);
#else
  std::ifstream file(path, std::ios::binary);
#endif
  Data data(size);
  if (!file.read(reinterpret_cast<char*>(data.data()),static_cast<std::streamsize>(size)) ||
      file.peek() != std::char_traits<char>::eof()) throw std::runtime_error("voice file");
  std::array<uint8_t,32> hash{};
#ifdef _WIN32
  BCRYPT_ALG_HANDLE provider = nullptr;
  if (BCryptOpenAlgorithmProvider(&provider,BCRYPT_SHA256_ALGORITHM,nullptr,0) != 0)
    throw std::runtime_error("voice digest");
  const auto status = BCryptHash(provider,nullptr,0,data.data(),static_cast<ULONG>(size),
                                 hash.data(),static_cast<ULONG>(hash.size()));
  BCryptCloseAlgorithmProvider(provider,0);
  if (status != 0) throw std::runtime_error("voice digest");
#else
  if (!CC_SHA256(data.data(),static_cast<CC_LONG>(size),hash.data())) throw std::runtime_error("voice digest");
#endif
  constexpr char hex[] = "0123456789abcdef";
  for (const auto b : hash) {
    if (*digest++ != hex[b >> 4] || *digest++ != hex[b & 15]) throw std::runtime_error("voice mismatch");
  }
  return data;
}

struct Assets {
  Data acoustic, vocoder, lexicon;
  explicit Assets(const char* root)
    : acoustic(Read(root,"u16/acoustic16.bin",880596,"8331f9f4e5c4dcd4afed2639fc4ff3ea915d7f35f0c709dbfd2cedb8c6687798")),
      vocoder(Read(root,"u16/vocoder16.bin",135792,"043e487403eeed8593e82cd5df62a0ff341ae2ff8192461642cd70afa2f2a179")),
      lexicon(Read(root,"speech16.lex",1278786,"a41fe5102f4db4833af8ada4e53119d132105d09f47b749dd4e80c95874bdabe")) {}
};
}

int phub_ltvox(const char* root, const char* text, size_t length, PhubSpeechSink sink, void* context) {
  if (!root || !text || !length || length > 12288 || !sink) return 0;
  try {
    // The only input path is the native application's bundled model directory.
    static const Assets pinned(root);
    const Ch8Voice voice{pinned.acoustic.data(),pinned.acoustic.size(),
      pinned.vocoder.data(),pinned.vocoder.size(),pinned.lexicon.data(),pinned.lexicon.size(),nullptr};
    const auto size = ch8_voice_bytes();
    std::vector<uint64_t> scratch((size+7)/8);
    return ch8_say_utf8(&voice,text,length,3,scratch.data(),size,sink,context,nullptr) == 0;
  } catch (...) { return 0; }
}


#include "analysis_cache.inc"
#include "bank.inc"

#if defined(PHUB_VIDEO_PREP) && defined(PHUB_SHERPA)
#include "../../../native/rig-runtime/rig.h"
int phub_video_prep_enabled(void) { return 1; }
ptrdiff_t phub_video_chunk(const uint8_t* input,size_t length,void* context,
                           PhubVideoExchange callback,uint8_t* output,size_t capacity) {
  return phub_rig_run(input,length,context,callback,output,capacity);
}
#else
int phub_video_prep_enabled(void) { return 0; }
ptrdiff_t phub_video_chunk(const uint8_t*,size_t,void*,PhubVideoExchange,uint8_t*,size_t) {
  return -1;
}
#endif
