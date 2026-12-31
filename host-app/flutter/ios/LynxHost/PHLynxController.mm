#import "../../native/apple/PHRigAccess.h"
#import "../../native/apple/PHLynxApproval.h"
#import "PHLynxController.h"
#import "../../native/apple/PHRecentProgress.h"
#import "../../native/apple/PHDirect.h"
#import "../../native/apple/PHLynxStorage.h"
#import <AVKit/AVKit.h>
#import <ImageIO/ImageIO.h>
#import <CommonCrypto/CommonDigest.h>
#import "../Runner/PHRig.h"
#import "../../native/lynx/PHGameSession.h"
#import "../../native/lynx/PHCoachPipe.h"
#import "../../native/lynx/PHGameAgent.h"

// The page holds this bridge, while the bridge only weakly references the page.
// Only a reviewed game with a verified script can obtain the local agent.
@protocol PHGameEvents <NSObject>
- (void)sendGlobalEvent:(NSString *)name withParams:(NSArray *)params;
@end

static NSDictionary *gameError(NSString *code) {
  return @{@"ok":@NO, @"error":@{@"code":code}};
}

@interface PHPageAccess : NSObject
@property(nonatomic, weak) PHLynxController *page;
@property(nonatomic, strong) PHGameAgent *agent;
@property(nonatomic, copy) NSString *storageOwner, *storageApp;
@property(nonatomic, strong) PHLynxStorage *storage;
@property(nonatomic, strong) dispatch_queue_t io;
@property(nonatomic) NSUInteger epoch;
@property(nonatomic, strong) PHGameSession *table;
@property(nonatomic, strong) PHCoachPipe *coach;
@property(nonatomic, weak) UIAlertController *prompt, *companionPrompt;
@property(nonatomic, copy) void (^pending)(NSString *);
@property(nonatomic) BOOL closed;
@property(nonatomic,strong) NSNumber *rigConsent;
@property(nonatomic,strong) NSNumber *agentConsent;
@property(nonatomic,copy) NSString *agentApp;
- (void)invoke:(NSString *)method args:(NSArray *)args reply:(PHGameAnswer)reply;
@end

