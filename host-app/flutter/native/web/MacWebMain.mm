#import "../apple/PHDesktopPetMenu.h"
#import <Cocoa/Cocoa.h>
#import "../distribution/generated/Engines.h"
#import "PHWebSession.h"
#import "../apple/PHLynxApproval.h"

static void report(NSString *line) {
  fprintf(stdout, "PHUB %s\n", line.UTF8String);
  fflush(stdout);
}

@interface WebApp : NSObject <NSApplicationDelegate, NSWindowDelegate>
@property(nonatomic, copy) NSString *owner;
@property(nonatomic, copy) NSString *appID;
@end

@implementation WebApp {
  NSWindow *_window;
  PHWebSession *_session;
  BOOL _closing;
}

- (void)focus {
  if (_closing) return;
  if (_window.miniaturized) [_window deminiaturize:nil];
  [_window makeKeyAndOrderFront:nil];
  [NSApp activateIgnoringOtherApps:YES];
}

- (void)shutdown {
  if (_closing) return;
  _closing = YES;
  [_session close:^{ [NSApp terminate:nil]; }];
}

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
  [PHDesktopPetMenu install:^(NSString *line) { report(line); }];
  (void)notification;
  _window = [[NSWindow alloc] initWithContentRect:NSMakeRect(0,0,460,690)
      styleMask:NSWindowStyleMaskTitled|NSWindowStyleMaskClosable|NSWindowStyleMaskMiniaturizable|NSWindowStyleMaskResizable
      backing:NSBackingStoreBuffered defer:NO];
  _window.title = [PHWebPackage(self.appID)[@"title"] stringByAppendingString:@" · PHub"];
  _window.contentMinSize = NSMakeSize(320,400);
  _window.releasedWhenClosed = NO;
  _window.delegate = self;
  [_window center];
  NSURL *base = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory inDomains:NSUserDomainMask].firstObject;
#ifdef PHUB_WEB_SMOKE
  base = [NSURL fileURLWithPath:NSProcessInfo.processInfo.environment[@"PHUB_WEB_TEST_DIR"]];
#endif
  NSURL *storage = [[[base URLByAppendingPathComponent:@"PHub/web-v1"] URLByAppendingPathComponent:self.owner]
                      URLByAppendingPathComponent:[self.appID stringByAppendingPathExtension:@"json"]];
  __weak WebApp *weak = self;
  _session = [[PHWebSession alloc] initWithResources:[NSBundle.mainBundle.resourceURL URLByAppendingPathComponent:self.appID] storage:storage event:^(NSString *line) {
    report(line);
    if ([line hasPrefix:@"error "]) [weak shutdown];
#ifdef PHUB_WEB_SMOKE
    if ([line isEqual:@"firstScreen"]) [weak smoke];
#endif
  }];
  __weak NSWindow *pageWindow = _window;
  _session.onProgress = ^BOOL(NSString *frame) {
    if (!pageWindow.keyWindow) return NO;
    report([@"progress " stringByAppendingString:frame]);
    return YES;
  };
  NSString *expected = NSProcessInfo.processInfo.environment[@"PHUB_APPROVED_FILE"];
  if (expected) {
    uint32_t length = 0;
    if (self.owner.length != 64 || fread(&length,sizeof(length),1,stdin) != 1) exit(2);
    length = CFSwapInt32BigToHost(length);
    if (!length || length > (4 << 20)+1024) exit(2);
    NSMutableData *file = [NSMutableData dataWithLength:length];
    if (fread(file.mutableBytes,1,length,stdin) != length ||
        ![PHApprovalHash(file) isEqual:expected] || ![_session acceptApprovedDocument:file]) {
      report(@"error integrity"); exit(2);
    }
  }
  _window.contentView = _session.view;
  [self focus];
  [_session visibility:YES];
#ifdef PHUB_WEB_SMOKE
  [_session visibility:NO]; // Simulate a concurrent game stealing key focus before load.
#endif
  [_session mount];
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0), ^{
    char buf[64];
    while (fgets(buf,sizeof(buf),stdin)) {
      if (strcmp(buf,"focus\n")==0) dispatch_async(dispatch_get_main_queue(), ^{ [weak focus]; });
    }
    dispatch_async(dispatch_get_main_queue(), ^{ [weak shutdown]; });
  });
}

- (BOOL)windowShouldClose:(NSWindow *)sender { (void)sender; [self shutdown]; return NO; }
- (void)windowDidBecomeKey:(NSNotification *)note { (void)note; [_session visibility:YES]; }
- (void)windowDidResignKey:(NSNotification *)note {
  (void)note;
  // A native permission sheet temporarily owns the key window.
  if (!_window.attachedSheet) [_session visibility:NO];
}
- (void)applicationDidHide:(NSNotification *)note { (void)note; [_session visibility:NO]; }
- (NSApplicationTerminateReply)applicationShouldTerminate:(NSApplication *)sender {
  (void)sender;
  if (_closing) return NSTerminateNow;
  dispatch_async(dispatch_get_main_queue(), ^{ [self shutdown]; });
  return NSTerminateCancel;
}

#ifdef PHUB_WEB_SMOKE
#include "../tests/WebSceneSmoke.inc"
#endif
@end

int main(int argc, const char **argv) {
  @autoreleasepool {
    if ((argc != 2 && argc != 3) || !PHWebPackage(@(argv[1]))) return 64;
    NSString *owner = argc == 3 ? @(argv[2]) : @"guest";
    if (![owner isEqual:@"guest"] && (owner.length != 64 ||
        [owner rangeOfCharacterFromSet:[[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"] invertedSet]].location != NSNotFound))
      return 64;
    [NSApplication sharedApplication];
    WebApp *app = [WebApp new];
    app.owner = owner;
    app.appID = @(argv[1]);
    NSApp.delegate = app;
    [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
    [NSApp run];
  }
  return 0;
}
