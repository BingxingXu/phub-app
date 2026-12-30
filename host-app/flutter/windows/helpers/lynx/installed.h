#pragma once
#include <bcrypt.h>
#include <algorithm>
#include <cstring>
#include <string>
#include <vector>
#include "../media/bridge.h"
#include <nlohmann/json.hpp>

namespace phub::lynx_host {
// Only the parent writes this inherited, bounded snapshot. No package path,
// JS option or application-defined identifier can select an account or store.
struct InstalledPackage {
  std::string owner, id;
  std::vector<uint8_t> bundle;
  nlohmann::json manifest;
  media::Site site;

  void Read(HINSTANCE instance) {
    using media::Require;
    wchar_t token[32]{};
    DWORD count=GetEnvironmentVariableW(L"PHUB_SERVICE",token,32);
    Require(count && count<32);
    SetEnvironmentVariableW(L"PHUB_SERVICE",nullptr);
    wchar_t* end=nullptr;
    auto handle=reinterpret_cast<HANDLE>(_wcstoui64(token,&end,10));
    Require(handle && end && !*end);
    auto frame=static_cast<const uint8_t*>(MapViewOfFile(handle,FILE_MAP_READ,0,0,0));
    CloseHandle(handle);
    Require(frame!=nullptr);
    struct Mapping {
      const void* p;
      ~Mapping() { UnmapViewOfFile(p); }
    } mapping{frame};
    MEMORY_BASIC_INFORMATION info{};
    Require(VirtualQuery(frame,&info,sizeof(info)) && info.RegionSize>=4);
    uint32_t size=0;
    std::memcpy(&size,frame,4);
    Require(size<=info.RegionSize-4 && size<=(130u<<20));
    auto first=frame+4, last=first+size;
    auto split=std::find(first,last,'\n');
    Require(split!=last && split-first<=(2<<20) && last-split>12);
    auto header=nlohmann::json::parse(first,split);
    owner=header.at("owner").get<std::string>();
    Require(web::ValidOwner(std::wstring(owner.begin(),owner.end())));
    bundle.assign(split+1,last);
    uint32_t length=0;
    std::memcpy(&length,bundle.data(),4);
    Require(length==bundle.size() && length<=(128u<<20));
    BCRYPT_ALG_HANDLE algorithm=nullptr;
    Require(BCryptOpenAlgorithmProvider(&algorithm,BCRYPT_SHA256_ALGORITHM,nullptr,0)==0);
    unsigned char bytes[32]{};
    auto status=BCryptHash(algorithm,nullptr,0,bundle.data(),length,bytes,32);
    BCryptCloseAlgorithmProvider(algorithm,0);
    Require(status==0);
    const char* hex="0123456789abcdef";
    std::string digest;
    for (auto b:bytes) { digest+=hex[b>>4]; digest+=hex[b&15]; }
    Require(header.at("id")=="local-"+digest);
    const auto project=header.value("project",std::string{});
    Require(project.empty() || (project.size()==64 && project.find_first_not_of("0123456789abcdef")==project.npos));
    id=project.empty() ? "local-"+digest.substr(0,58) : "market-"+project.substr(0,57);
    manifest=nlohmann::json::parse(header.at("manifest").get<std::string>());
    Require(manifest.is_object());
    auto resource=FindResourceW(instance,MAKEINTRESOURCEW(202),RT_RCDATA);
    Require(resource!=nullptr);
    auto rules=static_cast<const char*>(LockResource(LoadResource(instance,resource)));
    Require(rules!=nullptr);
    site=media::PublicSuffixList(std::string("// ===BEGIN ICANN DOMAINS===\n")+
      std::string(rules,SizeofResource(instance,resource))+"\n// ===BEGIN PRIVATE DOMAINS===\n");
  }

  media::Approved Confirm(HWND window,std::function<bool()> current) {
    using namespace phub::media;
    Approved grant;
    grant.account=owner;
    grant.app=id;
    grant.current=std::move(current);
    grant.epoch=NewHandle();
    grant.preview=true;
    grant.validated=true;
    grant.registrable=site;
    std::string prompt;
    auto hosts=manifest.value("networkHosts",nlohmann::json::array());
    auto domains=manifest.value("mediaDomains",nlohmann::json::array());
    Require(hosts.is_array() && domains.is_array() && hosts.size()<=64 && domains.size()<=64);
    for (const auto& raw:hosts) {
      auto host=raw.get<std::string>();
      auto url=Parse("https://"+host);
      Require(url.host==host && !site(host).empty());
      grant.network.insert(url.Origin());
      grant.images[url.Origin()]="/";
      prompt+="\n"+url.Origin();
    }
    grant.text_api=grant.anonymous=grant.network;
    for (const auto& raw:domains) {
      auto name=raw.get<std::string>();
      bool wildcard=name.rfind("*.",0)==0;
      auto domain=wildcard ? name.substr(2) : name;
      Require(Parse("https://"+domain).host==domain && !site(domain).empty());
      if (wildcard) {
        Require(site(domain)==domain);
        grant.media_suffixes.insert(domain);
      } else grant.media.insert("https://"+domain);
      prompt+="\n[media] "+name;
    }
    Require(prompt.size()<=30000);
    if (!prompt.empty()) {
      auto question=L"允许此应用在本次运行中访问以下网络和媒体来源？关闭窗口即撤销。\n"+
                    std::wstring(prompt.begin(),prompt.end());
      if (MessageBoxW(window,question.c_str(),L"PHub · 网络权限",MB_YESNO|MB_DEFBUTTON2|MB_ICONQUESTION)!=IDYES) {
        grant.network.clear(); grant.text_api.clear(); grant.anonymous.clear();
        grant.images.clear(); grant.media.clear(); grant.media_suffixes.clear();
      }
    }
    return grant;
  }
};
}  // namespace phub::lynx_host