@implementation PHPageAccess
- (BOOL)visible {
  PHLynxController *page = self.page;
  return !_closed && page.viewIfLoaded.window && page.navigationController.topViewController == page &&
    UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
}
- (void)answer:(NSString *)value {
  void (^callback)(NSString *) = self.pending;
  self.pending = nil;
  self.prompt = nil;
  if (callback) callback(self.visible ? value : nil);
}
- (void)ask:(NSString *)title detail:(NSString *)message options:(NSArray<NSString *> *)options
      reply:(void (^)(NSString *))reply {
  if (!self.visible || self.pending || self.page.presentedViewController) return reply(nil);
  UIAlertController *dialog = [UIAlertController alertControllerWithTitle:title message:message
      preferredStyle:UIAlertControllerStyleAlert];
  self.pending = reply;
  self.prompt = dialog;
  __weak PHPageAccess *weak = self;
  __weak UIAlertController *current = dialog;
  [dialog addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel
      handler:^(__unused UIAlertAction *action) {
        if (current && weak.prompt == current) [weak answer:nil];
      }]];
  for (NSString *label in options) {
    [dialog addAction:[UIAlertAction actionWithTitle:label style:UIAlertActionStyleDefault
        handler:^(__unused UIAlertAction *action) {
          if (current && weak.prompt == current) [weak answer:label];
        }]];
  }
  [self.page presentViewController:dialog animated:YES completion:nil];
}
- (void)pause {
  ++_epoch;
  [_storage setForeground:NO];
  [_coach revoke];
  if (_page.stopCoach) _page.stopCoach();
  [_table revoke];
  [_agent revoke];
  [self.prompt dismissViewControllerAnimated:NO completion:nil];
  [self answer:nil];
}
- (void)close {
  if (!_closed && self.page.onRigClose) self.page.onRigClose();
  _closed = YES;
  [self pause];
  [_storage close];
  _storage = nil;
  [_coach close];
  [_table close];
  [_agent close];
}
- (instancetype)initWithPage:(PHLynxController *)page owner:(NSString *)owner
                        game:(NSString *)appID release:(NSString *)releaseID {
  if (!(self = [super init])) return nil;
  _page = page;
  _agentApp = appID.copy;
  if (PHInstalledName(appID) || PHProfile(appID)[@"storage"]) {
    _storageApp = appID.copy;
    _storageOwner = owner.copy;
    _io = dispatch_queue_create("phub.ios.lynx-storage", DISPATCH_QUEUE_SERIAL);
    return self;
  }
  __weak PHPageAccess *weak = self;
  BOOL (^foreground)(void) = ^BOOL{ return weak.visible; };
  _agent = [[PHGameAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL foreground:foreground
      consent:^(NSString *op, void (^answer)(BOOL)) {
    NSString *title = [op isEqual:@"start"] ?
        [NSString stringWithFormat:@"允许%@根据本局事件和已启用的陪玩词典用系统语音陪玩？再次点击陪玩可停止。",weak.agent.companionName] :
        [op isEqual:@"authorizeSeat"] ? @"允许小皮代操作当前席位 3 分钟，最多 5 步？" :
        [op isEqual:@"act"] ? @"允许本机角色选择一次游戏操作？" : @"允许小皮根据本局场景给出一次建议？";
    if (!weak || weak.pending) return answer(NO);
    [weak ask:title detail:[([op isEqual:@"start"] ? weak.agent.companionDisclosure : @"仅使用本机模型。") stringByAppendingString:@"离开游戏或撤权时停止。"] options:@[@"允许"]
         reply:^(NSString *value) { answer(value != nil); }];
    weak.companionPrompt = weak.prompt;
  }];
  if (PHProfile(appID)[@"companion"]) {
    _agent.sendCompanion = ^(NSString *frame) {
      PHLynxController *page = weak.page;
      if (page.onCompanion) page.onCompanion(frame);
    };
    [_agent configureCompanion:owner appID:appID];
  }
  if (!PHProfile(appID)[@"table"]) {
    [_agent bindCompanionOwner:owner];
    return self;
  }
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                     inDomains:NSUserDomainMask].firstObject;
  _table = [[PHGameSession alloc] initWithRoot:root appID:appID owner:owner release:releaseID
      foreground:foreground consent:^(NSString *op, NSDictionary *summary, void (^answer)(BOOL)) {
    BOOL abort = [op isEqual:@"abort"];
    NSString *title = abort ? @"结束对局并删除进度？" :
        [op isEqual:@"resumeSession"] ? @"恢复当前对局？" : @"开始当前对局？";
    [weak ask:title detail:abort ? @"删除后无法恢复。" : [PHGameSession consentMessage:summary]
       options:abort ? @[@"结束对局"] : @[@"本局允许"] reply:^(NSString *label) { answer(label != nil); }];
  } choose:^(NSString *seat, BOOL human, NSDictionary *input, PHSessionReply reply) {
    PHPageAccess *game = weak;
    if (!game.visible) return reply(gameError(@"closed"));
    if (human) {
      NSArray *actions = input[@"actions"];
      NSArray *options = [PHGameSession actionLabels:input];
      if (!options) return reply(gameError(@"invalid_value"));
      [game ask:@"请选择本次操作" detail:@"确认后提交到当前对局。" options:options
          reply:^(NSString *label) {
        if (!label) return reply(gameError(@"cancelled"));
        NSUInteger index = [options indexOfObject:label];
        reply(@{@"ok":@YES, @"choice":@{@"actionId":actions[index][@"id"]}});
      }];
      return;
    }
    NSDictionary *persona = [PHGameSession personaForSeat:seat input:input];
    if (!persona) return reply(gameError(@"invalid_value"));
    [game.agent decideSeat:seat input:input persona:(game.table.seatStyle ?: persona) reply:reply];
  } progress:^(NSDictionary *event) {
    id<PHGameEvents> view = (id)weak.page.viewIfLoaded;
    if (!weak.visible || ![view respondsToSelector:@selector(sendGlobalEvent:withParams:)]) return;
    NSData *data = [NSJSONSerialization dataWithJSONObject:event options:0 error:nil];
    if (data) [view sendGlobalEvent:@"hostAgentProgress"
                        withParams:@[[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]]];
  }];
  _coach = [[PHCoachPipe alloc] initWithForeground:foreground validSession:^BOOL(NSString *handle, NSNumber *revision) {
    return [weak.table validHandle:handle revision:revision];
  } consent:^(void (^answer)(BOOL)) {
    PHPageAccess *game = weak;
    if (!game) return answer(NO);
    [game ask:@"开启本局实时语音陪玩？"
       detail:@"麦克风声音和公开案情将实时发送给 PHub 云端模型，可能产生费用。离开游戏或撤权时结束。"
      options:@[@"允许语音"] reply:^(NSString *value) { answer(value != nil); }];
  } send:^(NSString *frame) {
    PHLynxController *controller = weak.page;
    if (controller.onCoach) controller.onCoach(frame);
  } emit:^(NSString *name, NSString *value) {
    id<PHGameEvents> view = (id)weak.page.viewIfLoaded;
    if (weak.visible && [view respondsToSelector:@selector(sendGlobalEvent:withParams:)])
      [view sendGlobalEvent:name withParams:@[value]];
  }];
  return self;
}
- (void)invoke:(NSString *)method args:(NSArray *)args reply:(PHGameAnswer)reply {
  if (_closed) return reply(gameError(@"closed"));
  for (id value in args) if (![value isKindOfClass:NSString.class]) return reply(gameError(@"invalid_value"));
  BOOL rig = [method isEqual:@"rig"];
  if (rig || [method isEqual:@"openImageStudio"]) {
    PHLynxController *page = self.page;
    if (args.count != 1 || [args[0] lengthOfBytesUsingEncoding:NSUTF8StringEncoding] > 65536 ||
        (!(rig && [args[0] hasPrefix:@"v3:"]) && (!self.visible || !page.onStudio)))
      return reply(gameError(@"unavailable"));
    if (rig && [args[0] isEqual:@"authorizeAgent"]) {
      if (_agentConsent) return reply(@{@"ok":@YES,@"granted":_agentConsent});
      if (!page.onRig || self.pending || page.presentedViewController) return reply(gameError(@"busy"));
      __weak PHPageAccess *weak = self;
      return [self ask:PHRigPermission detail:PHRigDisclosure options:@[@"允许本次"] reply:^(NSString *value) {
        weak.agentConsent = @(value != nil);
        reply(@{@"ok":@YES,@"granted":@(value != nil)});
      }];
    }
    if (rig && [args[0] hasPrefix:@"v3:"]) {
      if (!_agentConsent.boolValue || !page.onRig) return reply(gameError(@"denied"));
      if (!self.visible) {
        if (!PHRigBackgroundOperation([[args[0] substringFromIndex:3] dataUsingEncoding:NSUTF8StringEncoding])) return reply(gameError(@"background"));
      }
      page.onRig(_agentApp,[args[0] substringFromIndex:3],^(NSString *json) {
        id data = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
        reply([data isKindOfClass:NSDictionary.class] ? data : gameError(@"runtime"));
      });
      return;
    }
    if (rig && [args[0] isEqual:@"authorize"]) {
      if (_rigConsent) return reply(@{@"ok":@YES,@"granted":_rigConsent});
      if (self.pending || self.page.presentedViewController) return reply(gameError(@"unavailable"));
      __weak PHPageAccess *weak = self;
      return [self ask:@"允许本次使用 AI 助手？" detail:@"主动运行时，任务、Skill 规则和所选照片会发送给模型，可能多次调用并扣费。照片和结果只在宿主展示。" options:@[@"允许本次"] reply:^(NSString *value) {
        weak.rigConsent = @(value != nil);
        reply(@{@"ok":@YES,@"granted":@(value != nil)});
      }];
    }
    if (rig && !_rigConsent.boolValue) return reply(gameError(@"permission_denied"));
    page.onStudio([(rig ? @"2" : @"1") stringByAppendingString:args[0]], ^(BOOL done){ reply(@{@"ok":@YES,@"completed":@(done)}); });
    return;
  }
  if ([method isEqual:@"recentProgress"]) {
    if (args.count != 1 || !PHValidRecentProgress(args[0])) return reply(gameError(@"invalid_argument"));
    PHLynxController *page = self.page;
    if (!self.visible || !page.onProgress || !page.onProgress(args[0])) return reply(gameError(@"closed"));
    return reply(@{@"ok":@YES});
  }
  if ([method isEqual:@"setNavigationBarColor"]) {
    if (args.count != 2 || ![@[@"#0B1018",@"#FFFFFF"] containsObject:[args.firstObject uppercaseString]] ||
        ![@[@"#FFFFFF",@"#000000"] containsObject:[args.lastObject uppercaseString]])
      return reply(gameError(@"invalid_value"));
    if (!self.visible) return reply(gameError(@"closed"));
    UINavigationBarAppearance *style = [UINavigationBarAppearance new];
    [style configureWithOpaqueBackground];
    style.backgroundColor = [[args.firstObject uppercaseString] isEqual:@"#0B1018"]
      ? [UIColor colorWithRed:11/255.0 green:16/255.0 blue:24/255.0 alpha:1] : UIColor.whiteColor;
    UIColor *text = [[args.lastObject uppercaseString] isEqual:@"#FFFFFF"] ? UIColor.whiteColor : UIColor.blackColor;
    style.titleTextAttributes = @{NSForegroundColorAttributeName:text};
    self.page.navigationItem.standardAppearance = style;
    self.page.navigationItem.scrollEdgeAppearance = style;
    return reply(@{@"ok":@YES});
  }
  if ([method hasPrefix:@"storage"] || [method isEqual:@"showPermissions"]) {
    if (!_storageOwner) return reply(gameError(@"not_declared"));
    if (!self.visible) return reply(gameError(@"consent_required"));
    NSUInteger epoch = _epoch;
    if ([method isEqual:@"showPermissions"]) {
      BOOL granted = _storage != nil;
      NSString *title = PHProfile(_storageApp)[@"title"] ?: self.page.title ?: @"应用";
      [self ask:[NSString stringWithFormat:granted ? @"撤销 %@ 的本地存储权限？" : @"允许 %@ 在本机保存设置？",title]
          detail:@"仅当前账号和应用可以访问。撤权后保留已保存的数据。"
          options:@[granted ? @"撤销" : @"本次允许"] reply:^(NSString *choice) {
        if (self.closed || epoch != self.epoch || !self.visible) return reply(gameError(@"closed"));
        if (choice && granted) {
          [self.storage close];
          self.storage = nil;
        } else if (choice) {
          NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                             inDomains:NSUserDomainMask].firstObject;
          self.storage = [[PHLynxStorage alloc] initWithRoot:root appID:self.storageApp owner:self.storageOwner];
        }
        reply(@{@"ok":@YES, @"declared":@{@"storage":@YES}, @"granted":@{@"storage":@(self.storage != nil)}});
      }];
      return;
    }
    PHLynxStorage *store = _storage;
    if (!store) return reply(gameError(@"consent_required"));
    dispatch_async(_io, ^{
      NSDictionary *value = [store invoke:method arguments:args];
      dispatch_async(dispatch_get_main_queue(), ^{
        reply(self.visible && self.storage == store && epoch == self.epoch ? value : gameError(@"closed"));
      });
    });
    return;
  }
  if (!_agent) return reply(gameError(@"unavailable"));
  if (!_table) return [_agent invoke:method arguments:args reply:reply];
  if (![method isEqual:@"agentSession"] || args.count != 2) return reply(gameError(@"unavailable"));
  NSString *op = args.firstObject;
  if ([op hasSuffix:@"LiveCoach"]) {
    if (!_page.onCoach) return reply(gameError(@"unavailable"));
    return [_coach invoke:op request:args.lastObject reply:reply];
  }
  [_table invoke:op request:args.lastObject reply:^(NSDictionary *result) {
    if ([result[@"ok"] boolValue] && [@[@"pause",@"finish",@"abort"] containsObject:op]) {
      [self.coach revoke];
      if (self.page.stopCoach) self.page.stopCoach();
      [self.agent revoke];
    }
    reply(result);
  }];
}
@end



