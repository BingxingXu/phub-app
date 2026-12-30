#include "../MacModule.h"
#include "lynx_env.h"
#include "lynx_view.h"
#include <vector>

using namespace lynx::pub;

// The parent sends the bundle, its pinned declaration and a scoped storage identifier.
@interface LocalApp : NSObject <NSApplicationDelegate, NSWindowDelegate>
@end
@implementation LocalApp {
  NSWindow *_window;
  std::unique_ptr<LynxView> _view;
}
- (void)applicationDidFinishLaunching:(NSNotification *)note {
  NSFileHandle *input = NSFileHandle.fileHandleWithStandardInput;
  NSData *length = [input readDataOfLength:4];
  uint32_t count = 0;
  if (length.length != sizeof(count)) exit(2);
  [length getBytes:&count length:sizeof(count)];
  count = CFSwapInt32BigToHost(count);
  if (!count || count > (2 << 20)) exit(2);
  NSData *header = [input readDataOfLength:count];
  NSDictionary *metaInfo = [NSJSONSerialization JSONObjectWithData:header options:0 error:nil];
  if (![metaInfo isKindOfClass:NSDictionary.class]) exit(2);
  NSDictionary *manifest = PHInstalledManifest(metaInfo[@"manifest"]);
  NSString *owner = metaInfo[@"owner"];
  NSUInteger bundleSize = [metaInfo[@"bytes"] unsignedIntegerValue];
  if (bundleSize < 12 || bundleSize > (128 << 20)) exit(2);
  NSData *data = [input readDataOfLength:bundleSize];
  if (data.length != bundleSize) exit(2);
  NSString *appID = PHInstalledID(data);
  if (!manifest || ![owner isKindOfClass:NSString.class] || owner.length != 64 ||
      ![appID isEqual:metaInfo[@"id"]]) exit(2);
  NSString *project = metaInfo[@"project"];
  if (project.length) appID = [@"market-" stringByAppendingString:project];
  if (!PHInstalledName(appID)) exit(2);
  NSString *icu = [NSBundle.mainBundle pathForResource:@"icudtl" ofType:@"dat"];
  if (!icu) exit(2);
  auto &env = LynxEnv::GetInstance();
  env.SetICUDataPath(icu.fileSystemRepresentation);
  env.SetDevtoolEnabled(false);
  env.SetLogboxEnabled(false);
  NSSize size = NSMakeSize(430, MIN(780, NSScreen.mainScreen.visibleFrame.size.height - 55));
  _window = [[NSWindow alloc] initWithContentRect:(NSRect){NSZeroPoint, size}
    styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable | NSWindowStyleMaskResizable |
              NSWindowStyleMaskMiniaturizable backing:NSBackingStoreBuffered defer:NO];
  _window.delegate = self;
  _window.releasedWhenClosed = NO;
  _window.title = @"PHub";
  [_window center];
  [_window makeKeyAndOrderFront:nil];
  [NSApp activateIgnoringOtherApps:YES];
  macPage = [[PHMacPage alloc] initWithWindow:_window appID:appID owner:owner release:nil manifest:manifest];
  macPage.sendRig = ^(NSString *frame) {
    report(("rpc " + std::string(frame.UTF8String)).c_str());
  };
  macPage.sendStudio = ^(NSString *frame) {
    report(("studio " + std::string(frame.UTF8String)).c_str());
  };
  direct = makeManifestContext(manifest,appID,owner,_window);
  LynxView::Builder builder;
  builder.RegisterNativeModule("MiniAppHost",createHost,nullptr);
  builder.SetGenericResourceFetcher(pageImages);
  if (direct.available) builder.RegisterNativeView<PHVideoElement>("video",(__bridge void *)_window.contentView);
  _view = builder.SetScreenSize(size.width,size.height,_window.backingScaleFactor)
      .SetEnableJSRuntime(true).SetFrame(0,0,size.width,size.height)
      .SetParent((__bridge NativeWindow)_window.contentView).Build();
  if (!_view) exit(2);
  const auto *start = static_cast<const uint8_t *>(data.bytes);
  auto meta = std::make_shared<LynxLoadMeta>();
  meta->SetUrl("phub-local://app/main.lynx.bundle");
  meta->SetBinaryData(std::vector<uint8_t>(start,start+data.length));
  _view->LoadTemplate(meta);
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    char line[131072];
    while (fgets(line, sizeof(line), stdin)) {
      if (!strchr(line, '\n')) break;
      if (!strncmp(line, "rpc ", 4)) {
        line[strcspn(line, "\n")] = 0;
        NSString *frame = [NSString stringWithUTF8String:line+4];
        dispatch_async(dispatch_get_main_queue(), ^{ [macPage receiveRig:frame]; });
        continue;
      }
    }
    dispatch_async(dispatch_get_main_queue(), ^{ [NSApp terminate:nil]; });
  });
}
- (void)windowWillClose:(NSNotification *)note {
  [direct close];
  [macPage close];
  _view.reset();
}
- (void)applicationDidResignActive:(NSNotification *)note { [macPage foreground:NO]; }
- (void)applicationDidBecomeActive:(NSNotification *)note { [macPage foreground:YES]; }
- (void)windowDidResize:(NSNotification *)note {
  NSSize size = _window.contentView.bounds.size;
  if (_view) _view->SetFrame(0,0,size.width,size.height);
}
- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)app { return YES; }
@end
int main() {
  @autoreleasepool {
    NSApplication *app = NSApplication.sharedApplication;
    [app setActivationPolicy:NSApplicationActivationPolicyRegular];
    __attribute__((objc_precise_lifetime)) LocalApp *delegate = [LocalApp new];
    app.delegate = delegate;
    [app run];
    app.delegate = nil;
    (void)delegate;
  }
  return 0;
}
