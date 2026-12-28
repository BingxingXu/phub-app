#pragma once
#include "lynx_generic_resource_fetcher.h"
#include <wincodec.h>
#include <wincrypt.h>
#include <wrl/client.h>

namespace phub::lynx_host {
using namespace lynx::pub;

// One process owns one window. Only native image bytes and inline QR/icons
// can resolve here. No fallback to the SDK's general network loader.
class CoverImages final : public LynxGenericResourceFetcher {
  std::mutex lock_;
  std::map<std::string,std::shared_ptr<std::string>> handles_;
  std::string scope_;

  static std::string Id() {
    GUID guid{};
    wchar_t text[39]{};
    media::Require(SUCCEEDED(CoCreateGuid(&guid)) && StringFromGUID2(guid,text,39)==39);
    std::string id;
    for (int i=1;i<=36;++i) id.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(text[i]))));
    return id;
  }
  static std::pair<UINT,UINT> Dimensions(std::string& bytes) {
    using Microsoft::WRL::ComPtr;
    media::Require(SUCCEEDED(CoInitializeEx(nullptr,COINIT_MULTITHREADED)));
    struct Apartment { ~Apartment() { CoUninitialize(); } } apartment;
    ComPtr<IWICImagingFactory> factory;
    ComPtr<IWICStream> stream;
    ComPtr<IWICBitmapDecoder> decoder;
    ComPtr<IWICBitmapFrameDecode> frame;
    UINT count=0,width=0,height=0;
    const bool image=bytes.compare(0,3,"\xff\xd8\xff")==0 ||
        bytes.compare(0,8,"\x89PNG\r\n\x1a\n")==0 ||
        (bytes.size()>=12 && bytes.compare(0,4,"RIFF")==0 && bytes.compare(8,4,"WEBP")==0);
    media::Require(image &&
        SUCCEEDED(CoCreateInstance(CLSID_WICImagingFactory,nullptr,CLSCTX_INPROC_SERVER,IID_PPV_ARGS(&factory))) &&
        SUCCEEDED(factory->CreateStream(&stream)) &&
        SUCCEEDED(stream->InitializeFromMemory(reinterpret_cast<BYTE*>(bytes.data()),static_cast<DWORD>(bytes.size()))) &&
        SUCCEEDED(factory->CreateDecoderFromStream(stream.Get(),nullptr,WICDecodeMetadataCacheOnDemand,&decoder)) &&
        SUCCEEDED(decoder->GetFrameCount(&count)) && count==1 &&
        SUCCEEDED(decoder->GetFrame(0,&frame)) && SUCCEEDED(frame->GetSize(&width,&height)) &&
        width && height && width<=4096 && height<=4096 && width*height<=4194304);
    return {width,height};
  }
 public:
  CoverImages():scope_("phub-image://"+Id()+"/") {}
  std::string Invoke(media::Bridge& bridge,const std::string& op,const std::vector<std::string>& values) {
    using Json=nlohmann::json;
    try {
      if (op=="releaseImage") {
        std::lock_guard<std::mutex> guard(lock_);
        handles_.erase(values.at(0));
        return R"({"ok":true})";
      }
      media::Require(values.at(1)=="{}");
      auto bytes=std::make_shared<std::string>(bridge.ReadImage(values.at(0)));
      auto [width,height]=Dimensions(*bytes);
      auto key=scope_+Id();
      std::lock_guard<std::mutex> guard(lock_);
      media::Require(handles_.size()<64);
      handles_.emplace(key,bytes);
      return Json{{"ok",true},{"src",key},{"width",width},{"height",height},{"byteLength",bytes->size()}}.dump();
    } catch (...) { return R"({"ok":false,"error":{"code":"unavailable","message":""}})"; }
  }
  std::string InterceptUrl(const std::string& value,bool) override {
    if (value.rfind(scope_,0)==0 || value.rfind("data:image/",0)==0) return value;
    return {};
  }
  void FetchResource(std::shared_ptr<resource::LynxResourceRequest> request,
                     std::shared_ptr<resource::LynxResourceResponse> response) override {
    const char* raw=request->GetUrl();
    std::shared_ptr<std::string> bytes;
    if (raw && std::strlen(raw)<=2*1024*1024) {
      std::string url(raw);
      if (url.rfind(scope_,0)==0) {
        std::lock_guard<std::mutex> guard(lock_);
        auto it=handles_.find(url);
        if (it!=handles_.end()) bytes=it->second;
      } else if (url.rfind("data:image/png;base64,",0)==0 || url.rfind("data:image/jpeg;base64,",0)==0 ||
                 url.rfind("data:image/webp;base64,",0)==0) {
        auto body=url.substr(url.find(',')+1);
        DWORD size=static_cast<DWORD>(body.size());
        auto decoded=std::make_shared<std::string>(size,'\0');
        if (size && CryptStringToBinaryA(body.c_str(),size,CRYPT_STRING_BASE64,
            reinterpret_cast<BYTE*>(decoded->data()),&size,nullptr,nullptr) && size) {
          decoded->resize(size);
          bytes=std::move(decoded);
        }
      }
    }
    if (!bytes) response->SetCode(-1);
    else {
      using Buffer=std::shared_ptr<std::string>;
      response->SetCode(0);
      response->SetData(reinterpret_cast<uint8_t*>(bytes->data()),bytes->size(),
          [](uint8_t*,size_t,void* context){ delete static_cast<Buffer*>(context); },new Buffer(bytes));
    }
    response->Complete();
  }
};
}  // namespace phub::lynx_host