#if PHUB_APPLE_DIRECT_PREVIEW
#define PH_HAS_LYNX 1
#import "../../native/apple/PHDanmakuView.h"
#import <Lynx/LynxModule.h>
#import <Lynx/LynxView.h>
#import <Lynx/LynxViewClient.h>

@interface PHLynxController () <LynxViewLifecycle>
@end
#import <Lynx/LynxConfig.h>
#import <Lynx/LynxViewBuilder.h>
#import <Lynx/LynxUI.h>
#import <Lynx/LynxEvent.h>
#import <Lynx/LynxEventEmitter.h>
#import <Lynx/LynxPropsProcessor.h>
#import <Lynx/LynxUIMethodProcessor.h>

// Keep network bytes in the page that obtained consent. The JS image API
// returns opaque handles only. Bundled icons and the login QR are inline PNGs.
static UIImage *PHCover(NSData *data, NSUInteger *width, NSUInteger *height) {
  if (!data.length || data.length > 1024*1024) return nil;
  CGImageSourceRef source = CGImageSourceCreateWithData((__bridge CFDataRef)data, nullptr);
  if (!source) return nil;
  NSString *type = (__bridge NSString *)CGImageSourceGetType(source);
  BOOL accepted = [@[@"public.jpeg",@"public.png",@"org.webmproject.webp"] containsObject:type ?: @""];
  NSDictionary *info = accepted && CGImageSourceGetCount(source) == 1 ?
      CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source,0,nullptr)) : nil;
  NSUInteger w = [info[(__bridge NSString *)kCGImagePropertyPixelWidth] unsignedIntegerValue];
  NSUInteger h = [info[(__bridge NSString *)kCGImagePropertyPixelHeight] unsignedIntegerValue];
  if (width) *width = w;
  if (height) *height = h;
  UIImage *image = nil;
  if (w && h && w <= 4096 && h <= 4096 && w*h <= 4194304) {
    NSDictionary *options = @{(__bridge NSString *)kCGImageSourceCreateThumbnailFromImageAlways:@YES,
        (__bridge NSString *)kCGImageSourceThumbnailMaxPixelSize:@640,
        (__bridge NSString *)kCGImageSourceCreateThumbnailWithTransform:@YES};
    CGImageRef thumbnail = CGImageSourceCreateThumbnailAtIndex(source,0,(__bridge CFDictionaryRef)options);
    if (thumbnail) {
      image = [UIImage imageWithCGImage:thumbnail];
      CGImageRelease(thumbnail);
    }
  }
  CFRelease(source);
  return image;
}

@interface PHMediaPage : PHDirect
@property(nonatomic, copy) NSString *imageScope;
@property(nonatomic, strong) NSMutableDictionary<NSString *,UIImage *> *images;
@property(nonatomic, weak) UIViewController *fullScreenPlayer;
@end
@implementation PHMediaPage
- (void)invalidateImages:(NSNotification *)note {
  (void)note;
  [_images removeAllObjects];
  _fullScreenPlayer = nil;
}
@end

@interface PHCoverView : LynxUI<UIImageView *>
@end
@implementation PHCoverView
- (UIImageView *)createView {
  UIImageView *image = [UIImageView new];
  image.clipsToBounds = YES;
  image.contentMode = UIViewContentModeScaleAspectFit;
  return image;
}
- (void)invalidateImage:(NSNotification *)note {
  (void)note;
  self.view.image = nil;
}
LYNX_PROP_SETTER("mode", setMode, NSString *) {
  self.view.contentMode = !requestReset && [value isEqual:@"aspectFill"] ?
      UIViewContentModeScaleAspectFill : UIViewContentModeScaleAspectFit;
}
LYNX_PROP_SETTER("src", setSource, NSString *) {
  self.view.image = nil;
  [NSNotificationCenter.defaultCenter removeObserver:self name:@"PHDirectInvalidated" object:nil];
  if (!requestReset && [value isKindOfClass:NSString.class]) {
    NSString *prefix = @"data:image/png;base64,";
    if ([value hasPrefix:prefix] && value.length <= 2*1024*1024) {
      NSData *bytes = [[NSData alloc] initWithBase64EncodedString:[value substringFromIndex:prefix.length] options:0];
      self.view.image = PHCover(bytes,nullptr,nullptr);
    } else if ([value hasPrefix:@"phub-image://"]) {
      PHMediaPage *page = self.context.lynxModuleExtraData;
      if ([page isKindOfClass:PHMediaPage.class]) {
        self.view.image = page.images[value];
        [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(invalidateImage:)
            name:@"PHDirectInvalidated" object:page];
      }
    }
  }
}
@end

#if DEBUG && PHUB_SERVICE_DEMO
#import "../../native/services/demo.h"

// No MiniAppHost on the example page. The bridge belongs to the verified
// template and is retired on its serial queue after the last native call.
@interface PHExamplePage : NSObject
@property(nonatomic) void *handle;
@property(nonatomic, strong) dispatch_queue_t queue;
@property(nonatomic, weak) PHLynxController *controller;
@property(nonatomic) BOOL retired;
- (void)retire;
@end
@implementation PHExamplePage
- (void)retire {
  if (_retired) return;
  _retired = YES;
  dispatch_async(_queue, ^{
    phub_demo_free(self.handle);
    self.handle = nullptr;
  });
}
- (void)dealloc { phub_demo_free(_handle); }
@end

