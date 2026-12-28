#include "../helpers/lynx_approval_win.h"
#include <cassert>
#include <fstream>
#include <iterator>
#include <iostream>

using namespace phub::approval;

static void runChild(const std::string& file,bool accepted) {
  HANDLE mapping=nullptr;
  assert(CreateUpdate(file,mapping));
  assert(!MapViewOfFile(mapping,FILE_MAP_WRITE,0,0,FrameSize));
  const auto token=std::to_wstring(reinterpret_cast<uintptr_t>(mapping));
  assert(SetEnvironmentVariableW(L"PHUB_UPDATE",token.c_str()));
  wchar_t exe[MAX_PATH]{};
  const auto length=GetModuleFileNameW(nullptr,exe,MAX_PATH);
  assert(length && length<MAX_PATH);
  std::wstring args=accepted ? L"check accept" : L"check reject";
  STARTUPINFOW info{};
  info.cb=sizeof(info);
  PROCESS_INFORMATION child{};
  assert(CreateProcessW(exe,args.data(),nullptr,nullptr,TRUE,0,nullptr,nullptr,&info,&child));
  CloseHandle(mapping);
  CloseHandle(child.hThread);
  assert(SetEnvironmentVariableW(L"PHUB_UPDATE",nullptr));
  assert(WaitForSingleObject(child.hProcess,15000)==WAIT_OBJECT_0);
  DWORD result=1;
  assert(GetExitCodeProcess(child.hProcess,&result) && result==0);
  CloseHandle(child.hProcess);
}

int main(int argc,char** argv) {
  const std::string expected("new\0data\n",9);
  if (argc==2) {
    std::string script="old";
    const bool accept=std::string(argv[1])=="accept";
    bool ok=LoadUpdate("sample","old",script);
    return ok==accept && script==(accept?expected:"old") ? 0 : 1;
  }
  std::ifstream in("receipt",std::ios::binary);
  std::string receipt{std::istreambuf_iterator<char>(in),{}};
  assert(!receipt.empty());
  std::string file=receipt+"\n"+expected;
  assert(Unpack<Cng>("other",file,std::time(nullptr)).empty());
  runChild(file,true);
  runChild(file+"x",false);
  file[receipt.rfind('|')+6]^=1;
  runChild(file,false);
  std::cout<<"PASS Windows CNG and inherited read-only snapshot\n";
}
