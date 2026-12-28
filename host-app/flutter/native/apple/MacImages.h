// A helper owns a single Lynx page. Resolve opaque SDK image handles only
// inside that page. The JavaScript bridge never receives the remote bytes.
#include "lynx_generic_resource_fetcher.h"
#import <ImageIO/ImageIO.h>
#include <mutex>
#include <unordered_map>

class PHMacImages final : public LynxGenericResourceFetcher {
  std::mutex lock;
  std::unordered_map<std::string,std::string> resources;
  NSString *scope = NSUUID.UUID.UUIDString.lowercaseString;
 public:
  std::string InterceptUrl(const std::string &url, bool) override {
    if (url.rfind("phub-image://",0)) return url;
    std::lock_guard<std::mutex> guard(lock);
    auto found = resources.find(url);
    return found == resources.end() ? "" : found->second;
  }
  void FetchResource(std::shared_ptr<resource::LynxResourceRequest> req,
                     std::shared_ptr<resource::LynxResourceResponse> res) override {
    const char *url = req->GetUrl();
    // The resource hook also receives inline icons and locally generated QR images.
    std::string value;
    if (url && strlen(url)<=2*1024*1024 &&
        (!strncmp(url,"data:image/png;base64,",22) ||
         !strncmp(url,"data:image/webp;base64,",23) ||
         !strncmp(url,"data:image/jpeg;base64,",23))) value = url;
    NSData *bytes = value.empty()? nil : [[NSData alloc] initWithBase64EncodedString:
      [@(value.c_str()) componentsSeparatedByString:@","].lastObject options:0];
    if (!bytes.length) res->SetCode(-1);
    else {
      res->SetCode(0);
      res->SetData((uint8_t*)bytes.bytes,bytes.length,[](uint8_t*,size_t,void *user){ CFRelease(user); },
          (__bridge_retained void *)bytes);
    }
    res->Complete();
  }
  void clear() {
    std::lock_guard<std::mutex> guard(lock);
    resources.clear();
  }
  void release(NSString *key) {
    std::lock_guard<std::mutex> guard(lock);
    resources.erase(key.UTF8String);
  }
  NSDictionary *store(NSData *data) {
#if PHUB_APPLE_DIRECT_PREVIEW
    if (!data.length || data.length > 1024*1024) return nil;
    CGImageSourceRef source = CGImageSourceCreateWithData((__bridge CFDataRef)data,nullptr);
    if (!source) return nil;
    NSString *type = (__bridge NSString *)CGImageSourceGetType(source);
    NSString *format = [@{@"public.jpeg":@"jpeg",@"public.png":@"png",@"org.webmproject.webp":@"webp"} objectForKey:type ?: @""];
    NSDictionary *info = format && CGImageSourceGetCount(source)==1 ?
        CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source,0,nullptr)) : nil;
    CFRelease(source);
    NSUInteger w = [info[(__bridge NSString *)kCGImagePropertyPixelWidth] unsignedIntegerValue];
    NSUInteger h = [info[(__bridge NSString *)kCGImagePropertyPixelHeight] unsignedIntegerValue];
    if (!w || !h || w>4096 || h>4096 || w*h>4194304) return nil;
    NSString *key = [NSString stringWithFormat:@"phub-image://%@/%@",scope,NSUUID.UUID.UUIDString.lowercaseString];
    NSString *value = [NSString stringWithFormat:@"data:image/%@;base64,%@",format,[data base64EncodedStringWithOptions:0]];
    std::lock_guard<std::mutex> guard(lock);
    if (resources.size()>=64) return nil;
    resources[key.UTF8String] = value.UTF8String;
    return @{@"ok":@YES,@"src":key,@"width":@(w),@"height":@(h),@"byteLength":@(data.length)};
#else
    return nil;
#endif
  }
};
static auto pageImages = std::make_shared<PHMacImages>();
