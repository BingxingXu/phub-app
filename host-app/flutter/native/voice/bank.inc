// The app and optional runtime are built together. Never load executable
// code from the model download directory.
#ifdef PHUB_SHERPA
#include <sherpa-onnx/c-api/c-api.h>
#ifdef PHUB_TINYMIX
#include "../../android/tinymix/engine.h"
#endif
#endif
#include "weight_pins.h"
#include <atomic>
#include <filesystem>
#include <algorithm>
#include <cmath>
#include <limits>
#include <mutex>
#include <set>
#include <memory>
#include <regex>
#include <sstream>
#include <cstring>
#ifndef _WIN32
#include <fcntl.h>
#include <sys/file.h>
#include <unistd.h>
#endif

namespace {
namespace fs = std::filesystem;
struct Part { const char* name; int64_t bytes; const char* hash; const char* url; };
struct Pack {
  const std::string folder;
  const std::vector<Part> parts;
  int64_t total = 0;
  std::atomic<bool> busy{false}, cancel{false}, failed{false};
  std::atomic<int> percent{0};
  Pack(std::string key, std::vector<Part> assets) : folder(std::move(key)), parts(std::move(assets)) {
    for (const auto& part : parts) total += part.bytes;
  }
};
#include "weight_catalog.inc"
#ifdef PHUB_SHERPA
#include "packs.inc"
Pack audioTagger{"video-zipformer-20240415",{
  {"model.int8.onnx",27038066,"69304b8a1b96bbe6b7d16c24079f0732c65faf3568a14cb82a8238c709afe76c",
   "https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-small-audio-tagging-2024-04-15/resolve/main/model.int8.onnx"},
  {"class_labels_indices.csv",14675,"cdd1049833c4b86127c2773ac0d14a2754b6a6d0d1798002ed5c66e699708429",
   "https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-small-audio-tagging-2024-04-15/resolve/main/class_labels_indices.csv"}
}};

Pack senseVoice{"video-sensevoice-20240717",{
  {"model.int8.onnx",239233841,"c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
   "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx"},
  {"tokens.txt",315894,"f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
   "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt"},
  {"vad.onnx",643854,"9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
   "https://huggingface.co/R4kSo1997/sherpa-onnx-silero-vad-v5/resolve/main/silero_vad.onnx"}
}};
Pack* Resolve(const std::string& mode) {
#ifdef PHUB_TINYMIX
  if (mode == "TINY_FEMALE" || mode == "TINY_MALE") return &tinyMix;
#endif
  if (mode == "VIDEO_ASR") return &senseVoice;
  if (mode == "VIDEO_AUDIO") return &audioTagger;
  if (mode == "MALE") return &male;
  if (mode == "CHAT") return &melo;
  if (mode == "ZIP_FAST" || mode == "ZIP_QUALITY") return &zipVoice;
  return nullptr;
}
#endif
void Require(bool value) {
  if (!value) throw std::runtime_error("voice package");
}
bool Regular(const fs::path& file) {
  return fs::is_regular_file(fs::symlink_status(file)) && fs::hard_link_count(file) == 1;
}
bool Complete(const fs::path& dir, const Pack& pack) {
  if (!fs::is_directory(fs::symlink_status(dir))) return false;
  for (const auto& part : pack.parts) {
    auto file = dir / part.name;
    if (!Regular(file) || fs::file_size(file) != static_cast<uintmax_t>(part.bytes)) return false;
  }
  return true;
}
struct Digest {
#ifdef _WIN32
  BCRYPT_ALG_HANDLE provider = nullptr;
  BCRYPT_HASH_HANDLE state = nullptr;
  ~Digest() {
    if (state) BCryptDestroyHash(state);
    if (provider) BCryptCloseAlgorithmProvider(provider,0);
  }
#else
  CC_SHA256_CTX state{};
#endif
  bool Match(const fs::path& file, const Part& part, const std::atomic<bool>* cancel) {
    if (!Regular(file) || fs::file_size(file) != static_cast<uintmax_t>(part.bytes)) return false;
    std::ifstream input(file,std::ios::binary);
    uint8_t hash[32]{};
#ifdef _WIN32
    Require(BCryptOpenAlgorithmProvider(&provider,BCRYPT_SHA256_ALGORITHM,nullptr,0) == 0 &&
            BCryptCreateHash(provider,&state,nullptr,0,nullptr,0,0) == 0);
#else
    Require(CC_SHA256_Init(&state));
#endif
    std::vector<uint8_t> buffer(65536);
    for (int64_t left = part.bytes; left > 0;) {
      Require(!cancel || !*cancel);
      const auto n = static_cast<uint32_t>(std::min<int64_t>(left,buffer.size()));
      if (!input.read(reinterpret_cast<char*>(buffer.data()),n)) return false;
#ifdef _WIN32
      Require(BCryptHashData(state,buffer.data(),n,0) == 0);
#else
      Require(CC_SHA256_Update(&state,buffer.data(),n));
#endif
      left -= n;
    }
#ifdef _WIN32
    Require(BCryptFinishHash(state,hash,32,0) == 0);
#else
    Require(CC_SHA256_Final(hash,&state));
#endif
    const char* expected = part.hash;
    const char* hex = "0123456789abcdef";
    for (auto b : hash) if (*expected++ != hex[b>>4] || *expected++ != hex[b&15]) return false;
    return true;
  }
};
struct Transfer {
  Pack& pack;
  std::ofstream file;
  int64_t completed, position, limit;
};
struct PackLock {
#ifdef _WIN32
  HANDLE handle;
  explicit PackLock(const fs::path& path)
      : handle(CreateFileW(path.c_str(),GENERIC_WRITE,0,nullptr,OPEN_ALWAYS,FILE_ATTRIBUTE_NORMAL,nullptr)) {
    Require(handle != INVALID_HANDLE_VALUE);
  }
  ~PackLock() { CloseHandle(handle); }
#else
  int fd;
  explicit PackLock(const fs::path& path) : fd(open(path.c_str(),O_CREAT|O_WRONLY|O_NOFOLLOW,0600)) {
    Require(fd >= 0);
    if (flock(fd,LOCK_EX|LOCK_NB)) { close(fd); throw std::runtime_error("busy"); }
  }
  ~PackLock() { close(fd); }
#endif
};
void Install(Pack& pack, const fs::path& root, PhubFetchVoice fetch, bool flat) {
  fs::create_directories(root);
  Require(fs::is_directory(fs::symlink_status(root)));
  PackLock lock(root / (pack.folder + ".lock"));
  const auto dir = root / pack.folder, staging = root / (pack.folder + ".partial");
  fs::create_directories(staging);
  Require(fs::is_directory(fs::symlink_status(staging)));
  int64_t completed = 0;
  for (const auto& part : pack.parts) {
    const auto file = staging / part.name;
    Require(!pack.cancel);
    if (!Digest().Match(file,part,&pack.cancel)) {
      Require(!fs::exists(fs::symlink_status(file)) || Regular(file));
      int64_t offset = fs::exists(file) ? static_cast<int64_t>(fs::file_size(file)) : 0;
      if (offset >= part.bytes) offset = 0;
      Require(fs::space(root).available > static_cast<uintmax_t>(part.bytes-offset)+10485760);
      for (int attempt = 0; attempt < 2; ++attempt) {
        Require(!pack.cancel);
        Transfer tx{pack,std::ofstream(file,std::ios::binary | (offset ? std::ios::app : std::ios::trunc)),
                    completed,offset,part.bytes};
        Require(tx.file.good());
        const bool ok = fetch(part.url,offset,part.bytes,&tx) != 0;
        tx.file.close();
        Require(tx.file.good() && !pack.cancel);
        if (ok && Digest().Match(file,part,&pack.cancel)) break;
        // A server without range support needs a clean second request.
        Require(offset && attempt == 0);
        offset = 0;
      }
    }
    completed += part.bytes;
    pack.percent = static_cast<int>(completed * 100 / pack.total);
  }
  Require(!pack.cancel && Complete(staging,pack));
  if (flat) {
    // Publish to the same fixed location as a manual import, only after SHA-256.
    const auto& part = pack.parts.front();
    const auto destination = root / part.name;
    Require(!fs::exists(fs::symlink_status(destination)) && !pack.cancel);
    fs::rename(staging / part.name,destination);
    std::error_code ignored;
    fs::remove(staging,ignored);
    return;
  }
#ifdef PHUB_SHERPA
  auto backup = root / (pack.folder + ".previous");
  auto clean = [&] {
    if (!fs::exists(backup)) return;
    Require(fs::is_directory(fs::symlink_status(backup)));
    for (const auto& part : pack.parts) fs::remove(backup / part.name);
    if (&pack == &melo) fs::remove(backup / "plus.txt");
    fs::remove(backup);
  };
  clean();
  const bool replace = fs::exists(dir);
  if (replace) {
    Require(fs::is_directory(fs::symlink_status(dir)));
    fs::rename(dir,backup);
  }
  try { fs::rename(staging,dir); }
  catch (...) { if (replace) fs::rename(backup,dir); throw; }
  try { clean(); } catch (...) {}
#endif
}
bool StartTransfer(Pack& pack) {
  if (pack.busy.exchange(true)) return false;
  pack.cancel = false;
  pack.failed = false;
  pack.percent = 0;
  return true;
}
#ifdef PHUB_SHERPA
void RunTransfer(Pack& pack, const char* root, PhubFetchVoice fetch) {
  if (!pack.busy) return;
  try { Install(pack,fs::u8path(root),fetch,false); }
  catch (...) { pack.failed = !pack.cancel; }
  pack.busy = false;
}
#endif
} // namespace

