#pragma once
#include "../helpers/pet_menu.h"
#include <wincodec.h>
#include <wrl/client.h>
#include <algorithm>
#include <string>
#include <vector>

namespace phub::pet {
// The host owns one layered, nonactivating window. Transparent pixels pass clicks
// to underlying windows, including windows belonging to unrelated processes.
class DesktopPet {
  HWND window_ = nullptr;
  std::vector<BYTE> pixels_;
  HDC dc_ = nullptr;
  HBITMAP bitmap_ = nullptr;
  HGDIOBJ original_ = nullptr;
  unsigned cycle_ = 0;
  static constexpr wchar_t kClass[] = L"PHub.DesktopPet";
  static constexpr wchar_t kKey[] = L"Software\\PHub\\DesktopPet";
  static constexpr int kWidth = 224, kHeight = 448;
  static constexpr int kStride = kWidth * 8 * 4;
  static DWORD Read(const wchar_t* name, DWORD fallback) {
    DWORD value = 0, bytes = sizeof(value);
    return RegGetValueW(HKEY_CURRENT_USER,kKey,name,RRF_RT_REG_DWORD,nullptr,&value,&bytes)
      == ERROR_SUCCESS ? value : fallback;
  }
  static void Save(const wchar_t* name, DWORD value) {
    RegSetKeyValueW(HKEY_CURRENT_USER,kKey,name,REG_DWORD,&value,sizeof(value));
  }
  bool Load() {
    wchar_t path[32768]{};
    DWORD n = GetModuleFileNameW(nullptr,path,32768);
    if (!n || n >= 32768) return false;
    std::wstring file(path,n);
    file.resize(file.find_last_of(L"\\/")+1);
    file += L"data\\desktop-pet.png";
    using Microsoft::WRL::ComPtr;
    ComPtr<IWICImagingFactory> factory;
    ComPtr<IWICBitmapDecoder> decoder;
    ComPtr<IWICBitmapFrameDecode> frame;
    ComPtr<IWICFormatConverter> converter;
    UINT width = 0, height = 0;
    if (FAILED(CoCreateInstance(CLSID_WICImagingFactory,nullptr,CLSCTX_INPROC_SERVER,IID_PPV_ARGS(&factory))) ||
        FAILED(factory->CreateDecoderFromFilename(file.c_str(),nullptr,GENERIC_READ,WICDecodeMetadataCacheOnLoad,&decoder)) ||
        FAILED(decoder->GetFrame(0,&frame)) || FAILED(frame->GetSize(&width,&height)) ||
        width != kWidth*8 || height != kHeight*4 || FAILED(factory->CreateFormatConverter(&converter)) ||
        FAILED(converter->Initialize(frame.Get(),GUID_WICPixelFormat32bppPBGRA,WICBitmapDitherTypeNone,
                                   nullptr,0,WICBitmapPaletteTypeCustom))) return false;
    pixels_.resize(kStride * height);
    if (FAILED(converter->CopyPixels(nullptr,kStride,static_cast<UINT>(pixels_.size()),pixels_.data()))) return false;
    BITMAPINFO info{};
    info.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    info.bmiHeader.biWidth = static_cast<LONG>(width);
    info.bmiHeader.biHeight = -static_cast<LONG>(height);
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    void* bits = nullptr;
    dc_ = CreateCompatibleDC(nullptr);
    bitmap_ = CreateDIBSection(dc_,&info,DIB_RGB_COLORS,&bits,nullptr,0);
    if (!dc_ || !bitmap_ || !bits) return false;
    memcpy(bits,pixels_.data(),pixels_.size());
    std::vector<BYTE>().swap(pixels_);
    original_ = SelectObject(dc_,bitmap_);
    return original_ != nullptr;
  }
  void Draw() {
    const int i = static_cast<int>((std::min)(cycle_,62u-cycle_));
    POINT source{i%8*kWidth,i/8*kHeight};
    SIZE size{kWidth,kHeight};
    BLENDFUNCTION blend{AC_SRC_OVER,0,255,AC_SRC_ALPHA};
    UpdateLayeredWindow(window_,nullptr,nullptr,&size,dc_,&source,0,&blend,ULW_ALPHA);
    cycle_ = (cycle_+1)%62;
  }
  void Position(bool reset) {
    POINT pos{static_cast<LONG>(Read(L"X",0)),static_cast<LONG>(Read(L"Y",0))};
    MONITORINFO info{};
    info.cbSize = sizeof(info);
    const auto monitor = reset ? MonitorFromWindow(nullptr,MONITOR_DEFAULTTOPRIMARY)
                               : MonitorFromPoint(pos,MONITOR_DEFAULTTOPRIMARY);
    if (!GetMonitorInfoW(monitor,&info)) return;
    const auto& area = info.rcWork;
    if (reset || !Read(L"Position",0) || !PtInRect(&area,pos)) {
      pos = {area.right-kWidth-24,area.bottom-kHeight-24};
    }
    pos.x = (std::max)(area.left,(std::min)(area.right-kWidth,pos.x));
    pos.y = (std::max)(area.top,(std::min)(area.bottom-kHeight,pos.y));
    SetWindowPos(window_,HWND_TOPMOST,pos.x,pos.y,kWidth,kHeight,SWP_NOACTIVATE);
    Remember();
  }
  void Remember() {
    RECT rect{};
    if (GetWindowRect(window_,&rect)) {
      Save(L"X",static_cast<DWORD>(rect.left));
      Save(L"Y",static_cast<DWORD>(rect.top));
      Save(L"Position",1);
    }
  }
  static LRESULT CALLBACK Proc(HWND hwnd, UINT message, WPARAM w, LPARAM l) {
    if (message == WM_NCCREATE) {
      const auto create = reinterpret_cast<CREATESTRUCTW*>(l);
      SetWindowLongPtrW(hwnd,GWLP_USERDATA,reinterpret_cast<LONG_PTR>(create->lpCreateParams));
    }
    auto* self = reinterpret_cast<DesktopPet*>(GetWindowLongPtrW(hwnd,GWLP_USERDATA));
    if (self && self->window_ == hwnd) {
      switch (message) {
        case WM_TIMER: self->Draw(); return 0;
        case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
        case WM_NCHITTEST: return HTCAPTION;
        case WM_EXITSIZEMOVE: self->Remember(); self->Position(false); return 0;
        case WM_DISPLAYCHANGE: self->Position(false); return 0;
        case WM_CLOSE: self->Command(kHide); return 0;
        case WM_NCRBUTTONUP: {
          POINT pt{};
          GetCursorPos(&pt);
          HMENU menu = Options();
          const UINT code = TrackPopupMenu(menu,TPM_RETURNCMD|TPM_RIGHTBUTTON,pt.x,pt.y,0,hwnd,nullptr);
          DestroyMenu(menu);
          if (IsCommand(code)) self->Command(code);
          return 0;
        }
      }
    }
    return DefWindowProcW(hwnd,message,w,l);
  }
  void Release() {
    if (window_) { KillTimer(window_,1); DestroyWindow(window_); window_ = nullptr; }
    if (original_) SelectObject(dc_,original_);
    if (bitmap_) DeleteObject(bitmap_);
    if (dc_) DeleteDC(dc_);
    original_ = nullptr;
    bitmap_ = nullptr;
    dc_ = nullptr;
    std::vector<BYTE>().swap(pixels_);
  }
 public:
  DesktopPet() = default;
  DesktopPet(const DesktopPet&) = delete;
  DesktopPet& operator=(const DesktopPet&) = delete;
  ~DesktopPet() { Release(); }
  void Restore() { if (Read(L"Enabled",0)) Command(kShow); }
  void Command(UINT id) {
    if (id == kHide) { Save(L"Enabled",0); Release(); return; }
    if (!window_) {
      if (!Load()) { Release(); return; }
      WNDCLASSW type{};
      type.hInstance = GetModuleHandleW(nullptr);
      type.lpfnWndProc = Proc;
      type.lpszClassName = kClass;
      type.hCursor = LoadCursorW(nullptr,IDC_HAND);
      RegisterClassW(&type);
      window_ = CreateWindowExW(WS_EX_LAYERED|WS_EX_TOOLWINDOW|WS_EX_NOACTIVATE|WS_EX_TOPMOST,
        kClass,L"PHub",WS_POPUP,0,0,kWidth,kHeight,nullptr,nullptr,type.hInstance,this);
      if (!window_) { Release(); return; }
      Draw();
      BOOL animate = TRUE;
      SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION,0,&animate,0);
      if (animate) SetTimer(window_,1,100,nullptr);
    }
    Position(id == kReset);
    ShowWindow(window_,SW_SHOWNOACTIVATE);
    Save(L"Enabled",1);
  }
};
}  // namespace phub::pet
