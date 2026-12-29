#pragma once
#include "danmaku.h"
#include <d3d9.h>
#include <evr9.h>
#include <wrl/client.h>

namespace phub::media {
// The same EVR mixer serves windowed and fullscreen video. Only a small
// text strip is updated. No decoded frame is copied out of the renderer.
class DanmakuMixer {
  Microsoft::WRL::ComPtr<IMFVideoMixerBitmap> mixer_;
  HDC dc_=nullptr;
  HBITMAP strip_=nullptr;
  HFONT font_=nullptr;
  bool shown_=false;
  using D=Danmaku;
  static int Text(const std::string& s,wchar_t (&buffer)[101]) {
    return MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,s.data(),static_cast<int>(s.size()),buffer,100);
  }
  int Measure(const std::string& s) const {
    wchar_t line[101]{};
    SIZE size{};
    int n=Text(s,line);
    return n && GetTextExtentPoint32W(dc_,line,n,&size) ? size.cx+4 : 0;
  }
 public:
  Danmaku clock;
  ~DanmakuMixer() {
    Clear();
    if (dc_) DeleteDC(dc_);
    if (strip_) DeleteObject(strip_);
    if (font_) DeleteObject(font_);
  }
  void Clear() {
    if (shown_) mixer_->ClearAlphaBitmap();
    shown_=false;
  }
  bool Prepare(IMFActivate* renderer) {
    if (dc_) return strip_ && font_;
    Microsoft::WRL::ComPtr<IMFMediaSink> sink;
    if (FAILED(renderer->ActivateObject(IID_PPV_ARGS(&sink))) ||
        FAILED(MFGetService(sink.Get(),MR_VIDEO_MIXER_SERVICE,IID_PPV_ARGS(&mixer_)))) return false;
    dc_=CreateCompatibleDC(nullptr);
    if (!dc_) return false;
    BITMAPINFO info{};
    auto& h=info.bmiHeader;
    h.biSize=sizeof(h);
    h.biWidth=D::width;
    h.biHeight=-D::height;
    h.biPlanes=1;
    h.biBitCount=32;
    void* pixels=nullptr;
    strip_=CreateDIBSection(dc_,&info,DIB_RGB_COLORS,&pixels,nullptr,0);
    font_=CreateFontW(-24,0,0,0,FW_SEMIBOLD,FALSE,FALSE,FALSE,DEFAULT_CHARSET,OUT_DEFAULT_PRECIS,
                      CLIP_DEFAULT_PRECIS,NONANTIALIASED_QUALITY,DEFAULT_PITCH,L"Microsoft YaHei UI");
    if (!font_ || !strip_) return false;
    SelectObject(dc_,strip_);
    SelectObject(dc_,font_);
    SetBkMode(dc_,TRANSPARENT);
    return true;
  }
  bool Draw(int64_t ms) {
    if (!clock.Frame(ms,[this](const auto& text){return Measure(text);})) return true;
    if (clock.Lines().empty()) { Clear(); return true; }
    PatBlt(dc_,0,0,D::width,D::height,BLACKNESS);
    for (const auto& line:clock.Lines()) {
      wchar_t buffer[101]{};
      auto n=Text(line.cue.second,buffer);
      const int x=line.x,y=line.lane*(D::height/D::lanes);
      SetTextColor(dc_,RGB(22,22,22));
      for (int dx:{-1,1}) for (int dy:{-1,1}) TextOutW(dc_,x+dx,y+dy+1,buffer,n);
      SetTextColor(dc_,RGB(255,255,255));
      TextOutW(dc_,x,y+1,buffer,n);
    }
    GdiFlush();
    MFVideoAlphaBitmap frame{};
    frame.GetBitmapFromDC=TRUE;
    frame.bitmap.hdc=dc_;
    frame.params.dwFlags=MFVideoAlphaBitmap_SrcColorKey|MFVideoAlphaBitmap_DestRect|
                         MFVideoAlphaBitmap_SrcRect|MFVideoAlphaBitmap_Alpha;
    frame.params.clrSrcKey=RGB(0,0,0);
    frame.params.fAlpha=0.96f;
    frame.params.rcSrc={0,0,D::width,D::height};
    frame.params.nrcDest={0,0.03f,1,0.30778f};
    if (FAILED(mixer_->SetAlphaBitmap(&frame))) { Clear(); return false; }
    shown_=true;
    return true;
  }
};
}  // namespace phub::media
