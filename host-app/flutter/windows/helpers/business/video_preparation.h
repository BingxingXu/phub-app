#pragma once
#include "video_analysis.h"
#include "../track_pages.h"
#include "account.h"
#include "storage.h"
#include <wincodec.h>
#include <wincrypt.h>
#include <mferror.h>
#include <mutex>
#include <map>
#include <filesystem>
#include <fstream>

namespace phub::video {
using media::Require;

// Retain a read-only handle for the entire operation, including model calls.
class PrepTrack {
  web::Handle pin_;
  ComPtr<IMFSourceReader> reader_;
  DWORD channel_;
  UINT32 w_=0,h_=0;
  LONG pitch_=0;
 public:
  int duration=0;
  PrepTrack(const std::wstring& path,bool picture,bool optional=false)
      :pin_(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,
                        FILE_FLAG_OPEN_REPARSE_POINT,nullptr)),
       channel_(picture ? MF_SOURCE_READER_FIRST_VIDEO_STREAM : MF_SOURCE_READER_FIRST_AUDIO_STREAM) {
    Require(Size(pin_.Get())>0);
    ComPtr<IMFByteStream> stream;
    Check(MFCreateFile(MF_ACCESSMODE_READ,MF_OPENMODE_FAIL_IF_NOT_EXIST,MF_FILEFLAGS_NONE,path.c_str(),&stream));
    ComPtr<IMFAttributes> options;
    Check(MFCreateAttributes(&options,1));
    if (picture) Check(options->SetUINT32(MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING,TRUE));
    Check(MFCreateSourceReaderFromByteStream(stream.Get(),options.Get(),&reader_));
    Check(reader_->SetStreamSelection(MF_SOURCE_READER_ALL_STREAMS,FALSE));
    auto status=reader_->SetStreamSelection(channel_,TRUE);
    if (optional && status==MF_E_INVALIDSTREAMNUMBER) { reader_.Reset(); return; }
    Check(status);
    ComPtr<IMFMediaType> type;
    Check(MFCreateMediaType(&type));
    Check(type->SetGUID(MF_MT_MAJOR_TYPE,picture ? MFMediaType_Video : MFMediaType_Audio));
    Check(type->SetGUID(MF_MT_SUBTYPE,picture ? MFVideoFormat_RGB32 : MFAudioFormat_PCM));
    if (!picture) {
      Check(type->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE,16));
      Check(type->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS,1));
      Check(type->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND,16000));
      Check(type->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT,2));
      Check(type->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND,32000));
    }
    Check(reader_->SetCurrentMediaType(channel_,nullptr,type.Get()));
    if (!picture) return;
    ComPtr<IMFMediaType> actual;
    Check(reader_->GetCurrentMediaType(channel_,&actual));
    Check(MFGetAttributeSize(actual.Get(),MF_MT_FRAME_SIZE,&w_,&h_));
    Require(w_ && h_ && w_<=8192 && h_<=8192);
    pitch_=static_cast<LONG>(MFGetAttributeUINT32(actual.Get(),MF_MT_DEFAULT_STRIDE,w_*4));
    Require(pitch_>=-65536 && pitch_<=65536 && std::abs(pitch_)>=static_cast<LONG>(w_*4));
    PROPVARIANT length{};
    Check(reader_->GetPresentationAttribute(MF_SOURCE_READER_MEDIASOURCE,MF_PD_DURATION,&length));
    auto ms=length.vt==VT_UI8 ? length.uhVal.QuadPart/10000 : 0;
    PropVariantClear(&length);
    Require(ms>=10000 && ms<=86400000);
    duration=static_cast<int>(ms);
  }

  template<class Visit>
  void Read(int start,int end,const std::atomic<bool>& cancelled,Visit visit) {
    if (!reader_) return;
    PROPVARIANT target{};
    target.vt=VT_I8;
    target.hVal.QuadPart=int64_t(start)*10000;
    Check(reader_->SetCurrentPosition(GUID_NULL,target));
    for (int i=0;i<24000;++i) {
      Require(!cancelled);
      DWORD flags=0;
      LONGLONG time=0;
      ComPtr<IMFSample> sample;
      Check(reader_->ReadSample(channel_,0,nullptr,&flags,&time,&sample));
      Require(!(flags&(MF_SOURCE_READERF_ERROR|MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED)));
      if (sample) {
        Require(time>=-864000000000LL);
        if (time>=int64_t(end)*10000) return;
        ComPtr<IMFMediaBuffer> buffer;
        Check(sample->ConvertToContiguousBuffer(&buffer));
        BYTE* data=nullptr;
        DWORD bytes=0;
        Check(buffer->Lock(&data,nullptr,&bytes));
        struct Unlock { IMFMediaBuffer* p; ~Unlock(){ p->Unlock(); } } unlock{buffer.Get()};
        Require(data && (!w_ || uint64_t(std::abs(pitch_))*h_<=bytes));
        if (visit(time,data,bytes)) return;
      }
      if (flags&MF_SOURCE_READERF_ENDOFSTREAM) return;
    }
    Require(false);
  }

  const BYTE* Pixel(const BYTE* data,UINT32 x,UINT32 y,UINT32 cols,UINT32 rows) const {
    auto line=(2*y+1)*h_/(2*rows);
    return data+(pitch_<0 ? h_-1-line : line)*std::abs(pitch_)+(2*x+1)*w_/(2*cols)*4;
  }
  std::string Image(const BYTE* data,UINT32 width) const {
    auto height=std::clamp<UINT32>(width*h_/w_,1,1664);
    std::vector<BYTE> pixels(width*height*3);
    for (UINT32 y=0;y<height;++y)
      for (UINT32 x=0;x<width;++x)
        memcpy(&pixels[3*(y*width+x)],Pixel(data,x,y,width,height),3);
    ComPtr<IWICImagingFactory> factory;
    Check(CoCreateInstance(CLSID_WICImagingFactory,nullptr,CLSCTX_INPROC_SERVER,IID_PPV_ARGS(&factory)));
    ComPtr<IStream> memory;
    Check(CreateStreamOnHGlobal(nullptr,TRUE,&memory));
    ComPtr<IWICBitmapEncoder> jpeg;
    Check(factory->CreateEncoder(GUID_ContainerFormatJpeg,nullptr,&jpeg));
    Check(jpeg->Initialize(memory.Get(),WICBitmapEncoderNoCache));
    ComPtr<IWICBitmapFrameEncode> frame;
    Check(jpeg->CreateNewFrame(&frame,nullptr));
    Check(frame->Initialize(nullptr));
    Check(frame->SetSize(width,height));
    auto format=GUID_WICPixelFormat24bppBGR;
    Check(frame->SetPixelFormat(&format));
    Require(format==GUID_WICPixelFormat24bppBGR);
    Check(frame->WritePixels(height,width*3,static_cast<UINT>(pixels.size()),pixels.data()));
    Check(frame->Commit());
    Check(jpeg->Commit());
    STATSTG stat{};
    Check(memory->Stat(&stat,STATFLAG_NONAME));
    Require(stat.cbSize.QuadPart && stat.cbSize.QuadPart<=2*1024*1024);
    std::vector<BYTE> bytes(stat.cbSize.LowPart);
    Check(memory->Seek(LARGE_INTEGER{},STREAM_SEEK_SET,nullptr));
    ULONG n=0;
    Check(memory->Read(bytes.data(),stat.cbSize.LowPart,&n));
    Require(n==bytes.size());
    DWORD size=0;
    constexpr DWORD flags=CRYPT_STRING_BASE64|CRYPT_STRING_NOCRLF;
    Require(CryptBinaryToStringA(bytes.data(),n,flags,nullptr,&size) && size);
    std::string encoded(size,'\0');
    Require(CryptBinaryToStringA(bytes.data(),n,flags,encoded.data(),&size));
    encoded.resize(size);
    return "data:image/jpeg;base64,"+encoded;
  }
};

