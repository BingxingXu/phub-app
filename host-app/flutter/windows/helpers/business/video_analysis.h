#pragma once
#include "video_decode.h"
#include "video_plan.h"
#include "../media/bridge.h"
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <wrl/client.h>
#include <algorithm>
#include <thread>
#include <filesystem>
#include <set>
#include <cmath>
#include <nlohmann/json.hpp>

namespace phub::video {
// Use the same identity as the native analysis journal, including split audio.
inline std::string FileVersion(const std::wstring& path) {
  web::Handle file(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_DELETE,nullptr,
      OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
  BY_HANDLE_FILE_INFORMATION info{};
  auto size=Size(file.Get());
  if (!size || !GetFileInformationByHandle(file.Get(),&info)) return {};
  return std::to_string(info.dwVolumeSerialNumber)+"-"+std::to_string(info.nFileIndexHigh)+"-"+
    std::to_string(info.nFileIndexLow)+"-"+std::to_string(size)+"-"+
    std::to_string(info.ftLastWriteTime.dwHighDateTime)+"-"+std::to_string(info.ftLastWriteTime.dwLowDateTime);
}
inline std::string Fingerprint(const std::wstring& path) {
  auto video=FileVersion(path);
  media::Require(!video.empty());
  if (!HasAudio(path)) return video;
  auto audio=FileVersion(AudioPath(path));
  media::Require(!audio.empty());
  return video+":"+audio;
}
inline std::string PendingPlan(const std::wstring& path) {
  return SavedPlan(std::filesystem::path(path).u8string(),
      std::filesystem::path(HasAudio(path) ? AudioPath(path) : path).u8string());
}

inline Json Trace(const std::wstring& file,const std::string& fingerprint) {
  web::Handle data(CreateFileW(file.c_str(),GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_DELETE,nullptr,OPEN_EXISTING,
                               FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
  auto size=Size(data.Get());
  if (!size || size>=16*1024*1024) return {};
  std::string bytes(static_cast<size_t>(size),'\0');
  DWORD count=0;
  if (!ReadFile(data.Get(),bytes.data(),static_cast<DWORD>(size),&count,nullptr) || count!=size) return {};
  return ParseTrace(bytes,fingerprint);
}

inline void SaveTrace(const std::wstring& path,const Json& trace,const std::atomic<bool>* cancelled=nullptr,
                      const std::string& audioRevision={}) {
  using media::Require;
  const auto bytes=trace.dump();
  Require(bytes.size()<16*1024*1024);
  auto track=path+L".brightness";
  auto temporary=track+L"."+std::to_wstring(GetCurrentProcessId())+L".tmp";
  web::Handle out(CreateFileW(temporary.c_str(),GENERIC_WRITE,0,nullptr,CREATE_NEW,
                              FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
  Require(out.Get()!=INVALID_HANDLE_VALUE);
  DWORD n=0;
  bool saved=WriteFile(out.Get(),bytes.data(),static_cast<DWORD>(bytes.size()),&n,nullptr) && n==bytes.size();
  if (!out.Close() || !saved || (cancelled && *cancelled) ||
      (!audioRevision.empty() && FileVersion(track)!=audioRevision) ||
      !MoveFileExW(temporary.c_str(),track.c_str(),MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH)) {
    DeleteFileW(temporary.c_str());
    throw media::Denied{"storage_error"};
  }
}

class Analysis {
  std::atomic<bool> cancelled_{false};
  std::thread worker_;
  static double Brightness(IMFSample* sample,UINT32 w,UINT32 h,LONG pitch,Json* thumbnail=nullptr) {
    auto stride=static_cast<UINT32>(std::abs(pitch));
    ComPtr<IMFMediaBuffer> pixels;
    Check(sample->ConvertToContiguousBuffer(&pixels));
    BYTE* data=nullptr;
    DWORD length=0;
    Check(pixels->Lock(&data,nullptr,&length));
    struct Release { IMFMediaBuffer* buffer; ~Release(){ buffer->Unlock(); } } unlock{pixels.Get()};
    media::Require(stride>=w*4 && uint64_t(stride)*h<=length);
    const auto scale=std::max({w,h,96u});
    const auto rows=std::max(1u,96*h/scale),cols=std::max(1u,96*w/scale);
    std::string rgb;
    if (thumbnail) rgb.reserve(rows*cols*6);
    constexpr char digits[]="0123456789abcdef";
    double total=0;
    for (UINT32 y=0;y<rows;++y) {
      auto line=(2*y+1)*h/(2*rows);
      const auto row=data+(pitch<0 ? h-1-line : line)*stride;
      for (UINT32 x=0;x<cols;++x) {
        const auto pixel=row+((2*x+1)*w/(2*cols))*4;
        if (thumbnail) for (int c=2;c>=0;--c) {
          rgb+=digits[pixel[c]>>4];
          rgb+=digits[pixel[c]&15];
        }
        total+=0.2126*pixel[2]+0.7152*pixel[1]+0.0722*pixel[0];
      }
    }
    if (thumbnail) *thumbnail=Json{{"width",cols},{"height",rows},{"rgb",std::move(rgb)}};
    return std::min(1.0,total/(255.0*rows*cols));
  }
  std::string root_;
  std::vector<Hook> hooks_;
  const bool resume_;
  const std::string audioRevision_;
  Json notes_;
  Json SoundTracks(const std::wstring& path,uint64_t ms,void* journal) {
    using media::Require;
    ComPtr<IMFByteStream> input;
    Check(MFCreateFile(MF_ACCESSMODE_READ,MF_OPENMODE_FAIL_IF_NOT_EXIST,MF_FILEFLAGS_NONE,path.c_str(),&input));
    ComPtr<IMFSourceReader> reader;
    Check(MFCreateSourceReaderFromByteStream(input.Get(),nullptr,&reader));
    constexpr DWORD channel=MF_SOURCE_READER_FIRST_AUDIO_STREAM;
    Check(reader->SetStreamSelection(MF_SOURCE_READER_ALL_STREAMS,FALSE));
    auto selected=reader->SetStreamSelection(channel,TRUE);
    if (selected==MF_E_INVALIDSTREAMNUMBER) return nullptr;
    Check(selected);
    ComPtr<IMFMediaType> type;
    Check(MFCreateMediaType(&type));
    Check(type->SetGUID(MF_MT_MAJOR_TYPE,MFMediaType_Audio));
    Check(type->SetGUID(MF_MT_SUBTYPE,MFAudioFormat_PCM));
    Check(type->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE,16));
    Check(type->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS,1));
    Check(type->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND,16000));
    Check(type->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT,2));
    Check(type->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND,32000));
    Check(reader->SetCurrentMediaType(channel,nullptr,type.Get()));
    std::unique_ptr<void,decltype(&phub_audio_close)> job(nullptr,phub_audio_close);
    while (!cancelled_) {
      DWORD flags=0;
      LONGLONG at=0;
      ComPtr<IMFSample> sample;
      Check(reader->ReadSample(channel,0,nullptr,&flags,&at,&sample));
      Require(!(flags&(MF_SOURCE_READERF_ERROR|MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED)));
      if (sample) {
        if (!job) {
          job.reset(phub_audio_open(root_.c_str(),std::max<int64_t>(0,at/10000)));
          phub_audio_resume(job.get(),journal);
        }
        Require(bool(job));
        ComPtr<IMFMediaBuffer> buffer;
        Check(sample->ConvertToContiguousBuffer(&buffer));
        BYTE* bytes=nullptr;
        DWORD length=0;
        Check(buffer->Lock(&bytes,nullptr,&length));
        struct Release { IMFMediaBuffer* buffer; ~Release(){ buffer->Unlock(); } } unlock{buffer.Get()};
        Require(length%2==0 && length<=4*1024*1024);
        for (DWORD i=0;i<length;i+=16000) {
          Require(!cancelled_ && phub_audio_push(job.get(),reinterpret_cast<const int16_t*>(bytes+i),
                                                static_cast<int>(std::min<DWORD>(16000,length-i)/2)));
        }
        const auto elapsed=std::min<uint64_t>(ms,std::max<int64_t>(0,at/10000));
        progress=static_cast<int>(((frames ? 30 : 0)+(frames ? 69 : 99)*elapsed/ms)/(hooks_.empty()?1:2));
      }
      if (flags&MF_SOURCE_READERF_ENDOFSTREAM) break;
    }
    const int bins=static_cast<int>(std::clamp<uint64_t>(ms/500,1,4096));
    std::vector<float> tracks(3*bins);
    Require(!cancelled_ && job && phub_audio_finish(job.get(),static_cast<int64_t>(ms),tracks.data(),bins));
    Json result=Json::array();
    for (int i=0;i<3;++i) result.push_back(std::vector<float>(tracks.begin()+i*bins,tracks.begin()+(i+1)*bins));
    return result;
  }
  void Decode(const std::wstring& path) {
    using media::Require;
    web::Handle pin(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,
                                FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    Require(Size(pin.Get())>0);
    Framework framework;
    ComPtr<IMFByteStream> stream;
    Check(MFCreateFile(MF_ACCESSMODE_READ,MF_OPENMODE_FAIL_IF_NOT_EXIST,MF_FILEFLAGS_NONE,path.c_str(),&stream));
    ComPtr<IMFAttributes> options;
    Check(MFCreateAttributes(&options,1));
    Check(options->SetUINT32(MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING,TRUE));
    ComPtr<IMFSourceReader> reader;
    Check(MFCreateSourceReaderFromByteStream(stream.Get(),options.Get(),&reader));
    constexpr DWORD channel=MF_SOURCE_READER_FIRST_VIDEO_STREAM;
    Check(reader->SetStreamSelection(MF_SOURCE_READER_ALL_STREAMS,FALSE));
    Check(reader->SetStreamSelection(channel,TRUE));
    ComPtr<IMFMediaType> type;
    Check(MFCreateMediaType(&type));
    Check(type->SetGUID(MF_MT_MAJOR_TYPE,MFMediaType_Video));
    Check(type->SetGUID(MF_MT_SUBTYPE,MFVideoFormat_RGB32));
    Check(reader->SetCurrentMediaType(channel,nullptr,type.Get()));
    ComPtr<IMFMediaType> actual;
    Check(reader->GetCurrentMediaType(channel,&actual));
    UINT32 w=0,h=0;
    Check(MFGetAttributeSize(actual.Get(),MF_MT_FRAME_SIZE,&w,&h));
    Require(w && h && w<=8192 && h<=8192);
    const LONG pitch=static_cast<LONG>(MFGetAttributeUINT32(actual.Get(),MF_MT_DEFAULT_STRIDE,w*4));
    Require(pitch>=-65536 && pitch<=65536);
    PROPVARIANT length{};
    Check(reader->GetPresentationAttribute(MF_SOURCE_READER_MEDIASOURCE,MF_PD_DURATION,&length));
    auto ms=length.vt==VT_UI8 ? length.uhVal.QuadPart/10000 : 0;
    PropVariantClear(&length);
    Require(ms && ms<=86400000);
    const bool split=HasAudio(path);
    const auto fingerprint=Fingerprint(path);
    auto existing=Trace(path+L".brightness",fingerprint);
    // Preparation may have run since dispatch. Recheck before opening the
    // journal or touching outputs, even on a resume with the same script IDs.
    if (!audioRevision_.empty())
      VerifyAudio(existing,fingerprint,audioRevision_,FileVersion(path+L".brightness"),ms);
    auto videoFile=std::filesystem::path(path).u8string();
    auto soundFile=std::filesystem::path(split ? AudioPath(path) : path).u8string();
    std::set<std::string> ids;
    for (const auto& hook:hooks_) ids.insert(hook.id);
    const auto plan=LocalPlan(frames,sound,std::move(ids));
    // The journal verifies media identities, duration and plan again under
    // its writer lock. Replaying a hook must never truncate a stale journal.
    std::unique_ptr<void,decltype(&phub_analysis_close)> journal(
        phub_analysis_open(videoFile.c_str(),soundFile.c_str(),plan.c_str(),static_cast<int64_t>(ms),resume_),
        phub_analysis_close);
    Require(bool(journal));
    const auto count=frames ? (ms+9999)/10000 : 0;
    std::vector<double> values;
    auto image=[&](uint64_t pos,uint64_t end,Json* thumb) {
      Require(!cancelled_);
      PROPVARIANT target{};
      target.vt=VT_I8;
      target.hVal.QuadPart=static_cast<LONGLONG>(pos*10000);
      Check(reader->SetCurrentPosition(GUID_NULL,target));
      for (unsigned attempt=0;attempt<1024 && !cancelled_;++attempt) {
        ComPtr<IMFSample> frame;
        DWORD flags=0;
        LONGLONG stamp=0;
        Check(reader->ReadSample(channel,0,nullptr,&flags,&stamp,&frame));
        Require(!(flags&(MF_SOURCE_READERF_ERROR|MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED)));
        if (frame && stamp>=target.hVal.QuadPart) {
          Require(stamp<static_cast<LONGLONG>(end*10000));
          return Brightness(frame.Get(),w,h,pitch,thumb);
        }
        Require(!(flags&MF_SOURCE_READERF_ENDOFSTREAM));
      }
      throw media::Denied{"video_error"};
    };
    for (uint64_t i=0;i<count;++i) {
      Require(!cancelled_);
      auto pos=static_cast<int64_t>(ms*i/count);
      double value=0;
      char label[241]{};
      auto hit=phub_analysis_read(journal.get(),0,pos,&value,label);
      Require(hit>=0);
      if (!hit) {
        value=image(pos,ms*(i+1)/count,nullptr);
        Require(phub_analysis_write(journal.get(),0,pos,value,"")!=0);
      }
      values.push_back(value);
      progress=static_cast<int>((sound ? 30 : 99)*(i+1)/count/(hooks_.empty()?1:2));
    }
    Json trace{{"duration",ms},{"fingerprint",fingerprint},{"values",values}};
    if (sound) {
      int slot=existing.contains("eventSlot") && existing.at("eventSlot")==0 ? 1 : 0;
      Require(phub_events_begin(journal.get(),slot)!=0);
      if (split) {
        auto audio=AudioPath(path);
        web::Handle pinAudio(CreateFileW(audio.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,
                                        OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
        Require(Size(pinAudio.Get())>0);
        trace["audioCurves"]=SoundTracks(audio,ms,journal.get());
      } else trace["audioCurves"]=SoundTracks(path,ms,journal.get());
      if (trace["audioCurves"].is_null()) {
        // There is no audio stream. A requested audio track still has a
        // well-defined, all-silent result and no corresponding event log.
        const auto bins=std::clamp<uint64_t>(ms/500,1,4096);
        trace["audioCurves"]=std::vector<std::vector<double>>(3,std::vector<double>(bins,0));
      }
      else {
        Require(phub_events_seal(journal.get())!=0);
        trace["eventSlot"]=slot;
      }
    }
#ifdef PHUB_VIDEO_HOOKS
    int index=0;
    for (const auto& hook:hooks_) {
      Require(!cancelled_);
      try {
        std::unique_ptr<void,decltype(&phub_hook_close)> worker(
            phub_hook_open(reinterpret_cast<const uint8_t*>(hook.code.data()),hook.code.size(),hook.id.c_str()),
            phub_hook_close);
        Require(bool(worker));
        const auto interval=hook.meta.at("intervalMs").get<uint64_t>();
        const auto samples=std::min<uint64_t>(10000,(ms+interval-1)/interval);
        const auto output=hook.OutputSpec();
        const bool curve=output.at("kind")=="curve";
        const bool cache=curve && ReuseScores(hook);
        if (hook.meta.value("apiVersion",1)==2) Require((ms+interval-1)/interval<=10000);
        Json result{{"id",hook.id},{"producer",hook.ProducerId()},{"version",hook.meta.at("version")},
                    {"output",output},{"name",hook.meta.at("name")}};
        result[curve ? "values" : "rows"]=Json::array();
        if (curve) result["labels"]=Json::object();
        for (uint64_t i=0;i<samples;++i) {
          Require(!cancelled_);
          const auto pos=i*ms/samples;
          progress=50+static_cast<int>((100*index+100*i/samples)*49/(100*hooks_.size()));
          double cached=0;
          char text[241]{};
          auto hit=!cache ? 0 : phub_analysis_read(journal.get(),index+1,static_cast<int64_t>(pos),&cached,text);
          Require(hit>=0);
          if (hit) {
            result["values"].push_back(cached);
            if (*text) result["labels"][std::to_string(i)]=std::string(text);
            continue;
          }
          const auto end=(i+1)*ms/samples;
          Json params=WindowInput(hook.meta,notes_,pos,end,ms);
          if (hook.meta.at("frames")==true) image(pos,end,&params["frame"]);
          if (hook.meta.at("audio")==true)
            params["audio"]=AudioInput(sound ? trace : existing,static_cast<int64_t>(end));
          auto input=BoundedWindow(params);
          Require(input.size()<=windowBudget);
          uint8_t out[4096];
          auto n=phub_hook_analyze(worker.get(),reinterpret_cast<const uint8_t*>(input.data()),input.size(),out,sizeof(out));
          Require(n && n<=sizeof(out));
          auto answer=Json::parse(out,out+n);
          if (!curve) {
            const auto& annotation=answer.at("text").get_ref<const std::string&>();
            Require(annotation.size()<=1280);
            if (!annotation.empty()) result["rows"].push_back(Json::array({pos,end,annotation}));
            continue;
          }
          result["values"].push_back(answer.at("value"));
          if (answer.at("label")!="") result["labels"][std::to_string(i)]=answer.at("label");
          if (cache) Require(phub_analysis_write(journal.get(),index+1,static_cast<int64_t>(pos),
              answer.at("value").get<double>(),answer.at("label").get_ref<const std::string&>().c_str())!=0);
        }
        trace["extensions"].push_back(std::move(result));
      } catch (...) {
        Require(!cancelled_);
        trace["failedHooks"].push_back(hook.id);
      }
      ++index;
    }
#endif
    Require(!values.empty() || trace.contains("audioCurves") || trace.contains("extensions"));
    const bool publishAudio=sound && trace.contains("eventSlot");
    Require(!cancelled_ && Fingerprint(path)==fingerprint);
    MergeOutputs(trace,existing,frames,sound);
    Require(!trace.contains("extensions") || trace.at("extensions").size()<=32);
    SaveTrace(path,trace,&cancelled_,audioRevision_);
    if (publishAudio) phub_events_commit(journal.get(),true);
    journal.reset();
    if (!trace.contains("failedHooks")) DeleteFileW((path+L".analysis-partial").c_str());
  }
 public:
  std::string key;
  std::atomic<int> progress{0};
  const bool frames,sound;
  const std::vector<Hook>& Hooks() const { return hooks_; }
  Analysis(std::string id,std::wstring path,std::string root,bool picture,bool audio,std::vector<Hook> hooks,bool resume,
           std::string audioRevision,std::function<Json(const std::atomic<bool>&)> inputs)
      :root_(std::move(root)),hooks_(std::move(hooks)),resume_(resume),audioRevision_(std::move(audioRevision)),
       key(std::move(id)),frames(picture),sound(audio) {
    media::Require(!sound || audioRevision_.empty(),"invalid_plan");
    worker_=std::thread([this,path,inputs=std::move(inputs)] {
      HRESULT hr=CoInitializeEx(nullptr,COINIT_MULTITHREADED);
      try {
        Check(hr);
        notes_=inputs(cancelled_);
        media::Require(!cancelled_);
        Decode(path);
        progress=100;
      } catch (...) { progress=-1; }
      notes_.clear();
      if (SUCCEEDED(hr)) CoUninitialize();
    });
  }
  ~Analysis() {
    cancelled_=true;
    if (worker_.joinable()) worker_.join();
  }
};
}  // namespace phub::video
