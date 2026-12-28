#include <windows.h>

#include <dwmapi.h>
#include <shobjidl.h>
#include <shellapi.h>

#include <atomic>
#include <cstring>
#include <filesystem>
#include <memory>
#include <string>
#include <vector>

#include "lynx_env.h"
#include "lynx_view.h"
#ifdef USE_WEAK_SUFFIX_NAPI
#include "third_party/weak-node-api/headers/weak_napi_defines.h"
#endif

using namespace lynx::pub;
namespace {
std::unique_ptr<LynxView> view;
constexpr wchar_t kClass[] = L"PHubLocal";
LRESULT CALLBACK WindowProc(HWND hwnd, UINT msg, WPARAM w, LPARAM l) {
  if (msg == WM_SIZE && view && w != SIZE_MINIMIZED)
    view->SetFrame(0,0,float(LOWORD(l)),float(HIWORD(l)));
  if (msg == WM_DESTROY) { PostQuitMessage(0); return 0; }
  return DefWindowProcW(hwnd,msg,w,l);
}

int Run(HINSTANCE instance) {
  wchar_t token[32]{};
  DWORD count=GetEnvironmentVariableW(L"PHUB_SERVICE",token,32);
  if (!count || count>=32) return 2;
  SetEnvironmentVariableW(L"PHUB_SERVICE",nullptr);
  wchar_t* end=nullptr;
  auto handle=reinterpret_cast<HANDLE>(_wcstoui64(token,&end,10));
  if (!handle || !end || *end) return 2;
  auto frame=static_cast<const uint8_t*>(MapViewOfFile(handle,FILE_MAP_READ,0,0,0));
  CloseHandle(handle);
  if (!frame) return 2;
  uint32_t payloadSize=0;

  MEMORY_BASIC_INFORMATION info{};
  if (!VirtualQuery(frame,&info,sizeof(info)) || info.RegionSize < 4) return 2;
  std::memcpy(&payloadSize,frame,sizeof(payloadSize));
  if (payloadSize < 12 || payloadSize > (128u<<20) || payloadSize > info.RegionSize-4) return 2;
  std::vector<uint8_t> bytes(frame+4,frame+4+payloadSize);
  UnmapViewOfFile(frame);
  wchar_t exe[32768]{};
  DWORD length = GetModuleFileNameW(nullptr, exe, 32768);
  if (!length || length == 32768) return 2;
  auto icu = std::filesystem::path(exe).parent_path() / L"lynx-data" / L"icudtl.dat";
  if (!std::filesystem::is_regular_file(icu)) return 2;
  auto& env = LynxEnv::GetInstance();
  env.SetICUDataPath(icu.u8string().c_str());
  env.SetDevtoolEnabled(false);
  env.SetLogboxEnabled(false);
  WNDCLASSW wc{};
  wc.hInstance = instance;
  wc.lpfnWndProc = WindowProc;
  wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
  wc.lpszClassName = kClass;
  if (!RegisterClassW(&wc)) return 2;
  HWND hwnd = CreateWindowExW(WS_EX_APPWINDOW, kClass,
      L"PHub", WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
      CW_USEDEFAULT, CW_USEDEFAULT, 460, 780, nullptr, nullptr, instance, nullptr);
  if (!hwnd) return 2;

  RECT rect{};
  if (!GetClientRect(hwnd,&rect)) return 2;
  LynxView::Builder builder;
  view = builder.SetParent(hwnd)
      .SetScreenSize(float(rect.right), float(rect.bottom), GetDpiForWindow(hwnd) / 96.f)
      .SetFrame(0, 0, float(rect.right), float(rect.bottom))
      .SetEnableJSRuntime(true)
      .Build();
  if (!view) return 2;

  auto meta = std::make_shared<LynxLoadMeta>();
  meta->SetUrl("phub-local://app/main.lynx.bundle");
  meta->SetBinaryData(std::move(bytes));
  view->LoadTemplate(meta);
  ShowWindow(hwnd, SW_SHOW);
  MSG msg{};
  while (GetMessageW(&msg,nullptr,0,0)>0) {
    TranslateMessage(&msg);
    DispatchMessageW(&msg);
  }
  return 0;
}
}
int WINAPI wWinMain(HINSTANCE instance,HINSTANCE,PWSTR,int) {
  if (FAILED(CoInitializeEx(nullptr,COINIT_APARTMENTTHREADED))) return 2;
  int code = Run(instance);
  view.reset();
  CoUninitialize();
  return code;
}