inline void ValidateNotes(const Json& notes) {
  for (auto name:{"narration","dialogue"}) {
    const auto& rows=notes.at(name);
    Require(rows.is_array() && rows.size()<=500000);
    int last=0;
    for (const auto& row:rows) {
      Require(row.is_array() && row.size()==3 && row[0].is_number_integer() && row[1].is_number_integer() &&
          row[0]>=last && row[1]>row[0] && row[1]<=86400000 && row[2].is_string() && !row[2].empty());
      last=row[1].get<int>();
    }
  }
  Require(!notes.at("narration").empty());
}

class Preparation {
  std::string owner_,revision_;
  std::mutex mutex_;
  std::atomic<bool> cancelled_{false};

  std::string stage_="正在准备";
  Json dialogue_;
  PrepTrack* picture_=nullptr;
  int start_=0,end_=0;
  std::vector<std::string> images_;

  void Stage(std::string value) {
    std::lock_guard<std::mutex> lock(mutex_);
    Require(!cancelled_);
    stage_=std::move(value);
  }
  local::CustomModel Endpoint() {
    auto config=local::CustomModel::Load(owner_);
    Require(!cancelled_ && !revision_.empty() && config.revision==revision_);
    return config;
  }
  static int Dialogue(void* ctx,int start,int end,const char* text) {
    auto& job=*static_cast<Preparation*>(ctx);
    try {
      if (job.cancelled_) return 0;
      if (text) job.dialogue_.push_back(Json::array({start,end,text}));
      return 1;
    } catch (...) { return 0; }
  }
  Json Shots() {
    Json cuts=Json::array({0});
    int last=0,count=0;
    BYTE prior[800]{};
    picture_->Read(start_,end_,cancelled_,[&](LONGLONG t,BYTE* data,DWORD) {
      if (t<int64_t(start_)*10000) return false;
      Require(++count<=8000);
      int diff=0;
      for (UINT32 i=0;i<800;++i) {
        auto p=picture_->Pixel(data,i%40,i/40,40,20);
        int light=(77*p[2]+150*p[1]+29*p[0])>>8;
        diff+=std::abs(light-prior[i]);
        prior[i]=static_cast<BYTE>(light);
      }
      int at=static_cast<int>(t/10000)-start_;
      if (count>1 && at-last>=300 && diff>33*800) cuts.push_back(last=at);
      return false;
    });
    Require(count>0);
    return cuts;
  }
  std::string Exchange(const Json& request) {
    Require(!cancelled_);
    if (request.at("op")=="videoFrames") {
      const auto& picks=request.at("picks");
      Require(images_.empty() && picks.is_array() && !picks.empty() && picks.size()<=18);
      std::map<int,UINT32> wanted;
      for (const auto& p:picks) {
        int at=p.at(0).get<int>(),width=p.at(1).get<int>();
        Require(at>=0 && at<end_-start_ && (width==448 || width==832));
        wanted[at]=static_cast<UINT32>(width);
      }
      Json times=Json::array();
      // A single sequential decode also handles picks near the last frame.
      int prior=-1;
      std::string tail;
      picture_->Read(start_,end_,cancelled_,[&](LONGLONG t,BYTE* data,DWORD) {
        int at=static_cast<int>(t/10000)-start_;
        if (at<0 || at<=prior) return false;
        auto next=wanted.begin();
        if (at>=next->first) {
          images_.push_back(picture_->Image(data,next->second));
          times.push_back(at);
          wanted.erase(next);
          tail.clear();
        } else if (end_-start_-at<=120) {
          tail=picture_->Image(data,next->second);
        }
        prior=at;
        return wanted.empty();
      });
      if (!tail.empty()) { times.push_back(prior); images_.push_back(std::move(tail)); }
      Require(!times.empty());
      return Json{{"times",times}}.dump();
    }
    Require(request.at("op")=="videoModel");
    auto body=request.at("body");
    const auto& labels=request.at("labels");
    Require(labels.is_array() && labels.size()==images_.size());
    if (!images_.empty()) {
      Json parts=Json::array();
      for (size_t i=0;i<images_.size();++i) {
        parts.push_back({{"type","text"},{"text",labels.at(i)}});
        parts.push_back({{"type","image_url"},{"image_url",{{"url",std::move(images_[i])}}}});
      }
      body.at("messages").push_back({{"role","user"},{"content",std::move(parts)}});
    }
    auto payload=body.dump();
    return Endpoint().Video(payload,cancelled_);
  }
  static ptrdiff_t Invoke(void* ctx,const uint8_t* p,size_t n,uint8_t* out,size_t capacity) {
    try {
      auto& job=*static_cast<Preparation*>(ctx);
      auto reply=job.Exchange(Json::parse(p,p+n));
      Require(!job.cancelled_ && reply.size()<=capacity);
      memcpy(out,reply.data(),reply.size());
      return static_cast<ptrdiff_t>(reply.size());
    } catch (...) { return -1; }
  }

