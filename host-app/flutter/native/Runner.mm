#import "apple/PHDesktopPetMenu.h"
#import <Cocoa/Cocoa.h>
#include <fstream>
#if PHUB_TABLES
#import <CommonCrypto/CommonDigest.h>
#endif
#include <unistd.h>
#include "lynx_env.h"
#include "lynx_view.h"
#include "third_party/weak-node-api/headers/weak_napi_defines.h"

using namespace lynx::pub;
#ifdef PHUB_SERVICE_DEMO
#include "services/desktop_demo.h"
#endif

// Only native status, validated numeric progress and approved HTTPS origins cross this pipe.
static FILE *statusPipe = stdout;
static void report(const char *event) {
  fprintf(statusPipe, "PHUB %s\n", event);
  fflush(statusPipe);
}

class Client final : public LynxViewClient {
  bool direct_;
 public:
  explicit Client(bool hasDirect) : direct_(hasDirect) {}
  void OnFirstScreen() override { report("firstScreen"); }
  void OnLoadSuccess() override {
    report("loaded");
    if (direct_) report("bridge ready");
  }
  void OnReceivedError(int code, const char *message) override {
    fprintf(stderr, "Lynx error %d\n", code);
    report(("error " + std::to_string(code)).c_str());
  }
};

// Each method has its own native callback. Do not depend on the lifetime
// of callback data passed through the desktop SDK's Weak Node-API wrapper.
struct Method {
  const char *name;
  size_t argc;
  const char *response;
};

static constexpr Method intro{"gameIntro", 2, "off"};
static constexpr Method navigation{"setNavigationBarColor", 3, R"({"ok":true})"};
static constexpr const char *noAccess = R"({"ok":false,"error":{"code":"unavailable","message":"此窗口不支持该操作。"}})";
static constexpr Method storage{"storageGet", 2, noAccess};
static constexpr Method storageSet{"storageSet", 3, noAccess};
static constexpr Method storageInfo{"storageInfo", 1, noAccess};
static constexpr Method storageRemove{"storageRemove", 2, noAccess};
static constexpr Method storageClear{"storageClear", 1, noAccess};
static constexpr Method agentSession{"agentSession", 3, noAccess};
static constexpr Method recentProgress{"recentProgress", 2, noAccess};
static constexpr Method agentPlay{"agentPlay", 2, noAccess};
static constexpr Method agentCompanion{"agentCompanion", 3, noAccess};
// Offline pages have no native tool channel.
static constexpr Method page{"pageCapability", 3, R"({"ok":true,"active":false})"};
static constexpr Method permissions{"showPermissions", 1, noAccess};
static constexpr Method network{
    "authorizeService", 2,
    R"({"ok":false,"error":{"code":"unavailable","message":"桌面演示版未开启网络连接。"}})"};

template <const Method &method>
static napi_value hostCall(napi_env env, napi_callback_info info) {
  napi_value args[method.argc], receiver, result;
  size_t count = method.argc;
  if (napi_get_cb_info(env, info, &count, args, &receiver, nullptr) != napi_ok ||
      count != method.argc) return nullptr;
  if constexpr (&method == &navigation) {
    char color[16] = {};
    if (napi_get_value_string_utf8(env, args[0], color, sizeof(color), nullptr) == napi_ok) {
      BOOL dark = !strcasecmp(color, "#0B1018");
      dispatch_async(dispatch_get_main_queue(), ^{
        NSApp.appearance = [NSAppearance appearanceNamed:dark ? NSAppearanceNameDarkAqua : NSAppearanceNameAqua];
      });
    }
  }
  const char *response = method.response;
  if constexpr (&method == &page) {
    char op[32] = {};
    if (napi_get_value_string_utf8(env, args[0], op, sizeof(op), nullptr) != napi_ok ||
        strcmp(op, "register")) {
      response = R"({"ok":false,"error":{"code":"unavailable","message":"演示版未开启角色陪伴。"}})";
    }
  }
  if (napi_create_string_utf8(env, response, NAPI_AUTO_LENGTH, &result) == napi_ok &&
      napi_call_function(env, receiver, args[count-1], 1, &result, nullptr) == napi_ok) {
    report(("bridge " + std::string(method.name)).c_str());
  } else {
    report("error callback");
  }
  return nullptr;
}

