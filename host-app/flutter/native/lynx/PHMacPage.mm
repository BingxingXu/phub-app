#import "../apple/PHRigAccess.h"
#import "../apple/PHReviewedApps.h"
#import "PHMacPage.h"
#import "../apple/PHRecentProgress.h"
#if PHUB_TABLES
#import "PHGameSession.h"
#import "PHCoachPipe.h"
#endif
#import "../apple/PHLynxStorage.h"

namespace {
NSDictionary *unavailable(NSString *code) {
  return @{@"ok":@NO,@"error":@{@"code":code,@"message":@"未获本次操作授权"}};
}
}

@interface PHMacPage ()
@property(nonatomic,readonly) NSString *companionName, *companionDisclosure;
@end

@implementation PHMacPage {
  __weak NSWindow *_window;
  NSString *_owner, *_appID;
  PHGameAgent *_game;
#if PHUB_TABLES
  PHGameSession *_table;
  PHCoachPipe *_coach;
#endif
  dispatch_queue_t _io;
  PHLynxStorage *_store;
  BOOL _declared, _closed;
  NSAlert *_sheet;
  __weak NSAlert *_companionSheet;
  NSNumber *_rigConsent, *_agentConsent;
  PHGameAnswer _agentReply;
  NSString *_nonce;
  NSUInteger _epoch;
}
- (NSURL *)hostContents {
  // The signed helper is nested at Contents/Helpers/PHub Lynx.app.
  return NSBundle.mainBundle.bundleURL.URLByDeletingLastPathComponent.URLByDeletingLastPathComponent;
}
- (void)refreshCompanionAccess {
  [_game refreshCompanionAccess];
  if (_companionSheet && _sheet == _companionSheet && _window.attachedSheet == _sheet.window)
    [_window endSheet:_sheet.window returnCode:NSAlertFirstButtonReturn];
}
- (void)receiveCompanionEngine:(NSString *)engine { _game.companionEngine = engine; }
- (void)receiveCompanion:(NSString *)frame { [_game receiveCompanion:frame]; }
- (void)receiveWeight:(NSString *)key {
  if (!_closed && key.length && key.length <= 64) _game.weightID = key;
}
- (void)receiveBackground:(NSString *)text {
  if (!_closed && text.length <= 320) _game.searchBackground = text;
}
- (void)resumeSelection:(NSString *)selection {
#if PHUB_TABLES
  if ([_table selectResume:selection] && self.visible && self.emit)
    self.emit(@"hostAgentControl", @"resume");
#endif
}
- (void)receiveCoach:(NSString *)frame {
#if PHUB_TABLES
  [_coach receive:frame];
#endif
}
#if PHUB_TABLES
- (void)authorizeTable:(NSString *)op summary:(NSDictionary *)summary answer:(void (^)(BOOL))answer {
  if ([op isEqual:@"abort"]) {
    return [self confirm:@"结束本次对局并清除进度？" message:@"已确认的记录将无法恢复。"
                 button:@"结束对局" answer:answer];
  }
  NSString *message = [[PHGameSession consentMessage:summary] stringByAppendingString:@"语音陪玩需另行同意。"];
  [self confirm:[op isEqual:@"resumeSession"] ? @"恢复当前对局？" : @"开始当前对局？"
        message:message button:@"本局允许" answer:answer];
}
- (void)ballot:(NSDictionary *)input reply:(PHGameAnswer)reply {
  if (!self.visible || !_window.keyWindow || _sheet || _window.attachedSheet)
    return reply(unavailable(@"cancelled"));
  NSArray *actions = input[@"actions"];
  NSArray *labels = [PHGameSession actionLabels:input];
  if (!labels) return reply(unavailable(@"invalid_value"));
  NSAlert *alert = [NSAlert new];
  alert.messageText = @"请选择本次操作";
  alert.informativeText = @"确认后提交到当前对局。";
  [alert addButtonWithTitle:@"取消"];
  for (NSString *title in labels) [alert addButtonWithTitle:title];
  _sheet = alert;
  NSUInteger epoch = _epoch;
  [alert beginSheetModalForWindow:_window completionHandler:^(NSModalResponse result) {
    if (self->_sheet == alert) self->_sheet = nil;
    NSInteger index = result - NSAlertSecondButtonReturn;
    if (index < 0 || index >= (NSInteger)actions.count || epoch != self->_epoch || !self.visible)
      return reply(unavailable(@"cancelled"));
    reply(@{@"ok":@YES, @"choice":@{@"actionId":actions[index][@"id"]}});
  }];
}
- (void)setupTable:(NSString *)releaseID {
  __weak PHMacPage *weak = self;
  BOOL (^foreground)(void) = ^BOOL{ return weak.visible; };
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                     inDomains:NSUserDomainMask].firstObject;
  _game = [[PHGameAgent alloc] initWithContents:self.hostContents foreground:foreground
    consent:^(NSString *, void (^answer)(BOOL)) { answer(NO); }];
  _table = [[PHGameSession alloc] initWithRoot:root appID:_appID owner:_owner
      release:releaseID foreground:foreground
      consent:^(NSString *op, NSDictionary *summary, void (^answer)(BOOL)) {
        PHMacPage *page = weak;
        if (!page) return answer(NO);
        [page authorizeTable:op summary:summary answer:answer];
      } choose:^(NSString *seat, BOOL human, NSDictionary *input, PHSessionReply answer) {
        PHMacPage *page = weak;
        if (!page.visible) return answer(unavailable(@"closed"));
        if (human) return [page ballot:input reply:answer];
        NSDictionary *persona = [PHGameSession personaForSeat:seat input:input];
        if (!persona) return answer(unavailable(@"invalid_value"));
        [page->_game decideSeat:seat input:input persona:(page->_table.seatStyle ?: persona) reply:answer];
      } progress:^(NSDictionary *event) {
        PHMacPage *page = weak;
        if (!page.emit || !page.visible) return;
        NSData *data = [NSJSONSerialization dataWithJSONObject:event options:0 error:nil];
        if (data) page.emit(@"hostAgentProgress", [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]);
      }];
  _coach = [[PHCoachPipe alloc] initWithForeground:foreground validSession:^BOOL(NSString *handle, NSNumber *revision) {
    PHMacPage *page = weak;
    return page && [page->_table validHandle:handle revision:revision];
  } consent:^(void (^answer)(BOOL)) {
    PHMacPage *page = weak;
    if (!page) return answer(NO);
    [page confirm:@"开启本局实时语音陪玩？"
      message:@"开启后，麦克风声音和公开案情会实时发往 PHub 云端模型，可能产生费用。仅限已登录账号，切到其他应用或撤销授权立即结束。"
      button:@"允许语音" answer:answer];
  } send:^(NSString *base64) {
    PHMacPage *page = weak;
    if (page.sendCoach) page.sendCoach(base64);
  } emit:^(NSString *name, NSString *value) {
    PHMacPage *page = weak;
    if (page.emit) page.emit(name, value);
  }];
}
#endif
- (BOOL)visible {
  return !_closed && NSApp.active && _window.visible && !_window.miniaturized;
}
- (instancetype)initWithWindow:(NSWindow *)window appID:(NSString *)appID owner:(NSString *)owner release:(NSString *)releaseID {
  return [self initWithWindow:window appID:appID owner:owner release:releaseID manifest:nil];
}
- (instancetype)initWithWindow:(NSWindow *)window appID:(NSString *)appID owner:(NSString *)owner release:(NSString *)releaseID manifest:(NSDictionary *)manifest {
  if (!(self = [super init])) return nil;
  _window = window;
  _owner = [owner copy];
  _appID = [appID copy];
  _io = dispatch_queue_create("phub.lynx.store", DISPATCH_QUEUE_SERIAL);
  NSURL *resources = NSBundle.mainBundle.resourceURL;
  NSData *data = [NSData dataWithContentsOfURL:[resources URLByAppendingPathComponent:
      [appID stringByAppendingPathComponent:@"app.json"]]];
  id app = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
  if (PHInstalledName(appID)) app = manifest;
  _declared = [app isKindOfClass:NSDictionary.class] && app[@"storage"] == (__bridge id)kCFBooleanTrue;
  if (PHProfile(appID)[@"companion"] && owner.length) {
    // Contents/Helpers/PHub Lynx.app -> Contents. The game cannot select executable paths.
    NSURL *contents = NSBundle.mainBundle.bundleURL.URLByDeletingLastPathComponent.URLByDeletingLastPathComponent;
    __weak PHMacPage *weak = self;
    _game = [[PHGameAgent alloc] initWithContents:contents foreground:^BOOL{ return weak.visible; }
      consent:^(NSString *op, void (^answer)(BOOL)) {
        NSString *detail = [op isEqual:@"start"] ?
          [NSString stringWithFormat:@"允许%@根据本局事件和已启用的陪玩词典用系统语音陪玩？再次点击陪玩可停止。",weak.companionName] :
          [op isEqual:@"authorizeSeat"] ?
          @"允许本地角色小皮在 3 分钟内代操作当前席位，最多 5 步？" :
          [op isEqual:@"act"] ? @"允许本机角色选择一次游戏操作？" :
          @"允许本地角色小皮根据本局场景给出一次建议？";
        PHMacPage *page = weak;
        if (!page || page->_sheet) return answer(NO);
        [page confirm:detail message:[([op isEqual:@"start"] ? weak.companionDisclosure : @"只使用本机模型。") stringByAppendingString:@"切到其他应用、关闭或撤权时停止。"]
             button:@"允许" answer:answer];
        page->_companionSheet = page->_sheet;
      }];
    _game.sendCompanion = ^(NSString *frame) {
      PHMacPage *page = weak;
      if (page.sendCompanion) page.sendCompanion(frame);
    };
    [_game configureCompanion:owner appID:appID];
  }
#if PHUB_TABLES
  if (PHProfile(appID)[@"table"] && owner.length == 64) [self setupTable:releaseID];
#endif
  if (_game || _declared) {
    NSTitlebarAccessoryViewController *controller = [NSTitlebarAccessoryViewController new];
    NSButton *button = [NSButton buttonWithTitle:@"撤销授权" target:self action:@selector(stop:)];
    [button sizeToFit];
    controller.view = button;
    controller.layoutAttribute = NSLayoutAttributeRight;
    [window addTitlebarAccessoryViewController:controller];
  }
  return self;
}
- (void)confirm:(NSString *)question message:(NSString *)message button:(NSString *)button
          answer:(void (^)(BOOL))answer {
  if (!self.visible || !_window.keyWindow || _window.attachedSheet || _sheet) return answer(NO);
  NSUInteger epoch = _epoch;
  NSAlert *alert = [NSAlert new];
  _sheet = alert;
  alert.messageText = question;
  alert.informativeText = message;
  [alert addButtonWithTitle:@"取消"];
  [alert addButtonWithTitle:button];
  [alert beginSheetModalForWindow:_window completionHandler:^(NSModalResponse result) {
    if (self->_sheet == alert) self->_sheet = nil;
    answer(result == NSAlertSecondButtonReturn && epoch == self->_epoch && self.visible);
  }];
}
- (void)receiveRig:(NSString *)frame {
  if (_closed || !_agentReply || ![frame hasPrefix:[_nonce stringByAppendingString:@" "]]) return;
  PHGameAnswer callback = _agentReply;
  _agentReply = nil;
  NSData *data = [[NSData alloc] initWithBase64EncodedString:[frame substringFromIndex:_nonce.length + 1] options:0];
  id result = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
  callback([result isKindOfClass:NSDictionary.class] ? result : unavailable(@"runtime"));
}
- (void)invoke:(NSString *)method arguments:(NSArray *)args reply:(PHGameAnswer)reply {
  if (_closed) return reply(unavailable(@"closed"));
  BOOL rig = [method isEqual:@"rig"];
  if (rig && args.count == 1 && [args[0] isKindOfClass:NSString.class] &&
      ([args[0] isEqual:@"authorizeAgent"] || [args[0] hasPrefix:@"v3:"])) {
    if (!self.sendRig) return reply(unavailable(@"unavailable"));
    if ([args[0] isEqual:@"authorizeAgent"] && (!self.visible || !_window.keyWindow)) return reply(unavailable(@"background"));
    if ([args[0] isEqual:@"authorizeAgent"]) {
      if (_agentConsent) return reply(@{@"ok":@YES,@"granted":_agentConsent});
      if (_sheet || _window.attachedSheet) return reply(unavailable(@"busy"));
      NSAlert *consent = [NSAlert new];
      _sheet = consent;
      consent.messageText = PHRigPermission;
      consent.informativeText = PHRigDisclosure;
      [consent addButtonWithTitle:@"取消"];
      [consent addButtonWithTitle:@"允许本次"];
      NSUInteger epoch = _epoch;
      NSModalResponse choice = [consent runModal];
      _sheet = nil;
      _agentConsent = @(choice == NSAlertSecondButtonReturn && epoch == _epoch && self.visible);
      return reply(@{@"ok":@YES,@"granted":_agentConsent});
    }
    if (!_agentConsent.boolValue) return reply(unavailable(@"denied"));
    if (_agentReply) return reply(unavailable(@"busy"));
    NSData *payload = [[args[0] substringFromIndex:3] dataUsingEncoding:NSUTF8StringEncoding];
    if (!payload.length || payload.length > 65536) return reply(unavailable(@"invalid_request"));
    if (!self.visible || !_window.keyWindow) {
      if (!PHRigBackgroundOperation(payload)) return reply(unavailable(@"background"));
    }
    _nonce = NSUUID.UUID.UUIDString;
    _agentReply = [reply copy];
    NSString *requestID = _nonce;
    __weak PHMacPage * weak = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 14 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
      PHMacPage * page = weak;
      if (page && page->_agentReply && [page->_nonce isEqual:requestID]) {
        PHGameAnswer callback = page->_agentReply;
        page->_agentReply = nil;
        callback(unavailable(@"timeout"));
      }
    });
    self.sendRig([NSString stringWithFormat:@"%@ %@",_nonce,[payload base64EncodedStringWithOptions:0]]);
    return;
  }
  if (rig || [method isEqual:@"openImageStudio"]) {
    if (args.count != 1 || !self.visible || !_window.keyWindow || !self.sendStudio)
      return reply(unavailable(@"unavailable"));
    if (rig && [args[0] isEqual:@"authorize"]) {
      if (_rigConsent) return reply(@{@"ok":@YES,@"granted":_rigConsent});
      if (_sheet || _window.attachedSheet) return reply(unavailable(@"unavailable"));
      return [self confirm:@"允许本次使用 AI 助手？" message:@"主动运行时，任务、Skill 规则和所选照片会发送给模型，可能多次调用并扣费。照片和结果只在宿主展示。" button:@"允许本次" answer:^(BOOL allowed) {
        self->_rigConsent = @(allowed);
        reply(@{@"ok":@YES,@"granted":@(allowed)});
      }];
    }
    if (rig && !_rigConsent.boolValue) return reply(unavailable(@"permission_denied"));
    NSData *bytes = [[(rig ? @"2" : @"1") stringByAppendingString:args[0]] dataUsingEncoding:NSUTF8StringEncoding];
    if (!bytes.length || bytes.length > 65537) return reply(unavailable(@"invalid_argument"));
    self.sendStudio([bytes base64EncodedStringWithOptions:0]);
    return reply(@{@"ok":@YES,@"opened":@YES});
  }
  if ([method isEqual:@"recentProgress"]) {
    if (args.count != 1 || !PHValidRecentProgress(args[0])) return reply(unavailable(@"invalid_argument"));
    if (!self.visible || !_window.keyWindow || !self.sendProgress) return reply(unavailable(@"closed"));
    self.sendProgress(args[0]);
    return reply(@{@"ok":@YES});
  }
