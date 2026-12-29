#pragma once
#include "../video_library.h"
#include "../media/policy.h"
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <wrl/client.h>
#include <wincodec.h>
#include <wincrypt.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>

namespace phub::video {
using media::Require;
using Microsoft::WRL::ComPtr;
inline void Check(HRESULT result) {
#ifdef PHUB_MEDIA_DECODE_DIAGNOSTICS
  if (FAILED(result)) std::fprintf(stderr,"Media Foundation HRESULT 0x%08lx\n",static_cast<unsigned long>(result));
#endif
  media::Require(SUCCEEDED(result),"video_error");
}

struct Framework {
  Framework() { Check(MFStartup(MF_VERSION)); }
  ~Framework() { MFShutdown(); }
};

// An AAC decoder can update stream metadata when it outputs the first
// packet. Only continue if the new output is still the exact PCM layout.
inline void CheckPcm(IMFSourceReader* reader,DWORD channel) {
  ComPtr<IMFMediaType> actual;
  Check(reader->GetCurrentMediaType(channel,&actual));
  GUID format{};
  Check(actual->GetGUID(MF_MT_SUBTYPE,&format));
  const auto bits=MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_BITS_PER_SAMPLE,0);
  const auto channels=MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_NUM_CHANNELS,0);
  const auto rate=MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_SAMPLES_PER_SECOND,0);
  const auto alignment=MFGetAttributeUINT32(actual.Get(),MF_MT_AUDIO_BLOCK_ALIGNMENT,0);
#ifdef PHUB_MEDIA_DECODE_DIAGNOSTICS
  std::fprintf(stderr,"audio pcm=%d bits=%u channels=%u rate=%u alignment=%u\n",
               int(format==MFAudioFormat_PCM),bits,channels,rate,alignment);
#endif
  Require(format==MFAudioFormat_PCM && bits==16 && channels==1 && rate==16000 && alignment==2,"pcm_format");
}

inline void CheckPcmSample(IMFSourceReader* reader,DWORD channel,DWORD flags) {
  Require(!(flags&MF_SOURCE_READERF_ERROR),"pcm_reader");
  if (flags&MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED) CheckPcm(reader,channel);
}

// A decoder may expose NV12 without a Media Foundation RGB converter.
// Sample the requested pixels only, including the shared 2x2 chroma cells.
struct Nv12 {
  UINT32 stride=0,height=0;
  bool full=false,hd=false;

  static bool CanFallback(HRESULT status) {
    return status==MF_E_INVALIDMEDIATYPE || status==MF_E_UNSUPPORTED_FORMAT || status==MF_E_TOPO_CODEC_NOT_FOUND;
  }
  void Set(UINT32 w,UINT32 h,LONG pitch,UINT32 range,UINT32 matrix) {
    Require(w && h && !(w%2) && !(h%2) && w<=8192 && h<=8192);
    Require(pitch>=static_cast<LONG>(w) && pitch<=65536 && !(pitch%2));
    Require(range==MFNominalRange_Unknown || range==MFNominalRange_16_235 || range==MFNominalRange_0_255);
    stride=static_cast<UINT32>(pitch);
    height=h;
    full=range==MFNominalRange_0_255;
    hd=matrix==MFVideoTransferMatrix_BT709 || (matrix==MFVideoTransferMatrix_Unknown && h>576);
  }
  void Validate(DWORD bytes) const {
    Require(uint64_t(stride)*(height+height/2)<=bytes,"short_nv12");
  }
  std::array<BYTE,3> Pixel(const BYTE* data,UINT32 x,UINT32 y) const {
    const auto uv=data+(height+y/2)*stride+(x&~1u);
    const int luma=data[y*stride+x],u=uv[0]-128,v=uv[1]-128;
    const int base=full ? luma*256 : (luma-16)*298;
    const auto clip=[&](int chroma){return static_cast<BYTE>(std::clamp((base+chroma+128)>>8,0,255));};
    if (full) return {clip((hd ? 475 : 454)*u),clip(hd ? -48*u-120*v : -88*u-183*v),clip((hd ? 403 : 359)*v)};
    return {clip((hd ? 541 : 516)*u),clip(hd ? -55*u-136*v : -100*u-208*v),clip((hd ? 459 : 409)*v)};
  }
};