#include "apple/MacBridge.h"
#include "apple/PHLynxApproval.h"

static constexpr Method prepareImage{"prepareImage",3,network.response};
static constexpr Method releaseImage{"releaseImage",2,network.response};
static constexpr Method getNetworkSupport{"getNetworkSupport", 1, network.response};
static constexpr Method getVideoSupport{"getVideoSupport", 1, network.response};
static constexpr Method createNetworkSession{"createNetworkSession", 3, network.response};
static constexpr Method request{"request", 2, network.response};
static constexpr Method requestWithOptions{"requestWithOptions", 3, network.response};
static constexpr Method cancelRequest{"cancelRequest", 2, network.response};
static constexpr Method clearNetworkSession{"clearNetworkSession", 2, network.response};

static napi_value createHost(napi_env env, napi_value exports, const char *, void *) {
  auto bind = [&](const Method &method, napi_callback callback) {
    napi_value fn;
    return napi_create_function(env, method.name, NAPI_AUTO_LENGTH, callback, nullptr, &fn) == napi_ok &&
           napi_set_named_property(env, exports, method.name, fn) == napi_ok;
  };
  if (PHUB_APPLE_DIRECT_PREVIEW && direct &&
      (!bind(prepareImage,directCall<prepareImage>) || !bind(releaseImage,directCall<releaseImage>))) return nullptr;
  if (!bind(intro, hostCall<intro>) || !bind(navigation, hostCall<navigation>) ||
      !bind(page, directCall<page>) || !bind(permissions, directCall<permissions,true>) ||
      !bind(storage, directCall<storage,true>) || !bind(storageSet, directCall<storageSet,true>) ||
      !bind(storageInfo, directCall<storageInfo,true>) || !bind(storageRemove, directCall<storageRemove,true>) ||
      !bind(storageClear, directCall<storageClear,true>) || !bind(agentPlay, directCall<agentPlay,true>) ||
      !bind(recentProgress, directCall<recentProgress,true>) ||
      !bind(agentSession, directCall<agentSession,true>) ||
      !bind(agentCompanion, directCall<agentCompanion,true>) ||
      !bind(network, PHUB_APPLE_DIRECT_PREVIEW ? directCall<network> : hostCall<network>) ||
      !bind(getNetworkSupport, PHUB_APPLE_DIRECT_PREVIEW ? directCall<getNetworkSupport> : hostCall<getNetworkSupport>) ||
      !bind(getVideoSupport, PHUB_APPLE_DIRECT_PREVIEW ? directCall<getVideoSupport> : hostCall<getVideoSupport>) ||
      !bind(createNetworkSession, PHUB_APPLE_DIRECT_PREVIEW ? directCall<createNetworkSession> : hostCall<createNetworkSession>) ||
      !bind(request, PHUB_APPLE_DIRECT_PREVIEW ? directCall<request> : hostCall<request>) ||
      !bind(requestWithOptions, PHUB_APPLE_DIRECT_PREVIEW ? directCall<requestWithOptions> : hostCall<requestWithOptions>) ||
      !bind(cancelRequest, PHUB_APPLE_DIRECT_PREVIEW ? directCall<cancelRequest> : hostCall<cancelRequest>) ||
      !bind(clearNetworkSession, PHUB_APPLE_DIRECT_PREVIEW ? directCall<clearNetworkSession> : hostCall<clearNetworkSession>)) {
    report("error bridge");
    return nullptr;
  }
  return exports;
}

@interface Runner : NSObject <NSApplicationDelegate, NSWindowDelegate>
@property(nonatomic, copy) NSString *appID;
@property(nonatomic, copy) NSString *ownerScope;
@end

