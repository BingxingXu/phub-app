#include "../voice/speech.h"
#include <cassert>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <random>
#include <stdexcept>
#include <string>

// Same fixture and PCM byte order as Android's HostOfflineVoiceTest.
struct Recording {
  int samples = 0;
  uint32_t crc = 0xffffffffu;
  static int Receive(void* context, const int16_t* pcm, int n) {
    auto& recording = *static_cast<Recording*>(context);
    assert(n == 200);
    recording.samples += n;
    for (int i = 0; i < n; ++i) {
      recording.crc ^= static_cast<uint16_t>(pcm[i]);
      for (int bit = 0; bit < 16; ++bit)
        recording.crc = (recording.crc >> 1) ^ (recording.crc & 1u ? 0xedb88320u : 0u);
    }
    return 0;
  }
};
// Uses no model files. Exercise the same native journal for single and split
// clips, including a power loss in the middle of the last saved record.
static void CheckAnalysisCache() {
  namespace fs=std::filesystem;
  auto root=fs::temp_directory_path()/("phub-analysis-"+std::to_string(std::random_device{}()));
  if (!fs::create_directory(root)) throw std::runtime_error("analysis fixture");
  auto video=(root/"video.mp4").u8string();
  auto audio=(root/"audio.m4a").u8string();
  std::ofstream(root/"video.mp4")<<"picture";
  std::ofstream(root/"audio.m4a")<<"sound";
  auto path=root/"video.mp4.analysis-partial";
  std::string plan="1"+std::string(64,'b');
  auto open=[&](bool resume){
    return phub_analysis_open(video.c_str(),audio.c_str(),plan.c_str(),60000,resume);
  };
  auto job=open(false);
  assert(job);
  for (int i=0;i<17;++i)
    assert(phub_analysis_write(job,1,i*1000,0.5,"sample")==1);
  phub_analysis_close(job);
  char saved[2114]{},text[241]{};
  double value=0;
  assert(phub_analysis_plan(video.c_str(),audio.c_str(),saved,sizeof(saved)) && plan==saved);
  assert(!phub_analysis_plan(video.c_str(),video.c_str(),saved,sizeof(saved)));
  assert(!phub_analysis_open(video.c_str(),audio.c_str(),"1",60000,1));
  assert(!phub_analysis_open(video.c_str(),audio.c_str(),plan.c_str(),59000,1));
  fs::resize_file(path,fs::file_size(path)-2);
  job=open(true);
  assert(job);
  for (int i=0;i<16;++i) {
    assert(phub_analysis_read(job,1,i*1000,&value,text)==1);
    assert(value==0.5 && std::strcmp(text,"sample")==0);
  }
  assert(phub_analysis_read(job,1,16000,&value,text)==0);
  assert(phub_analysis_write(job,1,16000,0.3,"new")==1);
  phub_analysis_close(job);
  job=open(true);
  assert(phub_analysis_read(job,1,1,&value,text)==0);
  assert(phub_analysis_write(job,1,1,0.8,"replacement")==1);
  phub_analysis_close(job);
  job=open(true);
  assert(phub_analysis_read(job,1,1,&value,text)==1 && value==0.8);
  assert(phub_analysis_read(job,1,1000,&value,text)==0);
  phub_analysis_close(job);
  std::ofstream(root/"audio.m4a",std::ios::app)<<"changed";
  assert(!open(true));
  job=open(false);
  assert(phub_analysis_read(job,1,1,&value,text)==0);
  phub_analysis_close(job);
  auto first=root/"video.mp4.events-0.jsonl";
  auto second=root/"video.mp4.events-1.jsonl";
  job=open(true);
  assert(job && phub_events_begin(job,0) && phub_events_seal(job));
  phub_events_commit(job,1);
  phub_analysis_close(job);
  assert(fs::exists(first));
  job=open(true);
  assert(job && phub_events_begin(job,1) && phub_events_seal(job));
  phub_analysis_close(job);
  assert(fs::exists(first) && !fs::exists(second));
  job=open(true);
  assert(job && phub_events_begin(job,1) && phub_events_seal(job));
  phub_events_commit(job,1);
  phub_analysis_close(job);
  assert(!fs::exists(first) && fs::exists(second));
  fs::remove(second);
  fs::remove(path);
  fs::remove(root/"video.mp4");
  fs::remove(root/"audio.m4a");
  fs::remove(root);
}