PhubWeight phub_weight_info(int index) {
  std::lock_guard<std::mutex> lock(weightLock);
  auto* row = WeightAt(index);
  if (!row) return {};
  return {row->id.c_str(), row->pack.folder.c_str(), row->title.c_str(),
          row->digest.c_str(), row->pack.total, row->projector};
}
int phub_weight_count() {
  std::lock_guard<std::mutex> lock(weightLock);
  return static_cast<int>(weights.size());
}

PhubVoiceState phub_weight_state(int index) {
  std::lock_guard<std::mutex> lock(weightLock);
  auto* row = WeightAt(index);
  if (!row) return {};
  auto& pack = row->pack;
  const auto* extra = row->followUp;
  const int64_t total = pack.total + (extra ? extra->total : 0);
  const int64_t progress = pack.percent.load()*pack.total + (extra ? extra->percent.load()*extra->total : 0);
  return {1,0,pack.busy.load(),static_cast<int>(progress/total),pack.failed.load(),
          static_cast<int>((total+524288)/1048576)};
}
static int StartWeight(int index, bool bundle) {
  std::lock_guard<std::mutex> lock(weightLock);
  auto* row = WeightAt(index);
  if (!row) return 0;
  for (const auto& weight : weights) if (weight->pack.busy) return 0;
  auto* extra = bundle ? WeightAt(row->projector) : nullptr;
  if (bundle && !extra) return 0;
  row->followUp = extra ? &extra->pack : nullptr;
  if (extra) {
    extra->pack.cancel = false;
    extra->pack.percent = 0;
    extra->pack.failed = false;
  }
  return StartTransfer(row->pack);
}
int phub_weight_start(int index) { return StartWeight(index,false); }
int phub_weight_start_bundle(int index) { return StartWeight(index,true); }
void phub_weight_cancel() {
  std::lock_guard<std::mutex> lock(weightLock);
  for (const auto& weight : weights) weight->pack.cancel = true;
}
void phub_weight_install(const char* root, int index, PhubFetchVoice fetch) {
  std::unique_lock<std::mutex> lock(weightLock);
  auto* row = WeightAt(index);
  if (!row || !row->pack.busy) return;
  auto& main = row->pack;
  auto* extra = row->followUp;
  lock.unlock();
  try {
    Install(main,fs::u8path(root),fetch,true);
    main.percent = 100;
    if (extra) {
      Require(!main.cancel);
      Install(*extra,fs::u8path(root),fetch,true);
      extra->percent = 100;
    }
  } catch (...) { main.failed = !main.cancel; }
  lock.lock();
  row->followUp = nullptr;
  main.busy = false;
}