// Retain a read-only handle for the entire operation, including model calls.
class PrepTrack {
  web::Handle pin_;
  ComPtr<IMFSourceReader> reader_;
  DWORD channel_;
  UINT32 w_=0,h_=0;
  LONG pitch_=0;
  Nv12 nv12_;
 public:
  int duration=0;
  PrepTrack(const std::wstring& path,bool picture,bool optional=false)
      :pin_(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,
                        FILE_FLAG_OPEN_REPARSE_POINT,nullptr)),
       channel_(picture ? MF_SOURCE_READER_FIRST_VIDEO_STREAM : MF_SOURCE_READER_FIRST_AUDIO_STREAM) {
    Require(Size(pin_.Get())>0,"invalid_media_file");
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
    status=reader_->SetCurrentMediaType(channel_,nullptr,type.Get());
    if (picture && Nv12::CanFallback(status)) {
      Check(type->SetGUID(MF_MT_SUBTYPE,MFVideoFormat_NV12));
      status=reader_->SetCurrentMediaType(channel_,nullptr,type.Get());
    }
    Check(status);
    if (!picture) {
      CheckPcm(reader_.Get(),channel_);
      return;
    }
    ComPtr<IMFMediaType> actual;
    Check(reader_->GetCurrentMediaType(channel_,&actual));
    GUID format{};
    Check(actual->GetGUID(MF_MT_SUBTYPE,&format));
    Check(MFGetAttributeSize(actual.Get(),MF_MT_FRAME_SIZE,&w_,&h_));
    Require(w_ && h_ && w_<=8192 && h_<=8192);
    if (format==MFVideoFormat_NV12) {
      nv12_.Set(w_,h_,static_cast<LONG>(MFGetAttributeUINT32(actual.Get(),MF_MT_DEFAULT_STRIDE,w_)),
                MFGetAttributeUINT32(actual.Get(),MF_MT_VIDEO_NOMINAL_RANGE,MFNominalRange_Unknown),
                MFGetAttributeUINT32(actual.Get(),MF_MT_YUV_MATRIX,MFVideoTransferMatrix_Unknown));
    } else {
      Require(format==MFVideoFormat_RGB32);
      pitch_=static_cast<LONG>(MFGetAttributeUINT32(actual.Get(),MF_MT_DEFAULT_STRIDE,w_*4));
      Require(pitch_>=-65536 && pitch_<=65536 && std::abs(pitch_)>=static_cast<LONG>(w_*4));
    }
#ifdef PHUB_MEDIA_DECODE_DIAGNOSTICS
    std::fprintf(stderr,"format=%s size=%ux%u stride=%ld\n",nv12_.stride ? "NV12" : "RGB32",w_,h_,
                 nv12_.stride ? static_cast<LONG>(nv12_.stride) : pitch_);
#endif
    PROPVARIANT length{};
    Check(reader_->GetPresentationAttribute(MF_SOURCE_READER_MEDIASOURCE,MF_PD_DURATION,&length));
    auto ms=length.vt==VT_UI8 ? length.uhVal.QuadPart/10000 : 0;
    PropVariantClear(&length);
    Require(ms>=10000 && ms<=86400000);
    duration=static_cast<int>(ms);
  }

  template<class Visit>
  void Read(int start,int end,const std::atomic<bool>& cancelled,Visit visit) {
    Require(!cancelled,"cancelled");
    Require(start>=0 && start<end && end<=86400000);
    if (!reader_) return;
    PROPVARIANT target{};
    target.vt=VT_I8;
    target.hVal.QuadPart=int64_t(start)*10000;
    Check(reader_->SetCurrentPosition(GUID_NULL,target));
    for (int i=0;i<24000;++i) {
      Require(!cancelled,"cancelled");
      DWORD flags=0;
      LONGLONG time=0;
      ComPtr<IMFSample> sample;
      Check(reader_->ReadSample(channel_,0,nullptr,&flags,&time,&sample));
      Require(!cancelled,"cancelled");
#ifdef PHUB_MEDIA_DECODE_DIAGNOSTICS
      if (flags) std::fprintf(stderr,"stream flags=0x%lx time=%lld\n",flags,time);
#endif
      if (w_) Require(!(flags&(MF_SOURCE_READERF_ERROR|MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED)),"video_format");
      else CheckPcmSample(reader_.Get(),channel_,flags);
      if (sample) {
        Require(time>=-864000000000LL,"sample_time");
        if (time>=int64_t(end)*10000) return;
        ComPtr<IMFMediaBuffer> buffer;
        Check(sample->ConvertToContiguousBuffer(&buffer));
        BYTE* data=nullptr;
        DWORD bytes=0;
        Check(buffer->Lock(&data,nullptr,&bytes));
        struct Unlock { IMFMediaBuffer* p; ~Unlock(){ p->Unlock(); } } unlock{buffer.Get()};
        Require(data!=nullptr,"sample_buffer");
        if (nv12_.stride) nv12_.Validate(bytes);
        else if (w_) Require(uint64_t(std::abs(pitch_))*h_<=bytes,"short_rgb32");
        Require(!cancelled,"cancelled");
        const bool done=visit(time,data,bytes);
        Require(!cancelled,"cancelled");
        if (done) return;
      }
      if (flags&MF_SOURCE_READERF_ENDOFSTREAM) return;
    }
    Require(false,"sample_limit");
  }

  std::vector<int16_t> Pcm(int start,int end,const std::atomic<bool>& cancelled,size_t* decoded=nullptr) {
    Require(!cancelled,"cancelled");
    Require(!w_ && start>=0 && start<end && end<=86400000 && end-start<=90000,"pcm_window");
    std::vector<int16_t> pcm((end-start)*16);
    size_t copied=0;
    // AAC decoders can discard the first access unit after seeking. Decode a
    // short preroll and clip against the original window on the 16 kHz clock.
    Read(std::max(0,start-250),end,cancelled,[&](LONGLONG t,BYTE* data,DWORD bytes) {
      Require(bytes%2==0 && bytes<=4*1024*1024,"pcm_buffer");
      auto offset=t/625-int64_t(start)*16;
      auto first=std::max<int64_t>(0,offset);
      auto limit=std::min<int64_t>(static_cast<int64_t>(pcm.size()),offset+bytes/2);
      if (first<limit) {
        const auto count=static_cast<size_t>(limit-first);
        memcpy(pcm.data()+first,data+2*(first-offset),2*count);
        copied+=count;
      }
      return false;
    });
    Require(!cancelled,"cancelled");
    if (decoded) *decoded=copied;
    return pcm;
  }

  std::array<BYTE,3> Pixel(const BYTE* data,UINT32 x,UINT32 y,UINT32 cols,UINT32 rows) const {
    auto line=(2*y+1)*h_/(2*rows),col=(2*x+1)*w_/(2*cols);
    if (nv12_.stride) return nv12_.Pixel(data,col,line);
    const auto p=data+(pitch_<0 ? h_-1-line : line)*std::abs(pitch_)+col*4;
    return {p[0],p[1],p[2]};
  }
  std::string Image(const BYTE* data,UINT32 width) const {
    auto height=std::clamp<UINT32>(width*h_/w_,1,1664);
    std::vector<BYTE> pixels(width*height*3);
    for (UINT32 y=0;y<height;++y)
      for (UINT32 x=0;x<width;++x)
        memcpy(&pixels[3*(y*width+x)],Pixel(data,x,y,width,height).data(),3);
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

}  // namespace phub::video