@interface PHExampleModule : NSObject<LynxModule>
@property(nonatomic, strong) PHExamplePage *page;
@end
@implementation PHExampleModule
+ (NSString *)name { return @"MiniAppService"; }
+ (NSDictionary *)methodLookup {
  return @{@"servicesOpen":@"open:reply:", @"servicesInvoke":@"invoke:reply:",
           @"servicesClose":@"close:reply:", @"servicesGetInstallation":@"installation:reply:"};
}
- (instancetype)initWithParam:(id)param {
  if ((self = [super init])) _page = param[@"example"];
  return self;
}
- (void)open:(NSString *)value reply:(LynxCallbackBlock)cb { [self run:0 value:value reply:cb]; }
- (void)invoke:(NSString *)value reply:(LynxCallbackBlock)cb { [self run:1 value:value reply:cb]; }
- (void)close:(NSString *)value reply:(LynxCallbackBlock)cb { [self run:2 value:value reply:cb]; }
- (void)installation:(NSString *)value reply:(LynxCallbackBlock)cb { [self run:3 value:value reply:cb]; }
- (void)run:(uint32_t)op value:(NSString *)value reply:(LynxCallbackBlock)cb {
  PHExamplePage *page = _page;
  if (!page) return;
  NSData *data = [value isKindOfClass:NSString.class] && value.length <= 65536 ?
    [value dataUsingEncoding:NSUTF8StringEncoding] : nil;
  dispatch_async(dispatch_get_main_queue(), ^{
    if (page.retired || !page.controller.viewIfLoaded.window) return;
    dispatch_async(page.queue, ^{
      uint8_t bytes[4096];
      size_t size = phub_demo_dispatch(page.handle,op,(const uint8_t *)data.bytes,data.length,bytes,sizeof(bytes));
      NSString *response = size ? [[NSString alloc] initWithBytes:bytes length:size encoding:NSUTF8StringEncoding] :
        @"{\"ok\":false,\"error\":{\"code\":\"permission_denied\",\"message\":\"Local service denied\"}}";
      dispatch_async(dispatch_get_main_queue(), ^{
        if (!page.retired && page.controller.viewIfLoaded.window) cb(response);
      });
    });
  });
}
@end
#endif