  static Json Background(const std::wstring& path) {
    web::Handle file(CreateFileW((path+L".background").c_str(),GENERIC_READ,FILE_SHARE_READ,
                                nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    auto size=Size(file.Get());
    if (!size || size>4*1024*1024) return Json::object();
    std::string bytes(static_cast<size_t>(size),'\0');
    DWORD n=0;
    if (!ReadFile(file.Get(),bytes.data(),static_cast<DWORD>(size),&n,nullptr) || n!=size)
      return Json::object();
    auto info=Json::parse(bytes,nullptr,false);
    return TrackPages::Sanitize(info);
  }

  static Json Window(const Json& data,int start,int end) {
    Json out=Json::object();
    for (auto name:{"video","comments","trackStatus"})
      if (data.contains(name)) out[name]=data.at(name);
    if (out.dump().size()>16384) return Json::object();
    for (auto name:{"subtitles","danmaku"}) {
      if (!data.contains(name) || !data.at(name).is_array()) continue;
      auto& rows=out[name]=Json::array();
      size_t budget=8192;
      for (const auto& row:data.at(name)) {
        if (!row.contains("from") || !row.at("from").is_number()) continue;
        const auto ms=row.at("from").get<double>()*1000;
        if (ms<start || ms>=end) continue;
        const auto bytes=row.dump().size()+1;
        if (bytes>budget) break;
        budget-=bytes;
        rows.push_back(row);
      }
    }
    return out;
  }

  void Run(const std::wstring& path,const std::string& root) {
    Check(CoInitializeEx(nullptr,COINIT_MULTITHREADED));
    struct Apartment { ~Apartment(){ CoUninitialize(); } } apartment;
    Framework framework;
    PrepTrack picture(path,true);
    picture_=&picture;
    bool split=HasAudio(path);
    PrepTrack audio(split ? AudioPath(path) : path,false,!split);
    const auto dir=std::filesystem::u8path(root);
    Require(dir.filename().wstring().find(L"phub-asr-")==0 && std::filesystem::is_directory(dir));
    const auto background=Background(path);
    local::RigSearch search;
    int count=(picture.duration+89999)/90000;
    Json notes{{"narration",Json::array()},{"dialogue",Json::array()}};
    std::string previous;
    int64_t tokens=0;
    bool metered=true;
    auto began=GetTickCount64();
    for (int i=0;i<count;++i) {
      start_=static_cast<int>(int64_t(picture.duration)*i/count);
      end_=static_cast<int>(int64_t(picture.duration)*(i+1)/count);
      auto part=std::to_string(i+1)+"/"+std::to_string(count);
      Stage("识别对白 "+part);
      std::vector<int16_t> pcm((end_-start_)*16);
      audio.Read(start_,end_,cancelled_,[&](LONGLONG t,BYTE* data,DWORD bytes) {
        Require(bytes%2==0 && bytes<=4*1024*1024);
        auto offset=t/625-int64_t(start_)*16;
        auto first=std::max<int64_t>(0,offset);
        auto limit=std::min<int64_t>(static_cast<int64_t>(pcm.size()),offset+bytes/2);
        if (first<limit) memcpy(pcm.data()+first,data+2*(first-offset),2*(limit-first));
        return false;
      });
      dialogue_=Json::array();
      const auto tmp=dir/L"input.tmp", result=dir/L"result.json";
      {
        std::ofstream out(tmp,std::ios::binary);
        out.write(reinterpret_cast<const char*>(pcm.data()),static_cast<std::streamsize>(pcm.size()*2));
        out.close();
        Require(bool(out));
      }
      std::filesystem::rename(tmp,dir/L"input.pcm");
      const auto deadline=GetTickCount64()+240000;
      while (!std::filesystem::exists(result)) {
        Require(!cancelled_ && GetTickCount64()<deadline && std::filesystem::is_directory(dir));
        Sleep(100);
      }
      {
        std::ifstream in(result,std::ios::binary);
        in>>dialogue_;
        Require(dialogue_.is_array());
      }
      Require(std::filesystem::remove(result));
      Stage("分析画面并生成解说 "+part);
      images_.clear();
      std::string web;
      if (background.contains("video") && background.at("video").contains("title") &&
          background.at("video").at("title").is_string())
        web=search.Lookup(owner_,"video",background.at("video").at("title").get<std::string>(),cancelled_);
      Require(!cancelled_);
      auto input=Json{{"webContext",web},{"mode","videoPreparation"},{"duration",end_-start_},{"dialogue",dialogue_},
                      {"meta",Window(background,start_,end_)},{"offsetMs",start_},{"shots",Shots()},{"previous",previous}}.dump();
      std::vector<uint8_t> result(512*1024);
      auto n=phub_video_chunk(reinterpret_cast<const uint8_t*>(input.data()),input.size(),this,Invoke,
                              result.data(),result.size());
      Require(n>0 && static_cast<size_t>(n)<=result.size() && !cancelled_);
      auto page=Json::parse(result.begin(),result.begin()+n);
      ValidateNotes(page);
      previous=page.at("summary").get<std::string>();
      for (auto name:{"narration","dialogue"}) {
        for (const auto& row:page.at(name)) {
          Require(row[1]<=end_-start_);
          notes[name].push_back(Json::array({row[0].get<int>()+start_,row[1].get<int>()+start_,row[2]}));
        }
      }
      Require(page.at("usage").is_array() && page.at("usage").size()==2);
      for (const auto& usage:page.at("usage")) {
        auto& value=usage.at("tokens");
        if (!value.is_number_unsigned() || value>INT_MAX) metered=false;
        else tokens+=value.get<int64_t>();
      }
    }
    if (background.contains("video") && background.at("video").contains("title")) {
      const auto& title=background.at("video").at("title");
      if (title.is_string()) notes["title"]=title;
    }
    notes["seconds"]=(GetTickCount64()-began)/1000;
    if (metered) notes["tokens"]=tokens;
    ValidateNotes(notes);
    auto data=notes.dump();
    std::lock_guard<std::mutex> lock(mutex_);
    Endpoint();
    local::VideoNotes(owner_,key,&data);
    stage_.clear();
    active=false;
  }
 public:
  const std::string key;
  std::atomic<bool> active{true};
  Preparation(std::string owner,std::string revision,std::string id)
      :owner_(std::move(owner)),revision_(std::move(revision)),key(std::move(id)) {}
  static void Start(const std::shared_ptr<Preparation>& job,const std::wstring& path,const std::string& root) {
    std::thread([job,path,root] {
      try { job->Run(path,root); }
      catch (...) {
        std::lock_guard<std::mutex> lock(job->mutex_);
        job->stage_=job->cancelled_ ? "备课已停止" : "视频备课失败";
        job->active=false;
      }
    }).detach();
  }
  void Cancel() {
    std::lock_guard<std::mutex> lock(mutex_);
    cancelled_=true;

  }
  std::string Status(bool running) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (running && stage_.empty()) return "正在保存";
    return running && cancelled_ ? "正在停止" : stage_;
  }
};
}  // namespace phub::video