@implementation Runner {
  NSWindow *_window;
  std::unique_ptr<LynxView> _view;
}

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
  BOOL demo = [self.appID isEqual:@"service-demo"];
  NSDictionary *profile = PHProfile(self.appID);
  BOOL game = [profile[@"companion"] boolValue];
  BOOL table = [profile[@"table"] boolValue];
  BOOL media = [profile[@"direct"] boolValue];
  NSString *root = NSBundle.mainBundle.resourcePath;
  NSString *path = [root stringByAppendingPathComponent:
      [self.appID stringByAppendingPathComponent:@"main.lynx.bundle"]];
  std::ifstream file;
  if (!demo) file.open(path.fileSystemRepresentation, std::ios::binary);
  std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(file)), {});
#ifdef PHUB_SERVICE_DEMO
  if (demo) {
    size_t size = 0;
    const auto *data = phub_demo_template(&size);
    uint32_t length = 0;
    if (fread(&length,sizeof(length),1,stdin)!=1) exit(2);
    length = CFSwapInt32BigToHost(length);
    if (length>2098176) exit(2);
    std::vector<uint8_t> binding(length);
    if (length && fread(binding.data(),1,length,stdin)!=length) exit(2);
    if (!data || !phub_demo::open(data,size,binding.data(),length)) exit(2);
    bytes.assign(data,data+size);
  }
#endif
  if (bytes.empty()) { report("error bundle"); exit(2); }
  if (!demo && (!PHMatchesDigest([NSData dataWithBytes:bytes.data() length:bytes.size()],profile[@"bundle"]) ||
                !PHReviewedManifest(root,self.appID))) {
    report("error integrity"); exit(2);
  }
  NSString *releaseID = profile[@"bundle"];
  NSString *expected = NSProcessInfo.processInfo.environment[@"PHUB_APPROVED_FILE"];
  if (expected) {
    if (demo || self.ownerScope.length != 64) exit(2);
    uint32_t length = 0;
    if (fread(&length,sizeof(length),1,stdin) != 1) exit(2);
    length = CFSwapInt32BigToHost(length);
    if (!length || length > (4 << 20)+1024) exit(2);
    NSMutableData *fileData = [NSMutableData dataWithLength:length];
    if (fread(fileData.mutableBytes,1,length,stdin) != length) exit(2);
    NSData *update = PHApprovedScript(fileData,profile,expected);
    if (!update) { report("error integrity"); exit(2); }
    const uint8_t *start = (const uint8_t *)update.bytes;
    releaseID = PHApprovalHash(update);
    bytes.assign(start,start+update.length);
  }
  auto &env = LynxEnv::GetInstance();
  env.SetICUDataPath([root stringByAppendingPathComponent:@"icudtl.dat"].fileSystemRepresentation);
  env.SetDevtoolEnabled(false);
  env.SetLogboxEnabled(false);

  NSRect screen = NSScreen.mainScreen.visibleFrame;
  NSSize size = NSMakeSize(media ? MIN(1160,screen.size.width-48) : 430, MIN(780, screen.size.height - 55));
  _window = [[NSWindow alloc] initWithContentRect:(NSRect){NSZeroPoint, size}
      styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable |
                NSWindowStyleMaskResizable | NSWindowStyleMaskMiniaturizable
      backing:NSBackingStoreBuffered defer:NO];
  _window.releasedWhenClosed = NO;
  _window.title = demo ? @"MiniService · 本地示例" : profile[@"title"];
  _window.contentMinSize = NSMakeSize(340, 480);
  _window.delegate = self;
  [_window center];
  [_window setFrameOrigin:NSMakePoint(game ? NSMinX(screen)+24 : NSMaxX(screen)-size.width-24,
                                      _window.frame.origin.y)];
  [_window makeKeyAndOrderFront:nil];
  [PHDesktopPetMenu install:^(NSString *line) { report(line.UTF8String); }];
  [NSApp activateIgnoringOtherApps:YES];

  if (!demo) macPage = [[PHMacPage alloc] initWithWindow:_window appID:self.appID owner:self.ownerScope release:releaseID];
  macPage.sendProgress = ^(NSString *frame) {
    report(("progress " + std::string(frame.UTF8String)).c_str());
  };
  direct = makeContext(root,self.appID,self.ownerScope,_window);
  if (media && !direct.available) { report("error direct_unavailable"); exit(2); }
  LynxView::Builder builder;
  if (direct.available) builder.SetGenericResourceFetcher(pageImages);
  if (direct.available) builder.RegisterNativeView<PHVideoElement>("video",(__bridge void *)_window.contentView);
