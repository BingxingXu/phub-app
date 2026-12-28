#pragma once
#include "lynx_approval.h"
#include <windows.h>
#include <bcrypt.h>
#include <ctime>
#include <cstring>

namespace phub::approval {
struct Cng {
  using Hash=std::array<unsigned char,32>;
  static bool Sha(std::string_view source,Hash& result) {
    BCRYPT_ALG_HANDLE algorithm=nullptr;
    if (source.size()>MaxFile || BCryptOpenAlgorithmProvider(&algorithm,BCRYPT_SHA256_ALGORITHM,nullptr,0)!=0)
      return false;
    const auto status=BCryptHash(algorithm,nullptr,0,reinterpret_cast<PUCHAR>(const_cast<char*>(source.data())),
                                static_cast<ULONG>(source.size()),result.data(),static_cast<ULONG>(result.size()));
    BCryptCloseAlgorithmProvider(algorithm,0);
    return status==0;
  }
  static std::string Digest(std::string_view data) {
    Hash hash{};
    return Sha(data,hash) ? Hex(hash.data(),hash.size()) : "";
  }
  static bool Verify(const Point& point,std::string_view body,Signature signature) {
    Hash hash{};
    if (!Sha(body,hash)) return false;
    struct Blob { BCRYPT_ECCKEY_BLOB header; Point coordinates; };
    static_assert(sizeof(Blob)==sizeof(BCRYPT_ECCKEY_BLOB)+64);
    Blob blob{{BCRYPT_ECDSA_PUBLIC_P256_MAGIC,32},point};
    BCRYPT_ALG_HANDLE algorithm=nullptr;
    if (BCryptOpenAlgorithmProvider(&algorithm,BCRYPT_ECDSA_P256_ALGORITHM,nullptr,0)!=0) return false;
    BCRYPT_KEY_HANDLE key=nullptr;
    bool ok=false;
    if (BCryptImportKeyPair(algorithm,nullptr,BCRYPT_ECCPUBLIC_BLOB,&key,
                            reinterpret_cast<PUCHAR>(&blob),sizeof(blob),0)==0) {
      ok=BCryptVerifySignature(key,nullptr,hash.data(),static_cast<ULONG>(hash.size()),
                               signature.data(),static_cast<ULONG>(signature.size()),0)==0;
      BCryptDestroyKey(key);
    }
    BCryptCloseAlgorithmProvider(algorithm,0);
    return ok;
  }
};

inline constexpr DWORD FrameSize=static_cast<DWORD>(MaxFile+sizeof(uint32_t));

// The parent keeps no writable mapping after handing off the verified snapshot.
inline bool CreateUpdate(std::string_view file,HANDLE& result) {
  if (file.empty() || file.size()>MaxFile) return false;
  HANDLE memory=CreateFileMappingW(INVALID_HANDLE_VALUE,nullptr,PAGE_READWRITE,0,FrameSize,nullptr);
  if (!memory) return false;
  auto view=static_cast<unsigned char*>(MapViewOfFile(memory,FILE_MAP_WRITE,0,0,FrameSize));
  bool ok=false;
  if (view) {
    const auto size=static_cast<uint32_t>(file.size());
    std::memcpy(view,&size,sizeof(size));
    std::memcpy(view+sizeof(size),file.data(),file.size());
    UnmapViewOfFile(view);
    ok=DuplicateHandle(GetCurrentProcess(),memory,GetCurrentProcess(),&result,FILE_MAP_READ,TRUE,0)!=0;
  }
  CloseHandle(memory);
  return ok;
}

// No shared paths, commands, manifest overrides or caller-supplied script URLs.
inline bool LoadUpdate(const std::string& id,std::string_view baseline,std::string& script) {
  wchar_t token[32]{};
  SetLastError(ERROR_SUCCESS);
  DWORD length=GetEnvironmentVariableW(L"PHUB_UPDATE",token,32);
  if (!length) return GetLastError()==ERROR_ENVVAR_NOT_FOUND;
  if (length>=32 || !SetEnvironmentVariableW(L"PHUB_UPDATE",nullptr)) return false;
  wchar_t* end=nullptr;
  auto handle=reinterpret_cast<HANDLE>(_wcstoui64(token,&end,10));
  if (!handle || !end || *end) return false;
  auto view=static_cast<const char*>(MapViewOfFile(handle,FILE_MAP_READ,0,0,FrameSize));
  CloseHandle(handle);
  if (!view) return false;
  uint32_t size=0;
  std::memcpy(&size,view,sizeof(size));
  std::string file;
  if (size && size<=MaxFile) file.assign(view+sizeof(size),size);
  UnmapViewOfFile(view);
  for (const auto& profile:packages::marketBindings) {
    if (profile.id!=id) continue;
    if (Cng::Digest(baseline)!=profile.digest) return false;
    auto replacement=Unpack<Cng>(id,file,std::time(nullptr));
    if (replacement.empty()) return false;
    script.assign(replacement);
    return true;
  }
  return false;
}
}  // namespace phub::approval
