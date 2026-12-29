// Optional interactive check. Use tests/fixtures/media_clock.mp4 only.
#include "player.h"
#include <commctrl.h>
#include <mfapi.h>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>

namespace {
using namespace phub::media;

void PlayFixture(const std::filesystem::path& path) {
  const auto bytes=std::filesystem::file_size(path);
  Require(bytes>0 && bytes<=1024*1024,"fixture_size");
  auto data=std::make_shared<std::string>(static_cast<size_t>(bytes),'\0');
  std::ifstream input(path,std::ios::binary);
  Require(bool(input.read(data->data(),static_cast<std::streamsize>(bytes))),"fixture_read");
  auto fetch=[data](uint64_t offset,uint32_t size)->Range {
    return {data->substr(offset,size),data->size()};
  };
  HWND window=CreateWindowW(L"STATIC",L"PHub offline playback",WS_OVERLAPPEDWINDOW|WS_VISIBLE,
                            10,10,360,240,nullptr,nullptr,GetModuleHandleW(nullptr),nullptr);
  Require(window!=nullptr,"window");
  struct Close { HWND handle; ~Close(){ if (IsWindow(handle)) DestroyWindow(handle); } } close{window};
  std::atomic<bool> loaded{false},playing{false},frame{false},ended{false},error{false};
  Player player(window,{0,0,320,192},fetch,[&](const char* event){
    if (!std::strcmp(event,"loaded")) loaded=true;
    if (!std::strcmp(event,"play")) playing=true;
    if (!std::strcmp(event,"firstframe")) frame=true;
    if (!std::strcmp(event,"ended")) ended=true;
    if (!std::strcmp(event,"error")) error=true;
  });
  const auto start=GetTickCount64();
  auto next=start;
  bool started=false;
  int64_t last=-1;
  while (!error && !ended && GetTickCount64()-start<30000) {
    MSG msg{};
    while (PeekMessageW(&msg,nullptr,0,0,PM_REMOVE)) {
      TranslateMessage(&msg);
      DispatchMessageW(&msg);
    }
    Require(IsWindow(window),"closed");
    if (loaded && !started && !error) {
      started=true;
      const auto duration=player.Duration();
      std::cout<<"duration_ms="<<duration<<std::endl;
      Require(duration>=11850 && duration<=12150,"duration");
      player.Play();
    }
    if (playing && !error && !ended && GetTickCount64()>=next) {
      const auto position=player.Position();
      std::cout<<"position_ms="<<position<<" first_frame="<<int(frame.load())<<std::endl;
      Require(position>=last,"clock_regression");
      last=position;
      next=GetTickCount64()+500;
    }
    Sleep(5);
  }
  Require(!error && started && playing && frame && ended && last>=10500,"incomplete_playback");
  std::cout<<"MFPlay window PASS: first frame, clock and natural end, elapsed_ms="
           <<GetTickCount64()-start<<std::endl;
}
}

int wmain(int argc,wchar_t** argv) {
  if (argc!=2 || FAILED(CoInitializeEx(nullptr,COINIT_APARTMENTTHREADED))) return 2;
  struct Com { ~Com(){ CoUninitialize(); } } com;
  if (FAILED(MFStartup(MF_VERSION))) return 2;
  struct Framework { ~Framework(){ MFShutdown(); } } framework;
  InitCommonControls();
  try {
    PlayFixture(argv[1]);
    return 0;
  } catch (const phub::media::Denied& error) {
    std::cerr<<"Window playback failed: "<<error.code<<std::endl;
  } catch (...) {
    std::cerr<<"Window playback failed"<<std::endl;
  }
  return 1;
}