@interface PHMiniAppHost : NSObject<LynxModule>
@property(nonatomic, strong) PHDirect *context;
@property(nonatomic, strong) PHPageAccess *game;
@end
@implementation PHMiniAppHost
+ (NSString *)name { return @"MiniAppHost"; }
+ (NSDictionary *)methodLookup {
  return @{
    @"rig":@"rig:reply:",
    @"openImageStudio":@"openImageStudio:reply:",
    @"recentProgress":@"recentProgress:reply:",
    @"agentPlay":@"agentPlay:reply:",
    @"agentCompanion":@"agentCompanion:data:reply:",
    @"agentSession":@"agentSession:data:reply:",
    @"gameIntro":@"gameIntro:reply:",
    @"setNavigationBarColor":@"setNavigationBarColor:front:reply:",
    @"showPermissions":@"showPermissions:",
    @"storageSet":@"storageSet:value:reply:",
    @"storageRemove":@"storageRemove:reply:",
    @"storageInfo":@"storageInfo:",
    @"storageClear":@"storageClear:",
    @"storageGet":@"storageGet:reply:",
    @"pageCapability":@"pageCapability:data:reply:",
    @"prepareImage":@"prepareImage:options:reply:",
    @"releaseImage":@"releaseImage:reply:",
    @"getNetworkSupport":@"getNetworkSupport:",
    @"getVideoSupport":@"getVideoSupport:",
    @"createNetworkSession":@"createNetworkSession:options:reply:",
    @"request":@"request:reply:",
    @"requestWithOptions":@"requestWithOptions:options:reply:",
    @"authorizeService":@"authorizeService:reply:",
    @"cancelRequest":@"cancelRequest:reply:",
    @"clearNetworkSession":@"clearNetworkSession:reply:"
  };
}
- (instancetype)initWithParam:(id)param {
  if ((self = [super init])) {
    _context = param[@"direct"];
    _game = param[@"game"];
  }
  return self;
}
- (void)send:(NSString *)op data:(NSArray *)values reply:(LynxCallbackBlock)callback {
  dispatch_async(dispatch_get_main_queue(), ^{
    [self.context invoke:op arguments:values reply:^(NSDictionary *value) {
      NSData *data = [NSJSONSerialization dataWithJSONObject:value options:0 error:nil];
      callback([[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]);
    }];
  });
}
- (void)pageCall:(NSString *)method values:(NSArray *)args callback:(LynxCallbackBlock)cb {
  dispatch_async(dispatch_get_main_queue(), ^{
    PHGameAnswer send = ^(NSDictionary *value) {
      NSData *data = [NSJSONSerialization dataWithJSONObject:value options:0 error:nil];
      cb([[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]);
    };
    if (!self.game) return send(gameError(@"unavailable"));
    [self.game invoke:method args:args reply:send];
  });
}
- (void)rig:(NSString *)value reply:(LynxCallbackBlock)cb {
  [self pageCall:@"rig" values:@[value ?: @""] callback:cb];
}
- (void)openImageStudio:(NSString *)value reply:(LynxCallbackBlock)cb {
  [self pageCall:@"openImageStudio" values:@[value ?: @""] callback:cb];
}
- (void)recentProgress:(NSString *)value reply:(LynxCallbackBlock)cb {
  [self pageCall:@"recentProgress" values:@[value ?: @""] callback:cb];
}
- (void)agentPlay:(NSString *)raw reply:(LynxCallbackBlock)cb {
  [self pageCall:@"agentPlay" values:@[raw ?: @""] callback:cb];
}
- (void)agentCompanion:(NSString *)op data:(NSString *)raw reply:(LynxCallbackBlock)cb {
  [self pageCall:@"agentCompanion" values:@[op ?: @"", raw ?: @""] callback:cb];
}
- (void)agentSession:(NSString *)op data:(NSString *)raw reply:(LynxCallbackBlock)cb {
  [self pageCall:@"agentSession" values:@[op ?: @"", raw ?: @""] callback:cb];
}
- (void)gameIntro:(NSString *)info reply:(LynxCallbackBlock)cb {
  (void)info;
  cb(@"off");
}
- (void)setNavigationBarColor:(NSString *)color front:(NSString *)front reply:(LynxCallbackBlock)cb {
  [self pageCall:@"setNavigationBarColor" values:@[color ?: @"", front ?: @""] callback:cb];
}
- (void)showPermissions:(LynxCallbackBlock)cb {
  [self pageCall:@"showPermissions" values:@[] callback:cb];
}
- (void)storageGet:(NSString *)key reply:(LynxCallbackBlock)cb {
  [self pageCall:@"storageGet" values:@[key ?: @""] callback:cb];
}
- (void)storageSet:(NSString *)key value:(NSString *)value reply:(LynxCallbackBlock)cb {
  if (!value) return cb(@"{\"ok\":false,\"error\":{\"code\":\"invalid_value\"}}");
  [self pageCall:@"storageSet" values:@[key ?: @"",value] callback:cb];
}
- (void)storageRemove:(NSString *)key reply:(LynxCallbackBlock)cb {
  [self pageCall:@"storageRemove" values:@[key ?: @""] callback:cb];
}
- (void)storageInfo:(LynxCallbackBlock)cb {
  [self pageCall:@"storageInfo" values:@[] callback:cb];
}
- (void)storageClear:(LynxCallbackBlock)cb {
  [self pageCall:@"storageClear" values:@[] callback:cb];
}
- (void)pageCapability:(NSString *)op data:(NSString *)raw reply:(LynxCallbackBlock)cb {
  if ([self.context isKindOfClass:PHMediaPage.class]) {
    dispatch_async(dispatch_get_main_queue(), ^{
      NSDictionary *result = [PHDirectPlayer page:self.context operation:op json:raw];
      NSData *bytes = [NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
      cb([[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding]);
    });
    return;
  }
  cb([op isEqualToString:@"register"] ? @"{\"ok\":true,\"active\":false}" :
      @"{\"ok\":false,\"error\":{\"code\":\"unavailable\"}}");
}
- (void)prepareImage:(NSString *)url options:(NSString *)options reply:(LynxCallbackBlock)cb {
  dispatch_async(dispatch_get_main_queue(), ^{
    NSString *failure = @"{\"ok\":false,\"error\":{\"code\":\"unavailable\"}}";
    PHMediaPage *page = (PHMediaPage *)self.context;
    if (![page isKindOfClass:PHMediaPage.class] || !self.game.visible ||
        ![options isEqual:@"{}"] || ![url isKindOfClass:NSString.class] || url.length > 8192) return cb(failure);
    [page readImage:url reply:^(NSData *data, NSHTTPURLResponse *response) {
      if (response.statusCode != 200 || !self.game.visible || page.images.count >= 64) return cb(failure);
      NSUInteger w = 0, h = 0;
      UIImage *image = PHCover(data,&w,&h);
      if (!image) return cb(failure);
      NSString *key = [NSString stringWithFormat:@"phub-image://%@/%@",page.imageScope,NSUUID.UUID.UUIDString.lowercaseString];
      page.images[key] = image;
      NSDictionary *result = @{@"ok":@YES,@"src":key,@"width":@(w),@"height":@(h),@"byteLength":@(data.length)};
      cb([[NSString alloc] initWithData:[NSJSONSerialization dataWithJSONObject:result options:0 error:nil]
                                encoding:NSUTF8StringEncoding]);
    }];
  });
}
- (void)releaseImage:(NSString *)key reply:(LynxCallbackBlock)cb {
  dispatch_async(dispatch_get_main_queue(), ^{
    PHMediaPage *page = (PHMediaPage *)self.context;
    if ([page isKindOfClass:PHMediaPage.class] && [key isKindOfClass:NSString.class]) [page.images removeObjectForKey:key];
    cb(@"{\"ok\":true}");
  });
}
- (void)getNetworkSupport:(LynxCallbackBlock)cb { [self send:@"getNetworkSupport" data:@[] reply:cb]; }
- (void)getVideoSupport:(LynxCallbackBlock)cb { [self send:@"getVideoSupport" data:@[] reply:cb]; }
- (void)createNetworkSession:(NSString *)url options:(NSString *)raw reply:(LynxCallbackBlock)cb {
  [self send:@"createNetworkSession" data:@[url ?: @"",raw ?: @""] reply:cb];
}
- (void)request:(NSString *)url reply:(LynxCallbackBlock)cb { [self send:@"request" data:@[url ?: @""] reply:cb]; }
- (void)requestWithOptions:(NSString *)url options:(NSString *)raw reply:(LynxCallbackBlock)cb {
  [self send:@"requestWithOptions" data:@[url ?: @"",raw ?: @""] reply:cb];
}
- (void)authorizeService:(NSString *)url reply:(LynxCallbackBlock)cb {
  [self send:@"authorizeService" data:@[url ?: @""] reply:cb];
}
- (void)cancelRequest:(NSString *)token reply:(LynxCallbackBlock)cb {
  [self send:@"cancelRequest" data:@[token ?: @""] reply:cb];
}
- (void)clearNetworkSession:(NSString *)token reply:(LynxCallbackBlock)cb {
  [self send:@"clearNetworkSession" data:@[token ?: @""] reply:cb];
}
@end

@interface PHVideo : LynxUI<UIView *> <AVPlayerViewControllerDelegate>
@end
@implementation PHVideo {
  PHDirectPlayer *_video;
  AVPlayerViewController *_controller;
  NSString *_primary, *_sources, *_tracks, *_playbackID, *_menu, *_danmakuJSON;
  NSString *_pendingKey, *_pendingKid;
  BOOL _keySet, _kidSet, _licensed, _analysis, _analysisChanged;
  BOOL _hlsHint, _changed, _unmuted, _menuChanged, _danmakuChanged;
  UIButton *_qualityButton;
  NSArray *_options;
  PHDanmakuView *_danmaku;
  NSUInteger _menuRevision;
  __weak PHMediaPage *_mediaPage;
  __weak UIViewController *_fullScreenPlayer;
}
- (UIView *)createView {
  UIView *host = [UIView new];
  _controller = [AVPlayerViewController new];
  _controller.delegate = self;
  [_controller addObserver:self forKeyPath:@"readyForDisplay" options:0 context:nullptr];
  _controller.view.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  _controller.view.frame = host.bounds;
  [host addSubview:_controller.view];
  _qualityButton = [UIButton buttonWithType:UIButtonTypeSystem];
  _qualityButton.hidden = YES;
  _qualityButton.translatesAutoresizingMaskIntoConstraints = NO;
  _qualityButton.tintColor = UIColor.whiteColor;
  _qualityButton.backgroundColor = [UIColor.blackColor colorWithAlphaComponent:0.65];
  _qualityButton.layer.cornerRadius = 12;
  _qualityButton.titleLabel.lineBreakMode = NSLineBreakByTruncatingTail;
  _qualityButton.showsMenuAsPrimaryAction = YES;
  _danmaku = [[PHDanmakuView alloc] initWithFrame:_controller.view.bounds];
  [self mountVideoControls:_controller.view];
  return host;
}
- (void)mountVideoControls:(UIView *)host {
  if (!host) return;
  [_danmaku removeFromSuperview];
  [_qualityButton removeFromSuperview];
  _danmaku.frame = host.bounds;
  [host addSubview:_danmaku];
  [host addSubview:_qualityButton];
  [NSLayoutConstraint activateConstraints:@[
    [_qualityButton.centerXAnchor constraintEqualToAnchor:host.safeAreaLayoutGuide.centerXAnchor],
    [_qualityButton.topAnchor constraintEqualToAnchor:host.safeAreaLayoutGuide.topAnchor constant:6],
    [_qualityButton.widthAnchor constraintLessThanOrEqualToConstant:170],
    [_qualityButton.widthAnchor constraintGreaterThanOrEqualToConstant:110],
    [_qualityButton.heightAnchor constraintEqualToConstant:44],
  ]];
}
// Embedded AVKit can present a different fullscreen controller and window.
// Place both overlays on the actual destination, including cancelled transitions.
- (void)setFullScreenHost:(UIViewController *)host {
  if (host || _mediaPage.fullScreenPlayer == _fullScreenPlayer) _mediaPage.fullScreenPlayer = host;
  _fullScreenPlayer = host;
}
- (void)transitionControls:(id<UIViewControllerTransitionCoordinator>)coordinator entering:(BOOL)entering {
  __weak PHVideo *weak = self;
  [coordinator animateAlongsideTransition:nil completion:^(id<UIViewControllerTransitionCoordinatorContext> context) {
    PHVideo *strong = weak;
    if (!strong) return;
    UIViewController *fullScreen = nil;
    if (entering != context.isCancelled) {
      UITransitionContextViewControllerKey key = entering ? UITransitionContextToViewControllerKey : UITransitionContextFromViewControllerKey;
      fullScreen = [context viewControllerForKey:key];
    }
    [strong setFullScreenHost:fullScreen];
    [strong mountVideoControls:fullScreen.view ?: strong->_controller.view];
  }];
}
- (void)playerViewController:(AVPlayerViewController *)playerViewController
    willBeginFullScreenPresentationWithAnimationCoordinator:(id<UIViewControllerTransitionCoordinator>)coordinator {
  (void)playerViewController;
  [self transitionControls:coordinator entering:YES];
}
- (void)playerViewController:(AVPlayerViewController *)playerViewController
    willEndFullScreenPresentationWithAnimationCoordinator:(id<UIViewControllerTransitionCoordinator>)coordinator {
  (void)playerViewController;
  [self transitionControls:coordinator entering:NO];
}
- (void)onNodeRemoved {
  [self setFullScreenHost:nil];
  [_video close];
  [super onNodeRemoved];
}
- (void)onNodeReady {
  [super onNodeReady];
  UIResponder *owner = self.view;
  while (owner && ![owner isKindOfClass:UIViewController.class]) owner = owner.nextResponder;
  if (owner && !_controller.parentViewController) {
    [(UIViewController *)owner addChildViewController:_controller];
    [_controller didMoveToParentViewController:(UIViewController *)owner];
  }
}
LYNX_PROP_SETTER("src", setSource, NSString *) {
  if (requestReset || ![_primary isEqual:value]) _licensed = NO;
  _primary = requestReset ? nil : [value copy];
  _changed = YES;
}
LYNX_PROP_SETTER("cenc-key", setContentKey, NSString *) {
  _pendingKey = requestReset ? nil : [value copy];
  _keySet = _pendingKey != nil;
  _changed = YES;
}
LYNX_PROP_SETTER("cenc-kid", setContentKid, NSString *) {
  _pendingKid = requestReset ? nil : [value copy];
  _kidSet = _pendingKid != nil;
  _changed = YES;
}
LYNX_PROP_SETTER("audio-analysis", setAudioAnalysis, BOOL) {
  _analysis = !requestReset && value;
  _analysisChanged = YES;
}
LYNX_PROP_SETTER("media-type", setMediaType, NSString *) {
  BOOL next=!requestReset && [value isEqual:@"hls"];
  if (_hlsHint!=next) { _hlsHint=next; _changed=YES; }
}
LYNX_PROP_SETTER("media-sources", setSources, NSString *) { _sources = requestReset ? nil : [value copy]; _changed = YES; }
LYNX_PROP_SETTER("media-tracks", setTracks, NSString *) { _tracks = requestReset ? nil : [value copy]; _changed = YES; }
LYNX_PROP_SETTER("playback-id", setPlaybackID, NSString *) { _playbackID = requestReset ? nil : [value copy]; _changed = YES; }
LYNX_PROP_SETTER("danmaku", setDanmaku, NSString *) {
  _danmakuJSON = requestReset ? nil : [value copy];
  _danmakuChanged = YES;
}
LYNX_PROP_SETTER("quality-menu", setQualityMenu, NSString *) {
  _menu = requestReset ? nil : [value copy];
  _menuChanged = YES;
}
LYNX_PROP_SETTER("controls", setControls, BOOL) {
  _controller.showsPlaybackControls = requestReset || value;
  _qualityButton.hidden = !_controller.showsPlaybackControls || _options.count < 2;
}
- (void)displayQualities:(NSArray *)options current:(NSString *)current {
  _options = options;
  _qualityButton.hidden = !_controller.showsPlaybackControls || options.count < 2;
  NSUInteger revision = ++_menuRevision;
  NSMutableArray *choices = [NSMutableArray array];
  __weak PHVideo *weak = self;
  for (NSDictionary *item in options) {
    NSString *key = item[@"id"];
    UIAction *choice = [UIAction actionWithTitle:item[@"label"] image:nil identifier:nil
        handler:^(__unused UIAction *action) {
          PHVideo *strong = weak;
          if (strong && strong->_menuRevision == revision) [strong->_video selectQuality:key reply:nil];
        }];
    if ([key isEqual:current]) {
      choice.state = UIMenuElementStateOn;
      [_qualityButton setTitle:[NSString stringWithFormat:@"清晰度 %@ ▾",item[@"label"]] forState:UIControlStateNormal];
      _qualityButton.accessibilityLabel = [@"清晰度 " stringByAppendingString:item[@"label"]];
    }
    [choices addObject:choice];
  }
  _qualityButton.menu = options.count >= 2 ? [UIMenu menuWithTitle:@"清晰度" children:choices] : nil;
}
LYNX_PROP_SETTER("muted", setMuted, BOOL) {
  _unmuted = !requestReset && !value;
  _controller.player.muted = !_unmuted;
}
- (void)observeValueForKeyPath:(NSString *)key ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
  if (object == _controller && [key isEqual:@"readyForDisplay"]) {
    if (_controller.readyForDisplay) [self.context.eventEmitter dispatchCustomEvent:[[LynxDetailEvent alloc]
        initWithName:@"firstframe" targetSign:self.sign detail:@{}]];
  } else [super observeValueForKeyPath:key ofObject:object change:change context:context];
}
- (void)propsDidUpdate {
  [super propsDidUpdate];
  if (!_changed && !_menuChanged && !_danmakuChanged && !_analysisChanged) return;
  BOOL reload = _changed, menu = _menuChanged, comments = _danmakuChanged;
  _changed = _menuChanged = _danmakuChanged = _analysisChanged = NO;
  NSString *key = _pendingKey, *kid = _pendingKid;
  _pendingKey = _pendingKid = nil;
  _licensed = _licensed || _keySet || _kidSet;
  PHDirect *context = self.context.lynxModuleExtraData;
  if (![context isKindOfClass:PHDirect.class] || !context.available) return;
  if (!_video) {
    if ([context isKindOfClass:PHMediaPage.class]) _mediaPage = (PHMediaPage *)context;
    _video = [[PHDirectPlayer alloc] initWithContext:context];
    _controller.player = _video.player;
    _video.player.muted = !_unmuted;
    __weak PHVideo *weak = self;
    _video.onDanmaku = ^(AVPlayerItem *item, NSArray *rows) {
      PHVideo *strong = weak;
      if (strong) [strong->_danmaku displayItem:item rows:rows];
    };
    _video.onEnded = ^(NSDictionary *detail) {
      PHVideo *strong = weak;
      if (strong) [strong.context.eventEmitter dispatchCustomEvent:[[LynxDetailEvent alloc]
          initWithName:@"ended" targetSign:strong.sign detail:detail]];
    };
    _video.onQualityMenu = ^(NSArray *options, NSString *current) {
      [weak displayQualities:options current:current];
    };
    _video.onQualityEvent = ^(NSString *event, NSDictionary *detail) {
      PHVideo *strong = weak;
      if (strong) [strong.context.eventEmitter dispatchCustomEvent:[[LynxDetailEvent alloc]
          initWithName:event targetSign:strong.sign detail:detail]];
    };
    _video.onTimeUpdate = ^(double current,double duration) {
      PHVideo *strong = weak;
      if (strong) [strong.context.eventEmitter dispatchCustomEvent:[[LynxDetailEvent alloc]
          initWithName:@"timeupdate" targetSign:strong.sign
          detail:@{@"current":@(current),@"duration":@(duration)}]];
    };
    _video.onFailure = ^{
      PHVideo *strong = weak;
      if (strong) [strong.context.eventEmitter dispatchCustomEvent:[[LynxDetailEvent alloc]
          initWithName:@"error" targetSign:strong.sign detail:@{@"code":@"video_error"}]];
    };
  }
  if (!_primary.length) { [_video close]; return; }
  if (_licensed && (_analysis || (_menu && !_playbackID.length) || (reload && (!key || !kid)))) {
    [_video rejectSource];
    return;
  }
  _video.hlsHint=_hlsHint;
  if (reload) [_video load:_primary sources:_sources tracks:_tracks playbackID:_playbackID cencKey:key cencKid:kid];
  if (reload || menu) [_video updateQualityMenu:_menu];
  if (comments) [_video updateDanmaku:_danmakuJSON];
  _danmakuJSON = nil;
}
LYNX_UI_METHOD(quality) {
  if (!_video) { callback(kUIMethodSuccess,@{@"success":@NO,@"errorCode":@"unavailable"}); return; }
  [_video quality:params[@"request"] reply:^(NSDictionary *value) {
    callback(kUIMethodSuccess,value);
  }];
}
LYNX_UI_METHOD(play) { (void)params; [_video play]; callback(kUIMethodSuccess,@{@"success":@YES}); }
LYNX_UI_METHOD(pause) { (void)params; [_video pause]; callback(kUIMethodSuccess,@{@"success":@YES}); }
LYNX_UI_METHOD(stop) {
  (void)params;
  [_video stop];
  callback(kUIMethodSuccess,@{@"success":@YES});
}
LYNX_UI_METHOD(seek) {
  id value = params[@"position"];
  if (![value isKindOfClass:NSNumber.class] || !isfinite([value doubleValue]) || [value doubleValue]<0) {
    callback(kUIMethodParamInvalid,nil); return;
  }
  [_video seek:CMTimeMakeWithSeconds([value doubleValue],600)];
  callback(kUIMethodSuccess,@{@"success":@YES});
}
- (void)dealloc {
  [self setFullScreenHost:nil];
  [_video close];
  [_controller removeObserver:self forKeyPath:@"readyForDisplay"];
  [_qualityButton removeFromSuperview];
  [_danmaku removeFromSuperview];
  [_controller willMoveToParentViewController:nil];
  [_controller.view removeFromSuperview];
  [_controller removeFromParentViewController];
}
@end
#else
#define PH_HAS_LYNX 0
#endif

@implementation PHLynxController {
  NSData *_data;
  PHDirect *_direct;
  PHPageAccess *_game;
#if PH_HAS_LYNX
  BOOL _resume, _rendered;
#if DEBUG && PHUB_SERVICE_DEMO
  PHExamplePage *_example;
#endif
#endif
}
+ (BOOL)hasLynx { return PH_HAS_LYNX; }
+ (instancetype)localBundle:(NSData *)data declaration:(NSString *)json owner:(NSString *)owner project:(NSString *)project {
  NSDictionary *manifest = PHInstalledManifest(json);
  NSString *identity = PHInstalledID(data);
  if (!identity || !manifest || owner.length != 64) return nil;
  if (project.length) identity = [@"market-" stringByAppendingString:project];
  if (!PHInstalledName(identity)) return nil;
  return [[self alloc] initWithTemplate:data manifest:manifest account:owner appID:identity
      hosts:[NSSet setWithArray:manifest[@"networkHosts"] ?: @[]] preview:YES];
}
+ (BOOL)hasServiceDemo {
#if PH_HAS_LYNX && DEBUG && PHUB_SERVICE_DEMO
  return YES;
#else
  return NO;
#endif
}
+ (PHLynxController *)serviceDemoWithBinding:(NSData *)binding {
#if PH_HAS_LYNX && DEBUG && PHUB_SERVICE_DEMO
  size_t size = 0;
  const uint8_t *bytes = phub_demo_template(&size);
  if (!bytes || !size) return nil;
  PHLynxController *page = [[self alloc] initWithTemplate:[NSData dataWithBytes:bytes length:size]
      manifest:@{} account:@"" appID:@"service-demo" hosts:[NSSet set] preview:NO];
  if (!page) return nil;
  page->_example = [PHExamplePage new];
  page->_example.queue = dispatch_queue_create("phub.example.service", DISPATCH_QUEUE_SERIAL);
  page->_example.controller = page;
  page->_example.handle = phub_demo_bind((const uint8_t *)page->_data.bytes, page->_data.length,
      (const uint8_t *)binding.bytes, binding.length);
  if (!page->_example.handle) return nil;
  return page;
#else
  return nil;
#endif
}
+ (NSDictionary *)mediaFeatures { return [PHDirect capabilitiesWithGroups:YES memoryOnly:YES]; }
- (instancetype)initWithTemplate:(NSData *)data manifest:(NSDictionary *)manifest
                         account:(NSString *)account appID:(NSString *)appID hosts:(NSSet *)hosts preview:(BOOL)preview {
  if (!PH_HAS_LYNX || !data.length || !(self = [super initWithNibName:nil bundle:nil])) return nil;
  _data = [data copy];
  NSDictionary *profile = PHProfile(appID);
  BOOL media = [profile[@"direct"] boolValue];
  if (PHInstalledName(appID)) {
    if (!preview || ([appID hasPrefix:@"local-"] && ![PHInstalledID(data) isEqual:appID]) || profile ||
        ![hosts isEqualToSet:[NSSet setWithArray:manifest[@"networkHosts"] ?: @[]]]) return nil;
    media = hosts.count > 0 || ([manifest[@"mediaDomains"] isKindOfClass:NSArray.class] && [manifest[@"mediaDomains"] count]);
    if (manifest[@"storage"] == (__bridge id)kCFBooleanTrue)
      _game = [[PHPageAccess alloc] initWithPage:self owner:account game:appID release:appID];
  } else if (profile) {
    NSString *releaseID = profile[@"bundle"];
    if (!PHMatchesDigest(_data,releaseID)) {
      NSData *replacement = PHUnpackApprovedScript(_data,profile);
      if (!replacement) return nil;
      _data = replacement;
      releaseID = PHApprovalHash(_data);
    }
    if (profile[@"manifest"]) {
      NSString *root = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"PHubApps"];
      if (![PHReviewedManifest(root,appID) isEqual:manifest]) return nil;
    } else if (manifest.count) return nil;
    if (media && (!preview || !hosts.count ||
        ![hosts isEqualToSet:[NSSet setWithArray:manifest[@"networkHosts"]]])) return nil;
    if (!media && hosts.count) return nil;
    if (profile[@"table"] && !PHHasVision()) return nil;
    if (profile[@"storage"] || PHHasVision() || (profile[@"companion"] && PHHasRig()))
      _game = [[PHPageAccess alloc] initWithPage:self owner:account game:appID release:releaseID];
  } else if (![appID isEqual:@"service-demo"] || hosts.count || manifest.count) return nil;
  __weak PHLynxController *weak = self;
  Class directClass = PHDirect.class;
#if PH_HAS_LYNX
  if (media) directClass = PHMediaPage.class;
#endif
  _direct = [[directClass alloc] initWithOwner:account appID:appID preview:preview
      manifest:manifest hosts:hosts consent:^(NSArray *origins,BOOL persist,void (^answer)(BOOL)) {
    PHLynxController *page = weak;
    UIViewController *owner = page;
#if PH_HAS_LYNX
    // AVKit may cover the embedded view. Only the active player of this
    // exact page may host its normal origin prompt in that case.
    if (page && [page->_direct isKindOfClass:PHMediaPage.class]) {
      UIViewController *player = ((PHMediaPage *)page->_direct).fullScreenPlayer;
      if (player && player == page.presentedViewController && player.viewIfLoaded.window.isKeyWindow)
        owner = player;
    }
#endif
    if (!owner.viewIfLoaded.window || owner.presentedViewController || owner.isBeingDismissed) { answer(NO); return; }
    NSString *message = [NSString stringWithFormat:@"%@\n%@", [origins componentsJoinedByString:@"\n"],
      persist ? @"允许将登录状态保存到本机钥匙串" : @"仅本次使用"];
    UIAlertController *alert = [UIAlertController alertControllerWithTitle:
        [NSString stringWithFormat:@"%@ 请求访问以下来源",appID] message:message preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel
        handler:^(__unused UIAlertAction *action) { answer(NO); }]];
    [alert addAction:[UIAlertAction actionWithTitle:@"允许" style:UIAlertActionStyleDefault
        handler:^(__unused UIAlertAction *action) { answer(YES); }]];
    [owner presentViewController:alert animated:YES completion:nil];
  }];
  if (preview) [_direct restrictToMemory];
  if (media && !_direct.available) return nil;
#if PH_HAS_LYNX
  if (media) {
    PHMediaPage *page = (PHMediaPage *)_direct;
    page.imageScope = NSUUID.UUID.UUIDString.lowercaseString;
    page.images = [NSMutableDictionary dictionary];
    [NSNotificationCenter.defaultCenter addObserver:page selector:@selector(invalidateImages:)
        name:@"PHDirectInvalidated" object:page];
  }
#endif
  return self;
}
- (void)loadView {
#if PH_HAS_LYNX
  LynxConfig *config = [[LynxConfig alloc] initWithProvider:nil];
  NSMutableDictionary *params = [NSMutableDictionary dictionary];
  if (!_direct) {
    // A view without a bound page cannot use a native bridge.
    LynxView *local = [[LynxView alloc] initWithBuilderBlock:^(LynxViewBuilder *builder) {
      builder.config = config;
    }];
    self.view = local;
    [local loadTemplate:_data withURL:@"phub-local://app/main.lynx.bundle"];
    return;
  }
  params[@"direct"] = _direct;
  params[@"game"] = _game;
#if DEBUG && PHUB_SERVICE_DEMO
  if (_example) {
    [config registerModule:PHExampleModule.class param:@{@"example":_example}];
  } else
#endif
    [config registerModule:PHMiniAppHost.class param:params];
  [config registerUI:PHVideo.class withName:@"video"];
  if ([_direct isKindOfClass:PHMediaPage.class]) [config registerUI:PHCoverView.class withName:@"image"];
  LynxView *view = [[LynxView alloc] initWithBuilderBlock:^(LynxViewBuilder *builder) {
    builder.config = config;
    builder.lynxModuleExtraData = self->_direct;
  }];
  self.view = view;
  if ([_direct isKindOfClass:PHMediaPage.class] && [view respondsToSelector:@selector(sendGlobalEvent:withParams:)]) {
    __weak id<PHGameEvents> weak = (id)view;
    [PHDirectPlayer onTool:^(NSString *packet) {
      [weak sendGlobalEvent:@"phubPageToolV1" withParams:@[packet]];
    } context:_direct];
  }
  [view addLifecycleClient:self];
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(didActivate:)
      name:UIApplicationDidBecomeActiveNotification object:nil];
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(willDeactivate:)
      name:UIApplicationWillResignActiveNotification object:nil];
  [view loadTemplate:_data withURL:@"phub-package://verified/main.lynx.bundle"];
