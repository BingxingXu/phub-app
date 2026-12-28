#import <Cocoa/Cocoa.h>
#include "lynx_env.h"
#include "lynx_view.h"
#include <vector>

using namespace lynx::pub;

// A separate process receives a single template, with no account or file handles.
@interface LocalApp : NSObject <NSApplicationDelegate, NSWindowDelegate>
@end
@implementation LocalApp {
  NSWindow *_window;
  std::unique_ptr<LynxView> _view;
}
- (void)applicationDidFinishLaunching:(NSNotification *)note {
  NSData *data = [NSFileHandle.fileHandleWithStandardInput readDataToEndOfFile];
  if (!data.length || data.length > 128 * 1024 * 1024) exit(2);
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
  LynxView::Builder builder;
  _view = builder.SetScreenSize(size.width,size.height,_window.backingScaleFactor)
      .SetEnableJSRuntime(true).SetFrame(0,0,size.width,size.height)
      .SetParent((__bridge NativeWindow)_window.contentView).Build();
  if (!_view) exit(2);
  const auto *start = static_cast<const uint8_t *>(data.bytes);
  auto meta = std::make_shared<LynxLoadMeta>();
  meta->SetUrl("phub-local://app/main.lynx.bundle");
  meta->SetBinaryData(std::vector<uint8_t>(start,start+data.length));
  _view->LoadTemplate(meta);
}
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
