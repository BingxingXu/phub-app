// This signed test app is separate from PHub. Two independent page scopes
// share only the fixture's Lynx worker, not data or authorization.
#define main PHubStandaloneMain
#include "../Runner.mm"
#undef main
#include "../apple/tests/SoftwareRenderer.h"

@interface FixturePage : PHMacPage
@property PHGameAgent *model;
@end
@implementation FixturePage
- (BOOL)visible { return YES; }
- (void)confirm:(NSString *)question message:(NSString *)message button:(NSString *)button
          answer:(void (^)(BOOL))answer { answer(YES); }
- (void)invoke:(NSString *)method arguments:(NSArray *)args reply:(PHGameAnswer)reply {
  if ([method hasPrefix:@"agent"]) [_model invoke:method arguments:args reply:reply];
  else [super invoke:method arguments:args reply:reply];
}
@end

int main() {
  @autoreleasepool {
    signal(SIGPIPE, SIG_IGN);
    NSString *root = NSBundle.mainBundle.resourcePath;
    auto &env = LynxEnv::GetInstance();
    env.SetICUDataPath([root stringByAppendingPathComponent:@"icudtl.dat"].fileSystemRepresentation);
    env.SetDevtoolEnabled(false);
    env.SetLogboxEnabled(false);
    FixturePage *page = [[FixturePage alloc] initWithWindow:nil appID:@"libretv"
        owner:[@"a" stringByPaddingToLength:64 withString:@"a" startingAtIndex:0]];
    page.model = [[PHGameAgent alloc] initWithContents:NSBundle.mainBundle.resourceURL.URLByDeletingLastPathComponent
        foreground:^BOOL{ return YES; } consent:^(NSString *,void (^answer)(BOOL)){ answer(YES); }];
    macPage = page;
    auto view = LynxView::Builder().SetScreenSize(420, 760, 1).SetFrame(0, 0, 420, 760)
        .SetWindowlessRenderer(std::make_shared<SoftwareRenderer>())
        .SetEnableJSRuntime(true).RegisterNativeModule("MiniAppHost", createHost, nullptr).Build();
    view->AddClient(std::make_shared<Client>(false));
    auto meta = std::make_shared<LynxLoadMeta>();
    std::ifstream file([root stringByAppendingPathComponent:@"test.bundle"].fileSystemRepresentation, std::ios::binary);
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(file)), {});
    if (bytes.empty()) return 2;
    meta->SetBinaryData(std::move(bytes));
    meta->SetUrl("file:///test.bundle");
    view->LoadTemplate(meta);
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:18]];
    [page.model close];
    [page close];
    view.reset();
  }
}