#include "weight_updates.inc"

PhubVoiceState phub_voice_state(const char* root, const char* mode) {
#ifdef PHUB_SHERPA
  try {
    auto pack = Resolve(mode);
    if (pack) {
      const bool active = pack->busy.load();
      const bool installed = !active && !pack->failed && Complete(fs::u8path(root)/pack->folder,*pack);
      return {1,installed,active,pack->percent.load(),pack->failed.load(),
              static_cast<int>((pack->total+524288)/1048576)};
    }
  } catch (...) {}
#endif
  return {};
}
int phub_voice_start(const char* mode) {
#ifdef PHUB_SHERPA
  if (auto pack = Resolve(mode)) return StartTransfer(*pack);
#endif
  return 0;
}
void phub_voice_cancel(const char* mode) {
#ifdef PHUB_SHERPA
  if (auto pack = Resolve(mode)) pack->cancel = true;
#endif
}
void phub_voice_install(const char* root, const char* mode, PhubFetchVoice fetch) {
#ifdef PHUB_SHERPA
  auto pack = Resolve(mode);
  if (pack) RunTransfer(*pack, root, fetch);
#endif
}
int phub_voice_write(void* transfer, const uint8_t* bytes, size_t size) {
  if (!transfer || (size && !bytes)) return 0;
  auto& tx = *static_cast<Transfer*>(transfer);
  if (!size) return tx.pack.cancel ? 0 : 1;
  if (tx.pack.cancel || size > static_cast<size_t>(tx.limit - tx.position)) return 0;
  if (size && !tx.file.write(reinterpret_cast<const char*>(bytes),static_cast<std::streamsize>(size))) return 0;
  tx.position += size;
  tx.pack.percent = static_cast<int>((tx.completed+tx.position)*100/tx.pack.total);
  return 1;
}

