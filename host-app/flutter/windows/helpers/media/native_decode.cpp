// Local-only regression for the exact Media Foundation reader used by video preparation.
#define PHUB_MEDIA_DECODE_DIAGNOSTICS 1
#include "../business/video_decode.h"
#include <iostream>

namespace {
using namespace phub::video;

void CheckNv12() {
  Require(Nv12::CanFallback(MF_E_TOPO_CODEC_NOT_FOUND) && Nv12::CanFallback(MF_E_INVALIDMEDIATYPE) &&
          !Nv12::CanFallback(S_OK) && !Nv12::CanFallback(E_ACCESSDENIED) && !Nv12::CanFallback(E_OUTOFMEMORY));
  Nv12 layout;
  auto rejects=[](auto check) {
    try { check(); }
    catch (const phub::media::Denied&) { return; }
    Require(false,"unsafe_nv12");
  };
  for (LONG stride:{-6,2,5,65538}) rejects([&]{layout.Set(4,2,stride,0,0);});
  rejects([&]{layout.Set(4,3,6,0,0);});
  // Two rows padded to six bytes. The last pair shares red U/V.
  const BYTE data[]={16,235,81,81,0,0,16,235,81,81,0,0,128,128,90,240,0,0};
  layout.Set(4,2,6,MFNominalRange_16_235,MFVideoTransferMatrix_BT601);
  rejects([&]{layout.Validate(sizeof(data)-1);});
  layout.Validate(sizeof(data));
  auto red=layout.Pixel(data,3,1);
  Require(layout.Pixel(data,0,1)[0]==0 && layout.Pixel(data,1,0)[1]==255 &&
          red[2]>=250 && red[0]<=2 && red[1]<=2,"nv12_limited");
  layout.Set(4,2,6,MFNominalRange_0_255,MFVideoTransferMatrix_BT709);
  Require(layout.Pixel(data,0,1)[0]==16 && layout.Pixel(data,1,0)[1]==235 &&
          layout.Pixel(data,3,0)[1]==36,"nv12_full");
  std::cout<<"NV12 format fallback, stride, bounds and color ranges PASS"<<std::endl;
}

void Picture(PrepTrack& video,int start,bool white) {
  std::atomic<bool> cancelled{false};
  bool seen=false;
  video.Read(start,start+800,cancelled,[&](LONGLONG time,BYTE* data,DWORD) {
    if (time<int64_t(start)*10000) return false; // Decoder preroll after keyframe seeks.
    int sum=0;
    for (UINT32 y=0;y<4;++y) for (UINT32 x=0;x<4;++x) {
      auto pixel=video.Pixel(data,x,y,4,4);
      sum+=pixel[0]+pixel[1]+pixel[2];
    }
    int mean=sum/48;
    std::cout<<"video target="<<start<<" actual="<<time/10000<<" mean="<<mean<<std::endl;
    Require(time<=int64_t(start+250)*10000,"video_clock");
    Require(white ? mean>=220 : mean<=35,"video_color");
    seen=true;
    return true;
  });
  Require(seen,"missing_frame");
}

void Sound(PrepTrack& audio,int start,bool tone) {
  std::atomic<bool> cancelled{false};
  size_t decoded=0;
  auto samples=audio.Pcm(start,start+1000,cancelled,&decoded);
  // A silent window must contain real decoded samples, not just zero padding.
  double energy=0;
  for (double value:samples) energy+=value*value;
  const auto rms=std::sqrt(energy/samples.size());
  std::cout<<"audio target="<<start<<" samples="<<samples.size()<<" decoded="<<decoded<<" rms="<<rms<<std::endl;
  Require(samples.size()==16000 && decoded==16000,"pcm_length");
  Require(tone ? rms>1000 : rms<100,"audio_level");
}

template<class Read>
void ExpectCancel(Read read) {
  try { read(); }
  catch (const phub::media::Denied& reason) {
    if (std::strcmp(reason.code,"cancelled")==0) return;
    throw;
  }
  Require(false,"cancel_not_observed");
}
}  // namespace

int wmain(int argc,wchar_t** argv) {
  if (argc!=2) return 2;
  try {
    CheckNv12();
    Check(CoInitializeEx(nullptr,COINIT_MULTITHREADED));
    struct Apartment { ~Apartment(){ CoUninitialize(); } } apartment;
    Framework framework;
    std::cout<<"Opening production PrepTrack video"<<std::endl;
    PrepTrack video(argv[1],true);
    std::cout<<"duration="<<video.duration<<std::endl;
    Require(std::abs(video.duration-12000)<=150,"duration");
    Picture(video,0,false);
    Picture(video,5500,true);
    Picture(video,9800,false);
    Picture(video,4700,true);
    Picture(video,1200,false);
    std::cout<<"Opening production PrepTrack audio"<<std::endl;
    PrepTrack audio(argv[1],false);
    Sound(audio,1000,true);
    Sound(audio,5500,false);
    Sound(audio,9500,true);
    Sound(audio,4800,false);
    Sound(audio,1500,true);
    std::atomic<bool> cancelled{true};
    ExpectCancel([&]{audio.Pcm(0,1000,cancelled);});
    int frames=0;
    cancelled=false;
    ExpectCancel([&]{
      video.Read(0,3000,cancelled,[&](LONGLONG,BYTE*,DWORD){
        ++frames;
        cancelled=true;
        return true;
      });
    });
    Require(frames==1,"cancel_late_frame");
    Picture(video,5500,true);
    std::cout<<"Windows native decode PASS: video seeks, PCM tone/silence, cancellation"<<std::endl;
    return 0;
  } catch (const phub::media::Denied& error) {
    std::cerr<<"Windows native decode failed: "<<error.code<<std::endl;
  } catch (...) {
    std::cerr<<"Windows native decode failed: unexpected exception"<<std::endl;
  }
  return 1;
}