#ifdef PHUB_SERVICE_DEMO
  if (demo) builder.RegisterNativeModule("MiniAppService", phub_demo::module, nullptr);
  else
#endif
    builder.RegisterNativeModule("MiniAppHost", createHost, nullptr);
  _view = builder.SetScreenSize(size.width, size.height, _window.backingScaleFactor)
      .SetEnableJSRuntime(true)
      .SetFrame(0, 0, size.width, size.height)
      .SetParent((__bridge NativeWindow)_window.contentView)
      .Build();
  _view->AddClient(std::make_shared<Client>(table || (media && direct.available)));
  if (media && direct) {
    __weak Runner *weak = self;
    [PHDirectPlayer onTool:^(NSString *packet) {
      Runner *runner = weak;
      if (!runner || !runner->_view) return;
      NSData *args = [NSJSONSerialization dataWithJSONObject:@[packet] options:0 error:nil];
      if (args) runner->_view->SendGlobalEvent("phubPageToolV1",std::string((const char *)args.bytes,args.length));
    } context:direct];
  }
#if PHUB_TABLES
  if (table) {
    __weak Runner *weak = self;
    macPage.emit = ^(NSString *name, NSString *value) {
      Runner *runner = weak;
      if (!runner || !runner->_view || !value) return;
      NSData *array = [NSJSONSerialization dataWithJSONObject:@[value] options:0 error:nil];
      if (array) runner->_view->SendGlobalEvent(name.UTF8String, std::string((const char *)array.bytes,array.length));
    };
    macPage.sendCoach = ^(NSString *frame) {
      // Dedicated host pipe. Only bounded, public state frames are sent, never audio or credentials.
      if (frame.length && frame.length <= 8192) report(("coach " + std::string(frame.UTF8String)).c_str());
    };
  }