#ifdef PHUB_SHERPA
namespace {
using VoiceEngine = std::unique_ptr<const SherpaOnnxOfflineTts,decltype(&SherpaOnnxDestroyOfflineTts)>;
struct CachedVoice {
  VoiceEngine model{nullptr,SherpaOnnxDestroyOfflineTts};
#ifdef PHUB_TINYMIX
  std::unique_ptr<Engine> tiny;
#endif
  Pack* loaded = nullptr;
  void Open(Pack& pack, const fs::path& dir, const char* assets) {
    if (loaded == &pack) return;
#ifdef PHUB_TINYMIX
    tiny.reset();
#endif
    model.reset();
    loaded = nullptr;
    PackLock lock(dir.parent_path() / (pack.folder + ".lock"));
    Require(Complete(dir,pack));
    for (const auto& part : pack.parts) {
      if (!Digest().Match(dir / part.name,part,nullptr)) {
        pack.failed = true;
        throw std::runtime_error("corrupt voice");
      }
    }
#ifdef PHUB_TINYMIX
    if (&pack == &tinyMix) {
      tiny = std::make_unique<Engine>(fs::u8path(assets).parent_path(),(dir/"announcers.onnx").c_str());
      loaded = &pack;
      return;
    }
#endif
    SherpaOnnxOfflineTtsConfig config{};
    config.max_num_sentences = 1;
    config.silence_scale = .2f;
    config.model.num_threads = &pack == &zipVoice ? 4 : 3;
    config.model.provider = "cpu";
    const auto path = dir.u8string() + "/";
    Require(path.find(',') == std::string::npos);
    const auto tokens = path+"tokens.txt";
    const auto encoder = path+"text_encoder.onnx", decoder = path+"fm_decoder.onnx";
    const auto vocoder = path+"vocos_24khz.onnx";
    const auto network = path + (&pack == &male ? "vits-aishell3.int8.onnx" : "model.onnx");
    std::string lexicon = path+"lexicon.txt", rules;
    if (&pack == &zipVoice) {
      lexicon += "," + path+"lexicon-en-us.txt";
      auto& zip = config.model.zipvoice;
      zip.tokens = tokens.c_str();
      zip.encoder = encoder.c_str();
      zip.decoder = decoder.c_str();
      zip.vocoder = vocoder.c_str();
      zip.lexicon = lexicon.c_str();
      zip.feat_scale = .1f;
      zip.t_shift = .5f;
      zip.target_rms = .1f;
      zip.guidance_scale = 3.f;
    } else {
      if (&pack == &melo) {
        auto extras = Read(assets,"melo.txt",338,"b5a588ae3f2ab23dcd99647aea8bfa61d3f38f951cb2a894594de57157eb761d");
        std::istringstream terms(std::string(extras.begin(),extras.end()));
        std::set<std::string> words;
        std::string line;
        while (std::getline(terms,line)) words.insert(line.substr(0,line.find(' ')));
        std::ifstream input(dir/"lexicon.txt",std::ios::binary);
        Require(input.good());
        const auto plus = dir/"plus.txt";
        Require(!fs::exists(fs::symlink_status(plus)) || Regular(plus));
        std::ofstream out(plus,std::ios::binary | std::ios::trunc);
        while (std::getline(input,line))
          if (!words.count(line.substr(0,line.find(' ')))) out << line << '\n';
        out.write(reinterpret_cast<const char*>(extras.data()),static_cast<std::streamsize>(extras.size()));
        out.close();
        Require(input.eof() && out.good());
        lexicon = plus.u8string();
        rules = path+"phone.fst,"+path+"date.fst,"+path+"number.fst,"+path+"new_heteronym.fst";
        config.rule_fsts = rules.c_str();
      }
      auto& vits = config.model.vits;
      vits.tokens = tokens.c_str();
      vits.model = network.c_str();
      vits.lexicon = lexicon.c_str();
      vits.noise_scale = &pack == &male ? .667f : .6f;
      vits.noise_scale_w = &pack == &male ? .8f : 1.f;
      vits.length_scale = 1.f;
    }
    model.reset(SherpaOnnxCreateOfflineTts(&config));
    Require(model != nullptr);
    loaded = &pack;
  }
};
int Deliver(const float* samples, int count, int rate, PhubVoiceOutput output, void* context) {
  std::vector<int16_t> pcm;
  pcm.reserve(count);
  for (int i=0;i<count;++i) {
    const float v = samples[i];
    Require(std::isfinite(v));
    pcm.push_back(static_cast<int16_t>(std::clamp(v,-1.f,1.f)*32767.f));
  }
  return !output(context,pcm.data(),count,rate);
}
std::string Normalized(const std::string& text, bool zip) {
  static const std::regex terms("wi-fi|wifi|bluetooth|python|json",std::regex::icase);
  std::string line;
  size_t start = 0;
  auto letter = [](char c){return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');};
  for (std::sregex_iterator it(text.begin(),text.end(),terms),end; it != end; ++it) {
    const auto i = static_cast<size_t>(it->position());
    const auto after = i+it->length();
    if ((i && letter(text[i-1])) || (after < text.size() && letter(text[after]))) continue;
    auto word = it->str();
    word.erase(std::remove(word.begin(),word.end(),'-'),word.end());
    for (auto& c : word) if (c >= 'A' && c <= 'Z') c += 'a'-'A';
    line += text.substr(start,i-start) + (zip && word == "json" ? "j s o n" : word);
    start = after;
  }
  return line + text.substr(start);
}
}
#endif
int phub_voice_render(const char* root, const char* assets, const char* mode, const char* text,
                      const char* transcript, const uint8_t* reference, size_t bytes,
                      PhubVoiceOutput output, void* context) {
#ifdef PHUB_SHERPA
  try {
    static std::mutex mutex;
    static CachedVoice cache;
    std::lock_guard<std::mutex> guard(mutex);
    auto* pack = Resolve(mode);
    Require(pack && pack != &audioTagger && pack != &senseVoice && !pack->busy && !pack->failed && text && *text && std::strlen(text) <= 12288 &&
            output && !output(context,nullptr,0,0));
    cache.Open(*pack,fs::u8path(root)/pack->folder,assets);
#ifdef PHUB_TINYMIX
    if (cache.tiny) {
      std::vector<float> audio;
      cache.tiny->render(text,std::string(mode) == "TINY_FEMALE" ? 1 : 0,audio);
      Require(!audio.empty() && audio.size() <= 24000*120);
      return Deliver(audio.data(),static_cast<int>(audio.size()),24000,output,context);
    }
#endif
    SherpaOnnxGenerationConfig generation{};
    generation.speed = 1.f;
    generation.silence_scale = .2f;
    generation.sid = pack == &male ? 10 : 0;
    std::vector<float> samples;
    Data builtin;
    if (pack == &zipVoice) {
      if (!reference && !bytes) {
        builtin = Read(assets,"zipvoice-ref.pcm",150160,"f6f461e77ec507475b8e81ee6fab17f0fb356ba9916e8cee9e1393f0f41d26b1");
        reference = builtin.data();
        bytes = builtin.size();
        transcript = "今天有点累吧？早点休息，明天见。";
      }
      Require(reference && transcript && *transcript && bytes >= 48000 && bytes <= 720000 && bytes % 2 == 0);
      for (size_t i=0; i<bytes; i+=2)
        samples.push_back(static_cast<int16_t>(reference[i] | reference[i+1]<<8)/32768.f);
      generation.silence_scale = 1.f;
      generation.reference_audio = samples.data();
      generation.reference_audio_len = static_cast<int32_t>(samples.size());
      generation.reference_sample_rate = 24000;
      generation.reference_text = transcript;
      generation.num_steps = std::string(mode) == "ZIP_FAST" ? 4 : 8;
      generation.extra = R"({"min_words_in_sentence":"10","max_words_in_sentence":"40"})";
    }
    const auto normalized = Normalized(text,pack == &zipVoice);
    struct State { PhubVoiceOutput output; void* context; } state{output,context};
    auto progress = [](const float*,int32_t,float,void* opaque) -> int32_t {
      const auto& s = *static_cast<State*>(opaque);
      return s.output(s.context,nullptr,0,0) ? 0 : 1;
    };
    auto release = SherpaOnnxDestroyOfflineTtsGeneratedAudio;
    std::unique_ptr<const SherpaOnnxGeneratedAudio,decltype(release)> result(
      SherpaOnnxOfflineTtsGenerateWithConfig(cache.model.get(),normalized.c_str(),&generation,progress,&state),release);
    Require(result && result->samples && result->n > 0 && result->sample_rate >= 8000 &&
            result->sample_rate <= 48000 && result->n <= 120*result->sample_rate);
    return Deliver(result->samples,result->n,result->sample_rate,output,context);
  } catch (...) { return 0; }
#else
  return 0;
#endif
}

#include "audio.inc"
#include "transcript.inc"