#if PHUB_TABLES
  if (_table && [method isEqual:@"agentSession"] && args.count == 2) {
    NSString *op = args[0];
    if ([op hasSuffix:@"LiveCoach"]) return [_coach invoke:op request:args[1] reply:reply];
    [_table invoke:op request:args[1] reply:^(NSDictionary *result) {
      if ([result[@"ok"] boolValue] && [@[@"pause", @"finish", @"abort"] containsObject:op]) {
        [self->_coach revoke];
        [self->_game revoke];
      }
      reply(result);
    }];
    return;
  }
  if (_table) return reply(unavailable(@"unavailable"));
#endif
  if ([method hasPrefix:@"agent"]) {
    if (!_game) return reply(unavailable(@"unavailable"));
    return [_game invoke:method arguments:args reply:reply];
  }
  if (!_declared) return reply(unavailable(@"not_declared"));
  if (!_owner.length || !self.visible) return reply(unavailable(@"consent_required"));
  if ([method isEqual:@"showPermissions"]) {
    if (_sheet || _window.attachedSheet) return reply(unavailable(@"busy"));
    BOOL granted = _store != nil;
    [self confirm:granted ? @"撤销此应用在本窗口的本地存储权限？" : @"允许此应用在本机保存数据？"
      message:@"数据仅供当前账号下的本应用使用。撤销权限会停止访问，已保存的内容会保留。"
      button:granted ? @"撤销" : @"本次允许" answer:^(BOOL yes) {
        if (self->_closed) return reply(unavailable(@"closed"));
        if (yes && granted) [self revoke];
        else if (yes) {
          NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                            inDomains:NSUserDomainMask].firstObject;
          self->_store = [[PHLynxStorage alloc] initWithRoot:root appID:self->_appID owner:self->_owner];
        }
        reply(@{@"ok":@YES,@"declared":@{@"storage":@YES},@"granted":@{@"storage":@(self->_store != nil)}});
      }];
    return;
  }
  PHLynxStorage *store = _store;
  if (!store) return reply(unavailable(@"consent_required"));
  NSUInteger epoch = _epoch;
  dispatch_async(_io, ^{
    NSDictionary *value = [store invoke:method arguments:args];
    dispatch_async(dispatch_get_main_queue(), ^{
      reply(epoch == self->_epoch && store == self->_store && self.visible ? value : unavailable(@"closed"));
    });
  });
}
- (NSString *)companionDisclosure { return _game.companionDisclosure; }
- (NSString *)companionName { return _game.companionName; }
- (void)stop:(id)sender { [self revoke]; }
- (void)foreground:(BOOL)visible {
  if (!visible) {
    _epoch++;
#if PHUB_TABLES
    [_coach revoke];
    [_table revoke];
#endif
    [_game revoke];
    if (_sheet && NSApp.modalWindow == _sheet.window) [NSApp abortModal];
    else if (_sheet) [_window endSheet:_sheet.window returnCode:NSAlertFirstButtonReturn];
  }
  [_store setForeground:visible && self.visible];
}
- (void)revoke {
  [self foreground:NO];
  [_store close];
  _store = nil;
}
- (void)close {
  _agentReply = nil;
  _closed = YES;
  [self revoke];
#if PHUB_TABLES
  [_coach close];
  [_table close];
#endif
  [_game close];
  self.emit = nil;
  self.sendCoach = nil;
}
@end