#else
  [super loadView];
#endif
}
#if PH_HAS_LYNX
- (void)gameVisibility:(BOOL)visible {
  id<PHGameEvents> view = (id)self.viewIfLoaded;
  [_game.storage setForeground:visible && _game.visible];
  if (!_game.agent || ![view respondsToSelector:@selector(sendGlobalEvent:withParams:)]) return;
  [view sendGlobalEvent:@"hostVisibility" withParams:@[visible ? @"visible" : @"hidden"]];
  if (visible && _rendered && _resume && _game.visible) {
    _resume = NO;
    [view sendGlobalEvent:@"hostAgentControl" withParams:@[@"resume"]];
  }
}
- (void)lynxViewDidFirstScreen:(LynxView *)view {
  dispatch_async(dispatch_get_main_queue(), ^{
    if (view != self.viewIfLoaded) return;
    self->_rendered = YES;
    if (self.onFirstFrame) self.onFirstFrame();
    self.onFirstFrame = nil;
    [self gameVisibility:self->_game.visible];
  });
}
- (void)didActivate:(NSNotification *)notification {
  (void)notification;
  if (self.viewIfLoaded.window) {
    [(LynxView *)self.view onEnterForeground];
    [self gameVisibility:YES];
  }
}
- (void)willDeactivate:(NSNotification *)notification {
  (void)notification;
  [_game pause];
  if (self.viewIfLoaded.window) {
    [self gameVisibility:NO];
    [(LynxView *)self.view onEnterBackground];
  }
}
- (void)viewDidAppear:(BOOL)animated {
  [super viewDidAppear:animated];
  [(LynxView *)self.view onEnterForeground];
  [self gameVisibility:YES];
}
- (void)viewWillDisappear:(BOOL)animated {
  [super viewWillDisappear:animated];
#if DEBUG && PHUB_SERVICE_DEMO
  if (self.navigationController.isBeingDismissed || self.isBeingDismissed) [_example retire];
#endif
  [_game pause];
  [self gameVisibility:NO];
  [(LynxView *)self.view onEnterBackground];
}
#endif
- (BOOL)selectResume:(NSString *)selection {
#if PH_HAS_LYNX
  if (![LynxView instancesRespondToSelector:@selector(sendGlobalEvent:withParams:)]) return NO;
  _resume = [_game.table selectResume:selection];
  return _resume;
#else
  (void)selection;
  return NO;
#endif
}
- (NSString *)coachBackground { return _game.agent.searchBackground; }
- (void)refreshCompanionAccess {
  if (_game.table) return;
  [_game.agent refreshCompanionAccess];
  if (_game.prompt && _game.prompt == _game.companionPrompt) {
    [_game.prompt dismissViewControllerAnimated:NO completion:nil];
    [_game answer:nil];
  }
}
- (void)receiveCompanionEngine:(NSString *)engine { _game.agent.companionEngine = engine; }
- (void)receiveCompanion:(NSString *)frame { [_game.agent receiveCompanion:frame]; }
- (void)receiveWeight:(NSString *)key {
  if (key.length && key.length <= 64) _game.agent.weightID = key;
}
- (void)receiveBackground:(NSString *)text {
  if (text.length <= 320) _game.agent.searchBackground = text;
}
- (void)receiveCoach:(NSString *)frame {
  if (_game.visible) [_game.coach receive:frame];
}
- (NSDictionary *)networkGrant { return [_direct temporaryPermissions] ?: @{}; }
- (BOOL)revokeNetwork:(NSString *)handle { return [_direct revokeTemporaryPermissions:handle]; }
- (NSDictionary *)videoAction:(NSString *)action key:(NSString *)key {
  return [PHDirectPlayer downloads:_direct action:action key:key];
}
- (void)pauseAgent {
  if (_direct.available) [_direct revoke];
  [_game pause];
  [_game.storage close];
  _game.storage = nil;
  id<PHGameEvents> view = (id)self.viewIfLoaded;
  if (_game.agent && [view respondsToSelector:@selector(sendGlobalEvent:withParams:)])
    [view sendGlobalEvent:@"hostAgentControl" withParams:@[@"pause"]];
}
- (void)revoke {
#if PH_HAS_LYNX && DEBUG && PHUB_SERVICE_DEMO
  [_example retire];
#endif
  [_game close];
#if PH_HAS_LYNX
  [NSNotificationCenter.defaultCenter removeObserver:self];
  [(LynxView *)self.viewIfLoaded removeLifecycleClient:self];
#endif
  self.onProgress = nil;
  self.onFirstFrame = nil;
  self.onCompanion = nil;
  self.onCoach = nil;
  self.stopCoach = nil;
  [_direct revoke];
}
- (void)dealloc { [_game close]; [_direct close]; }
@end