#endif
  auto meta = std::make_shared<LynxLoadMeta>();
  meta->SetUrl(demo ? "phub-package://verified/main.lynx.bundle" : [NSURL fileURLWithPath:path].absoluteString.UTF8String);
  meta->SetBinaryData(std::move(bytes));
  _view->LoadTemplate(meta);

  // A closed Flutter pipe ends this child, including when the host crashes.
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    char line[8201];
    while (fgets(line, sizeof(line), stdin)) {
      if (!strchr(line, '\n')) break;
      if ((game || table) && !strncmp(line, "weight ", 7)) {
        line[strcspn(line, "\n")] = 0;
        NSString *key = [NSString stringWithUTF8String:line+7];
        if (key.length && key.length <= 64)
          dispatch_async(dispatch_get_main_queue(), ^{ [macPage receiveWeight:key]; });
        continue;
      }
      if ((game || table) && !strncmp(line, "background ", 11)) {
        line[strcspn(line, "\n")] = 0;
        NSString *payload = [NSString stringWithUTF8String:line+11];
        NSData *bytes = payload ? [[NSData alloc] initWithBase64EncodedString:payload options:0] : nil;
        NSString *text = bytes ? [[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding] : nil;
        if (text) dispatch_async(dispatch_get_main_queue(), ^{ [macPage receiveBackground:text]; });
        continue;
      }
#if PHUB_TABLES
      if (table && !strncmp(line, "resume ", 7)) {
        line[strcspn(line, "\n")] = 0;
        NSString *selection = [NSString stringWithUTF8String:line+7];
        if (selection) dispatch_async(dispatch_get_main_queue(), ^{ [macPage resumeSelection:selection]; });
        continue;
      }
      if (table && !strncmp(line, "coach ", 6)) {
        line[strcspn(line, "\n")] = 0;
        NSString *frame = [NSString stringWithUTF8String:line+6];
        if (frame) dispatch_async(dispatch_get_main_queue(), ^{ [macPage receiveCoach:frame]; });
        continue;
      }
#endif
      if (media && !strncmp(line, "videos ", 7)) {
        line[strcspn(line, "\n")] = 0;
        NSArray<NSString *> *fields = [[NSString stringWithUTF8String:line+7] componentsSeparatedByString:@" "];
        if (fields.count != 3 || ![[NSUUID alloc] initWithUUIDString:fields.firstObject]) continue;
        dispatch_async(dispatch_get_main_queue(), ^{
          BOOL visible = self->_window.visible && !self->_window.miniaturized;
          NSDictionary *row = !visible && [fields[1] hasPrefix:@"player:"] ? nil :
              [PHDirectPlayer downloads:direct action:fields[1] key:fields.lastObject];
          if (!visible && row[@"authorizedSourceId"]) {
            NSMutableDictionary *downloadOnly = [row mutableCopy];
            [downloadOnly removeObjectForKey:@"authorizedSourceId"];
            row = downloadOnly;
          }
          NSData *data = row ? [NSJSONSerialization dataWithJSONObject:row options:0 error:nil] : nil;
          report([NSString stringWithFormat:@"videos %@ %@",fields.firstObject,
              [data base64EncodedStringWithOptions:0] ?: @"error"].UTF8String);
        });
        continue;
      }
      if (media && !strncmp(line, "permissions ", 12)) {
        line[strcspn(line, "\n")] = 0;
        NSArray<NSString *> *fields = [[NSString stringWithUTF8String:line+12] componentsSeparatedByString:@" "];
        if ((fields.count != 1 && fields.count != 2) || ![[NSUUID alloc] initWithUUIDString:fields.firstObject]) continue;
        dispatch_async(dispatch_get_main_queue(), ^{
          NSString *prefix = [@"permissions " stringByAppendingString:fields.firstObject];
          if (fields.count == 2) {
            BOOL ok = [direct revokeTemporaryPermissions:fields.lastObject];
            report([prefix stringByAppendingString:ok ? @" revoked" : @" stale"].UTF8String);
            return;
          }
          NSDictionary *snapshot = [direct temporaryPermissions];
          for (NSString *origin in snapshot[@"origins"])
            report([NSString stringWithFormat:@"%@ origin %@", prefix, origin].UTF8String);
          report([NSString stringWithFormat:@"%@ end %@", prefix, snapshot[@"grantId"] ?: @"empty"].UTF8String);
        });
        continue;
      }
      if (!strcmp(line, "revoke\n")) {
        dispatch_async(dispatch_get_main_queue(), ^{
          [direct revoke];
          [self finishHelper];
        });
        return;
      }
      if (!strcmp(line, "focus\n")) dispatch_async(dispatch_get_main_queue(), ^{
        [self->_window makeKeyAndOrderFront:nil];
        [NSApp activateIgnoringOtherApps:YES];
      });
    }
    dispatch_async(dispatch_get_main_queue(), ^{ [self finishHelper]; });
  });
}

// An outstanding consent sheet owns a JS callback. Deny it and let
// AppKit deliver the completion before tearing down the Lynx worker.
- (void)finishHelper {
  [macPage close];
  [direct close];
  NSWindow *sheet = _window.attachedSheet;
  if (sheet) [_window endSheet:sheet returnCode:NSModalResponseCancel];
  dispatch_async(dispatch_get_main_queue(), ^{ [NSApp terminate:nil]; });
}

