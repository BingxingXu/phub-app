// Exercise the actual module registration and JS worker, without creating an
// NSApplication or a window. nil consent owner denies any request by default.
#define main PHubStandaloneMain
#include "../../Runner.mm"
#undef main

#include "SoftwareRenderer.h"
#include <atomic>

int main() {
  @autoreleasepool {
    auto &env = LynxEnv::GetInstance();
    env.SetICUDataPath("icudtl.dat");
    env.SetDevtoolEnabled(false);
    env.SetLogboxEnabled(false);
    direct = makeContext(@".", @"bililite", nil, nil);
    if (!direct.available) return 1;
    NSData *pixel = [[NSData alloc] initWithBase64EncodedString:
        @"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNg+M8AAAICAQB7CYF4AAAAAElFTkSuQmCC" options:0];
    NSDictionary *resource = pageImages->store(pixel);
    if (![resource[@"width"] isEqual:@1] || pageImages->store([NSData data])) return 3;
    NSString *handle = resource[@"src"];

    auto renderer = std::make_shared<SoftwareRenderer>();
    auto rendered = std::make_shared<std::atomic<bool>>(false);
    renderer->present = [rendered](const uint8_t *data,size_t stride,size_t height) {
      if (!data || height < 24 || stride < 96) return;
      auto pixel = data + stride * 20 + 4 * 20;
      if (pixel[0] == 0 && pixel[1] == 255 && pixel[2] == 0 && pixel[3] == 255) *rendered = true;
    };
    __block BOOL rejected = NO;
    [direct readImage:@"https://denied.example.com/test.png" reply:^(NSData *bytes, NSHTTPURLResponse *r) {
      rejected = !bytes && !r;
    }];
    if (!rejected) return 6;
    auto view = LynxView::Builder().SetGenericResourceFetcher(pageImages).SetScreenSize(420, 760, 1).SetFrame(0, 0, 420, 760)
        .SetWindowlessRenderer(renderer)
        .SetEnableJSRuntime(true)
        .RegisterNativeModule("MiniAppHost", createHost, nullptr).Build();
    view->AddClient(std::make_shared<Client>(true));
    auto meta = std::make_shared<LynxLoadMeta>();
    std::ifstream file("js/dist/main.lynx.bundle", std::ios::binary);
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(file)), {});
    if (bytes.empty()) return 2;
    meta->SetBinaryData(std::move(bytes));
    std::string props = std::string(R"({"cover":")") + handle.UTF8String + R"("})";
    meta->SetGlobalProps(std::make_shared<LynxTemplateData>(props));
    meta->SetUrl("file:///main.lynx.bundle");
    view->LoadTemplate(meta);
    // Drive software presentation after the asynchronous image decode.
    for (int i=0;i<6;++i) {
      [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.5]];
      view->SetFrame(0,0,420+i,760);
    }
    [direct revoke];
    [direct close];
    view.reset();
    pageImages->release(handle);
    if (!pageImages->InterceptUrl(handle.UTF8String,false).empty()) return 5;
    if (!*rendered) return 7;
    report("cover rendered");
  }
}
