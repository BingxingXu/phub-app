// Shared with Apple AVAssetReader and Windows Media Foundation. Only decoded
// PCM enters the tagger. Per-frame events stay inside the local job.
#ifdef PHUB_SHERPA
namespace {
struct AudioJob {
  static constexpr size_t window=32000, step=8000;
  struct Frame { int64_t start,end; float activity,voice,whisper; };
  std::vector<Frame> frames;
  std::array<float,window> buffer{};
  std::array<float,step> tail{};
  size_t count=0;
  int64_t offset=0, start=0;
  checkpoint::Journal* journal=nullptr;
  const SherpaOnnxAudioTagging* tagger=nullptr;
  ~AudioJob() { if (tagger) SherpaOnnxDestroyAudioTagging(tagger); }
  void Classify(size_t size,int64_t sample) {
    Require(size && sample>=0 && sample<=86400000LL*16);
    const uint64_t pos=uint64_t(start)*16+sample;
    ScoreRow scores{};
    const auto cached=journal ? journal->Get(33,pos,scores.data(),sizeof(scores)) : 0;
    if (cached) {
      Require(cached==sizeof(scores));
      for (float score:scores) Require(score>=0 && score<=1);
    } else {
      auto stream=SherpaOnnxAudioTaggingCreateOfflineStream(tagger);
      Require(stream!=nullptr);
      SherpaOnnxAcceptWaveformOffline(stream,16000,buffer.data(),static_cast<int32_t>(window));
      auto events=SherpaOnnxAudioTaggingCompute(tagger,stream,527);
      constexpr int labels[]={25,38,24,15,0,41,43};
      const bool classified=events && events[0];
      if (events) {
        for (int i=0;i<527 && events[i];++i) {
          const auto& event=*events[i];
          if (!std::isfinite(event.prob)) continue;
          const auto score=std::clamp(event.prob,0.f,1.f);
          for (size_t j=0;j<scores.size();++j)
            if (event.index==labels[j]) scores[j]=score;
        }
        SherpaOnnxAudioTaggingFreeResults(events);
      }
      SherpaOnnxDestroyOfflineStream(stream);
      Require(classified);
      if (journal) journal->Put(33,pos,scores.data(),sizeof(scores));
    }
    float voice=*std::max_element(scores.begin(),scores.begin()+5);
    float whisper=scores[3];
    double energy=0;
    for (size_t i=0;i<size;++i) energy+=buffer[i]*buffer[i];
    double db=10*std::log10(std::max(1e-12,energy/size));
    auto from=start+sample/16;
    const auto to=from+std::max<int64_t>(1,static_cast<int64_t>(size)/16);
    if (journal) journal->events.Append(from,to,db,scores);
    frames.push_back({from,to,
                      static_cast<float>(std::clamp((db+60)/60,0.,1.)),voice,whisper});
  }
  void Push(const int16_t* pcm,int n) {
    for (int i=0;i<n;++i) {
      buffer[count++]=pcm[i]/32768.f;
      if (count!=window) continue;
      Classify(count,offset);
      std::copy_n(buffer.begin(),step,tail.begin());
      std::memmove(buffer.data(),buffer.data()+step,(window-step)*sizeof(float));
      count-=step;
      offset+=step;
    }
  }
  void Finish(int64_t duration,float* out,int bins) {
    if (!offset) Classify(count,0);
    else if (count>window-step) {
      auto gap=window-count;
      std::memmove(buffer.data()+gap,buffer.data(),count*sizeof(float));
      std::copy_n(tail.end()-gap,gap,buffer.begin());
      Classify(window,offset-static_cast<int64_t>(gap));
    }
    auto center=[](const Frame& f){ return (f.start+f.end)/2; };
    size_t pos=0;
    std::fill_n(out,3*bins,0.f);
    for (int i=0;i<bins;++i) {
      for (int64_t t=duration*i/bins;t<duration*(i+1)/bins;t+=500) {
        if (t<frames.front().start || t>frames.back().end) continue;
        while (pos+1<frames.size() && t-center(frames[pos])>center(frames[pos+1])-t) ++pos;
        const auto& f=frames[pos];
        out[i]=std::max(out[i],f.activity);
        out[bins+i]=std::max(out[bins+i],f.voice);
        out[2*bins+i]=std::max(out[2*bins+i],f.whisper);
      }
    }
  }
};
}  // namespace
#endif

void* phub_audio_open(const char* root,int64_t start_ms) {
#ifdef PHUB_SHERPA
  try {
    Require(root && start_ms>=0 && start_ms<=86400000 && !audioTagger.busy);
    auto dir=fs::u8path(root)/audioTagger.folder;
    for (const auto& part:audioTagger.parts) {
      if (!Digest().Match(dir/part.name,part,nullptr)) {
        audioTagger.failed=true;
        return nullptr;
      }
    }
    auto model=(dir/audioTagger.parts[0].name).u8string();
    auto labels=(dir/audioTagger.parts[1].name).u8string();
    SherpaOnnxAudioTaggingConfig config{};
    config.model.zipformer.model=model.c_str();
    config.model.provider="cpu";
    config.model.num_threads=1;
    config.labels=labels.c_str();
    config.top_k=527;
    auto job=std::make_unique<AudioJob>();
    job->start=start_ms;
    job->tagger=SherpaOnnxCreateAudioTagging(&config);
    Require(job->tagger!=nullptr);
    return job.release();
  } catch (...) {}
#endif
  return nullptr;
}
void phub_audio_resume(void* job,void* journal) {
#ifdef PHUB_SHERPA
  if (job) static_cast<AudioJob*>(job)->journal=static_cast<checkpoint::Journal*>(journal);
#else
  (void)job; (void)journal;
#endif
}
int phub_audio_push(void* job,const int16_t* pcm,int samples) {
#ifdef PHUB_SHERPA
  try {
    Require(job && pcm && samples>0 && samples<=32000);
    static_cast<AudioJob*>(job)->Push(pcm,samples);
    return 1;
  } catch (...) {}
#endif
  return 0;
}
int phub_audio_finish(void* job,int64_t duration,float* tracks,int bins) {
#ifdef PHUB_SHERPA
  try {
    Require(job && duration>0 && duration<=86400000 && tracks && bins>=1 && bins<=4096);
    static_cast<AudioJob*>(job)->Finish(duration,tracks,bins);
    return 1;
  } catch (...) {}
#endif
  return 0;
}
void phub_audio_close(void* job) {
#ifdef PHUB_SHERPA
  delete static_cast<AudioJob*>(job);
#endif
}