- (void)applicationDidBecomeActive:(NSNotification *)note { [macPage foreground:YES]; }
- (void)applicationWillResignActive:(NSNotification *)note { [macPage foreground:NO]; }
- (void)windowDidBecomeKey:(NSNotification *)note {
  // User-initiated window switches do not pass through the Flutter task list.
  if (direct.available) report("media-focus");
}
- (void)windowDidMiniaturize:(NSNotification *)note {
  if (direct.available) report("media-hidden");
  [macPage foreground:NO];
}
- (void)windowDidDeminiaturize:(NSNotification *)note { [macPage foreground:YES]; }
- (void)windowWillClose:(NSNotification *)note { [macPage close]; }
- (void)windowDidResize:(NSNotification *)notification {
  if (!_view) return;
  NSSize s = _window.contentView.bounds.size;
  _view->UpdateScreenMetrics(s.width, s.height, _window.backingScaleFactor);
  _view->SetFrame(0, 0, s.width, s.height);
}

- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)app {
  return YES;
}
- (void)applicationWillTerminate:(NSNotification *)notification {
  [macPage close];
  [direct close];
  pageImages->clear();
  _view.reset();
#ifdef PHUB_SERVICE_DEMO
  phub_demo::close();
#endif
}
@end

int main(int argc, const char **argv) {
#ifdef PHUB_RIG_PROBE
  extern int rigProbe();
  if (argc == 2 && !strcmp(argv[1], "--rig-probe")) return rigProbe();
#endif
  @autoreleasepool {
    if (argc < 2 || argc > 3) return 64;
#if PHUB_APPLE_DIRECT_PREVIEW && PHUB_MAC_PINNED_HTTP
    // At packaging time, query the same restricted context as the player.
    // This command does not create a window, request consent or open a URL.
    if (argc == 3 && !strcmp(argv[1], "--media-capabilities")) {
      PHDirect *context = makeContext(NSBundle.mainBundle.resourcePath, @(argv[2]), nil, nil);
      if (!context.available) return 65;
      __block NSDictionary *features = nil;
      [context invoke:@"getVideoSupport" arguments:@[] reply:^(NSDictionary *result) {
        features = result[@"capabilities"];
      }];
      [context close];
      if (![features isKindOfClass:NSDictionary.class] || features[@"securePersistence"]) return 65;
      NSData *json = [NSJSONSerialization dataWithJSONObject:features options:NSJSONWritingSortedKeys error:nil];
      return json.length && fwrite(json.bytes, 1, json.length, stdout) == json.length ? 0 : 74;
    }
#endif
    signal(SIGPIPE, SIG_IGN);
    NSString *scope = nil;
    if (argc == 3) {
      if (strlen(argv[2]) != 64 || strspn(argv[2], "0123456789abcdef") != 64) return 64;
      scope = @(argv[2]);
    }
    NSDictionary *profile = PHProfile(@(argv[1]));
    if (profile[@"direct"]) {
#if PHUB_APPLE_DIRECT_PREVIEW && PHUB_MAC_PINNED_HTTP
      // Available only in the developer build with pinned requests.
#else
      return 64;
#endif
#if PHUB_TABLES
    } else if (profile[@"table"]) {
      if (!scope.length) return 64;
#endif
#ifdef PHUB_SERVICE_DEMO
    } else if (!strcmp(argv[1], "service-demo")) {
      if (argc != 2) return 64;
#endif
    } else if (!profile || profile[@"table"]) return 64;
    // Never forward SDK logs, model messages or account data over host pipes.
    statusPipe = fdopen(dup(STDOUT_FILENO), "w");
    if (!statusPipe || !freopen("/dev/null", "w", stdout) ||
        !freopen("/dev/null", "w", stderr)) return 70;
    [NSApplication sharedApplication];
    Runner *runner = [Runner new];
    runner.appID = @(argv[1]);
    runner.ownerScope = scope;
    NSApp.delegate = runner;
    [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
    [NSApp run];
  }
  return 0;
}
