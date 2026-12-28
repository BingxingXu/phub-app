// One recognizer per preparation job. PCM and timestamps are limited to a
// single Android-sized window. No media path or credentials enter Sherpa.
#ifdef PHUB_SHERPA
namespace {
struct Transcript {
  const SherpaOnnxOfflineRecognizer* asr=nullptr;
  std::string vadFile;
  ~Transcript() { if (asr) SherpaOnnxDestroyOfflineRecognizer(asr); }

  static int Cut(const float* samples,int n,int first) {
    if (n-first<=80000) return n;
    int best=first+64000;
    double lowest=std::numeric_limits<double>::infinity();
    for (int at=first+32000;at<=std::min(first+80000,n-16000);at+=160) {
      double energy=0;
      for (int i=at-640;i<at+640;++i) energy+=samples[i]*samples[i];
      if (energy<=lowest) { lowest=energy; best=at; }
    }
    return best;
  }
  void Read(const int16_t* pcm,int n,PhubDialogue emit,void* ctx) {
    SherpaOnnxVadModelConfig cfg{};
    cfg.provider="cpu";
    cfg.sample_rate=16000;
    cfg.num_threads=1;
    cfg.silero_vad.model=vadFile.c_str();
    cfg.silero_vad.window_size=512;
    cfg.silero_vad.threshold=0.53f;
    cfg.silero_vad.min_silence_duration=0.19f;
    cfg.silero_vad.min_speech_duration=0.20f;
    cfg.silero_vad.max_speech_duration=5.f;
    std::unique_ptr<const SherpaOnnxVoiceActivityDetector,decltype(&SherpaOnnxDestroyVoiceActivityDetector)>
        detector(SherpaOnnxCreateVoiceActivityDetector(&cfg,100.f),SherpaOnnxDestroyVoiceActivityDetector);
    Require(detector!=nullptr);
    auto* vad=detector.get();
    for (int offset=0;offset<n;offset+=512) {
      if (offset%16384==0) Require(emit(ctx,0,0,nullptr)!=0);
      float frame[512]{};
      for (int i=0;i<std::min(n-offset,512);++i) frame[i]=pcm[offset+i]/32768.f;
      SherpaOnnxVoiceActivityDetectorAcceptWaveform(vad,frame,512);
    }
    SherpaOnnxVoiceActivityDetectorFlush(vad);
    while (!SherpaOnnxVoiceActivityDetectorEmpty(vad)) {
      std::unique_ptr<const SherpaOnnxSpeechSegment,decltype(&SherpaOnnxDestroySpeechSegment)>
          segment(SherpaOnnxVoiceActivityDetectorFront(vad),SherpaOnnxDestroySpeechSegment);
      Require(segment && segment->samples && segment->start>=0 && segment->start<n+512 &&
              segment->n>0 && segment->n<=n+512);
      SherpaOnnxVoiceActivityDetectorPop(vad);
      for (int from=0;from<segment->n;) {
        Require(emit(ctx,0,0,nullptr)!=0);
        const int to=Cut(segment->samples,segment->n,from);
        const int start=static_cast<int>((segment->start+from)/16);
        const int end=std::min(n/16,static_cast<int>((segment->start+to)/16));
        if (end<=start) break;
        std::unique_ptr<const SherpaOnnxOfflineStream,decltype(&SherpaOnnxDestroyOfflineStream)>
            stream(SherpaOnnxCreateOfflineStream(asr),SherpaOnnxDestroyOfflineStream);
        Require(stream!=nullptr);
        SherpaOnnxAcceptWaveformOffline(stream.get(),16000,segment->samples+from,to-from);
        SherpaOnnxDecodeOfflineStream(asr,stream.get());
        std::unique_ptr<const SherpaOnnxOfflineRecognizerResult,decltype(&SherpaOnnxDestroyOfflineRecognizerResult)>
            row(SherpaOnnxGetOfflineStreamResult(stream.get()),SherpaOnnxDestroyOfflineRecognizerResult);
        Require(row && row->text && std::strlen(row->text)<=8192);
        if (*row->text) Require(emit(ctx,start,end,row->text)!=0);
        from=to;
      }
    }
  }
};
}
#endif

void* phub_transcript_open(const char* root) {
#ifdef PHUB_SHERPA
  try {
    Require(root && !senseVoice.busy && !senseVoice.failed);
    auto dir=fs::u8path(root)/senseVoice.folder;
    PackLock lock(dir.parent_path()/(senseVoice.folder+".lock"));
    for (const auto& part:senseVoice.parts) {
      if (!Digest().Match(dir/part.name,part,nullptr)) {
        senseVoice.failed=true;
        return nullptr;
      }
    }
    const auto model=(dir/"model.int8.onnx").u8string();
    const auto tokens=(dir/"tokens.txt").u8string();
    SherpaOnnxOfflineRecognizerConfig config{};
    config.feat_config.sample_rate=16000;
    config.feat_config.feature_dim=80;
    config.model_config.sense_voice.model=model.c_str();
    config.model_config.sense_voice.language="auto";
    config.model_config.tokens=tokens.c_str();
    config.model_config.num_threads=3;
    config.model_config.provider="cpu";
    config.decoding_method="greedy_search";
    auto job=std::make_unique<Transcript>();
    job->vadFile=(dir/"vad.onnx").u8string();
    job->asr=SherpaOnnxCreateOfflineRecognizer(&config);
    Require(job->asr!=nullptr);
    return job.release();
  } catch (...) {}
#else
  (void)root;
#endif
  return nullptr;
}
int phub_transcript_read(void* job,const int16_t* pcm,int count,PhubDialogue emit,void* context) {
#ifdef PHUB_SHERPA
  try {
    Require(job && pcm && count>0 && count<=90000*16 && emit);
    static_cast<Transcript*>(job)->Read(pcm,count,emit,context);
    return 1;
  } catch (...) {}
#else
  (void)job; (void)pcm; (void)count; (void)emit; (void)context;
#endif
  return 0;
}
void phub_transcript_close(void* job) {
#ifdef PHUB_SHERPA
  delete static_cast<Transcript*>(job);
#else
  (void)job;
#endif
}