// No network or weights. Never publish the partial file, even if the
// transport reports success, and resume only at the bytes actually written.
static void CheckWeights() {
  namespace fs = std::filesystem;
  auto root = fs::temp_directory_path()/("phub-weights-"+std::to_string(std::random_device{}()));
  if (!fs::create_directory(root)) throw std::runtime_error("weight fixture");
  auto dir = root.u8string();
  assert(phub_weight_count() == 7 && !phub_weight_info(-1).id && !phub_weight_info(7).id);
  const auto first = phub_weight_info(0);
  assert(first.projector == 1 && phub_weight_info(2).projector == 3);
  assert(!*phub_weight_info(3).title && phub_weight_info(4).projector < 0);
  const std::string v4 = "4 547313888 eabf967af534b9a6956d312dd5cdc42e8b46b1fa " +
                          std::string(phub_weight_info(6).digest) + "\n";
  auto updated = v4 + "5 547313888 " + std::string(40,'a') + " " + std::string(64,'b');
  assert(phub_weight_catalog(dir.c_str(), updated.c_str()));
  assert(phub_weight_count() == 8 && phub_weight_info(0).id == first.id);
  assert(std::string(phub_weight_info(7).id) == "phub-v5" && phub_weight_info(7).projector < 0);
  assert(!phub_weight_catalog(dir.c_str(), v4.c_str()));
  updated.back() = 'c';
  assert(!phub_weight_catalog(dir.c_str(), updated.c_str()));
  assert(!phub_weight_catalog(dir.c_str(), (v4 + v4).c_str()));
  assert(phub_weight_catalog(dir.c_str(), nullptr) && phub_weight_count() == 8);
  // Partial bytes must not even reach the digest verifier.
  auto verify = [](const char*,int64_t,const char*,void*,int (*)(void*)) -> int {
    assert(false);
    return 0;
  };
  assert(!phub_weight_start_bundle(4));
  assert(phub_weight_start_bundle(0) && !phub_weight_start(1) && !phub_weight_start(7));
  assert(phub_weight_state(0).mib == (532517120 + 204987232 + 524288) / 1048576);
  phub_weight_install(dir.c_str(),0,verify,[](const char* url,int64_t offset,int64_t size,void* tx) {
    assert(!offset && size==532517120 && std::strstr(url,"Qwen3.5-0.8B-Q4_K_M.gguf"));
    const uint8_t bytes[] = {1,2,3};
    assert(phub_voice_write(tx,bytes,sizeof(bytes)));
    return 1;
  });
  assert(phub_weight_state(0).failed && !fs::exists(root/"rig-qw08.gguf"));
  assert(phub_weight_start(0));
  phub_weight_install(dir.c_str(),0,verify,[](const char*,int64_t offset,int64_t,void* tx) {
    assert(offset==3);
    phub_weight_cancel();
    assert(!phub_voice_write(tx,nullptr,0));
    return 0;
  });
  auto state = phub_weight_state(0);
  assert(!state.failed && !state.downloading && !fs::exists(root/"rig-qw08.gguf"));
  fs::remove_all(root);
}

int main(int argc, char** argv) {
  CheckWeights();
  CheckAnalysisCache();
  assert(argc == 2);
  assert(!phub_voice_state(argv[1],"MALE").enabled);
  assert(!phub_voice_start("MALE"));
#ifndef PHUB_SHERPA
  assert(!phub_voice_state(argv[1],"VIDEO_AUDIO").enabled);
  assert(!phub_audio_open(argv[1],0));
#endif
  assert(!phub_audio_push(nullptr,nullptr,0));
  assert(!phub_audio_finish(nullptr,1000,nullptr,2));
  phub_audio_close(nullptr);
  assert(!phub_transcript_open(nullptr));
  assert(!phub_transcript_read(nullptr,nullptr,0,nullptr,nullptr));
  phub_transcript_close(nullptr);
  const char* text = "早上好，我是你的 AI 助理。请打开 Remotion。Keep the wings level.";
  Recording output;
  assert(phub_ltvox(argv[1],text,std::strlen(text),Recording::Receive,&output));
  assert(output.samples == 87600 && ~output.crc == 0x4853b7a2u);
  int calls = 0;
  auto cancel = [](void* context,const int16_t*,int) { return ++*static_cast<int*>(context); };
  assert(!phub_ltvox(argv[1],text,std::strlen(text),cancel,&calls));
  assert(calls == 1);
}
