#import "../lynx/PHGameAgent.h"
#include <cassert>

@interface PHGameAgent (DecisionFixture)
- (NSDictionary *)personaForOperation:(NSString *)operation;
@end

@interface FixtureAgent : PHGameAgent
@property(nonatomic,copy) NSString *spoken;
@end
@implementation FixtureAgent
- (void)say:(NSString *)line { self.spoken = line; }
@end

int main() {
  @autoreleasepool {
    NSString *owner = [@"" stringByPaddingToLength:64 withString:@"f" startingAtIndex:0];
    NSURL *support = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
        inDomains:NSUserDomainMask].firstObject;
    NSString *home = NSProcessInfo.processInfo.environment[@"CFFIXED_USER_HOME"];
    assert(home.length && [support.path hasPrefix:[home stringByAppendingString:@"/"]]);
    NSURL *dir = [support URLByAppendingPathComponent:[@"PHub/Chat-v1/" stringByAppendingString:owner]];
    assert([NSFileManager.defaultManager createDirectoryAtURL:dir withIntermediateDirectories:YES attributes:nil error:nil]);
    NSDictionary *prefs = @{@"companionRoles":@{@"left":@"edited"},@"roles":@[
      @{@"id":@"edited",@"name":@"晴岚",@"original":@"原始",@"persona":@"冷静。",
        @"scenario":@"私密场景",@"scenarioEdit":@"私密新场景",@"greeting":@"私密问候",@"history":@[@"私密历史"]},
      @{@"id":@"unused",@"name":@"其他",@"persona":@"私密角色"}]};
    NSData *saved = [NSJSONSerialization dataWithJSONObject:prefs options:0 error:nil];
    assert([saved writeToURL:[dir URLByAppendingPathComponent:@"preferences.json"] atomically:YES]);
    for (NSString *engine in @[@"cloud", @"custom", @"apple"]) {
      FixtureAgent *agent = [[FixtureAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL
        foreground:^BOOL { return YES; } consent:^(NSString *, void (^answer)(BOOL)) { answer(YES); }];
      [agent configureCompanion:owner appID:@"left"];
      agent.weightID = @"qwen";
      agent.companionEngine = engine;
      __block NSDictionary *message;
      agent.sendCompanion = ^(NSString *frame) {
        NSData *data = [[NSData alloc] initWithBase64EncodedString:frame options:0];
        message = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
      };
      for (NSString *op in @[@"start", @"event"]) {
        [agent invoke:@"agentCompanion" arguments:@[op,@"破纪录了"] reply:^(NSDictionary *reply) {
          assert([reply[@"active"] boolValue]);
        }];
      }
      NSDate *end = [NSDate dateWithTimeIntervalSinceNow:3];
      while (!message && end.timeIntervalSinceNow > 0)
        [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
      assert([message[@"engine"] isEqual:engine]);
      NSData *input = [message[@"prompt"] dataUsingEncoding:NSUTF8StringEncoding];
      NSDictionary *body = [NSJSONSerialization JSONObjectWithData:input options:0 error:nil];
      assert([body[@"event"] isEqual:@"破纪录了"] && [message[@"persona"] containsString:@"晴岚"]);
      assert([message[@"persona"] containsString:@"冷静。"] && ![message[@"persona"] containsString:@"原始"]);
      assert(![message[@"persona"] containsString:@"私密"] && ![message[@"prompt"] containsString:@"私密"]);
      assert([[agent submitEvent:@"不能并发" context:@{}] isEqual:@"busy"]);
      auto answer = ^(NSString *identifier) {
        NSData *data = [NSJSONSerialization dataWithJSONObject:@{@"id":identifier, @"text":@"好厉害！"}
                                                       options:0 error:nil];
        [agent receiveCompanion:[data base64EncodedStringWithOptions:0]];
      };
      answer(NSUUID.UUID.UUIDString);
      assert(!agent.spoken);
      answer(message[@"id"]);
      while (!agent.spoken && end.timeIntervalSinceNow > 0)
        [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
      assert([agent.spoken isEqual:@"好厉害！"]);
      assert([[agent submitEvent:@"不能刷屏" context:@{}] isEqual:@"rate_limited"]);
      [agent invoke:@"agentCompanion" arguments:@[@"invalidate",@""] reply:^(NSDictionary *row) {
        assert([row[@"active"] boolValue]);
      }];
      assert([[agent personaForOperation:@"act"][@"override"] isEqual:@"冷静。"]);
      assert([[agent personaForOperation:@"seatAction"][@"name"] isEqual:@"小皮"]);
      assert([[agent personaForOperation:@"play"][@"name"] isEqual:@"小皮"]);
      [agent revoke];
      assert([[agent personaForOperation:@"act"][@"name"] isEqual:@"小皮"]);
      assert([[agent submitEvent:@"已撤销" context:@{}] isEqual:@"inactive"]);
      [agent invoke:@"agentCompanion" arguments:@[@"start",@""] reply:^(NSDictionary *row) {
        assert([row[@"active"] boolValue]);
      }];
      assert([[agent submitEvent:@"重新授权不应绕过限流" context:@{}] isEqual:@"rate_limited"]);
      [agent close];
    }
    // A cancelled provider can still race the next grant with a late reply.
    FixtureAgent *pending = [[FixtureAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL
        foreground:^BOOL { return YES; } consent:^(NSString *, void (^answer)(BOOL)) { answer(YES); }];
    [pending configureGodot:[@"" stringByPaddingToLength:64 withString:@"a" startingAtIndex:0] appID:@"board"];
    pending.companionEngine = @"cloud";
    __block NSString *requestID, *cancelled;
    pending.sendCompanion = ^(NSString *frame) {
      NSData *data = [[NSData alloc] initWithBase64EncodedString:frame options:0];
      NSDictionary *row = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
      assert(!row[@"ticket"] && !row[@"state"]);
      if (row[@"cancel"]) cancelled = row[@"cancel"];
      else {
        assert([row[@"persona"] containsString:@"小皮"] && ![row[@"persona"] containsString:@"晴岚"]);
        requestID = row[@"id"];
      }
    };
    auto start = ^{
      [pending invoke:@"agentCompanion" arguments:@[@"start",@""] reply:^(NSDictionary *row) {
        assert([row[@"active"] boolValue]);
      }];
    };
    start();
    assert([[pending submitEvent:@"先等一下" context:@{}] isEqual:@"accepted"]);
    NSDate *end = [NSDate dateWithTimeIntervalSinceNow:3];
    while (!requestID && end.timeIntervalSinceNow > 0)
      [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
    assert(requestID);
    NSURL *folder = [support URLByAppendingPathComponent:[@"PHub/Chat-v1/"
        stringByAppendingString:[@"" stringByPaddingToLength:64 withString:@"a" startingAtIndex:0]]];
    assert([NSFileManager.defaultManager createDirectoryAtURL:folder withIntermediateDirectories:YES attributes:nil error:nil]);
    NSURL *marker = [folder URLByAppendingPathComponent:@"companion-access-v1"];
    assert([@"off" writeToURL:marker atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    [pending refreshCompanionAccess];
    assert(!pending.companionAllowed && [cancelled isEqual:requestID]);
    assert([[pending submitEvent:@"关闭" context:@{}] isEqual:@"inactive"]);
    __block int denied = 0;
    for (NSString *op in @[@"start",@"act",@"authorizeSeat",@"seatAction"]) {
      [pending invoke:@"agentCompanion" arguments:@[op,@""] reply:^(NSDictionary *row) {
        if ([row[@"error"][@"code"] isEqual:@"inactive"]) ++denied;
      }];
    }
    assert(denied == 4);
    assert([NSUUID.UUID.UUIDString writeToURL:marker atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    [pending refreshCompanionAccess];
    assert(pending.companionAllowed && [[pending submitEvent:@"重新授权" context:@{}] isEqual:@"inactive"]);
    start();
    NSData *late = [NSJSONSerialization dataWithJSONObject:@{@"id":requestID,@"text":@"不能播报"} options:0 error:nil];
    [pending receiveCompanion:[late base64EncodedStringWithOptions:0]];
    assert(!pending.spoken);
    assert([[pending submitEvent:@"再次申请" context:@{}] isEqual:@"rate_limited"]);
    [pending close];
    // A helper may observe a new generation before its queued access signal.
    __block void (^approve)(BOOL);
    FixtureAgent *delayed = [[FixtureAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL
        foreground:^BOOL { return YES; } consent:^(NSString *, void (^answer)(BOOL)) { approve = answer; }];
    [delayed configureGodot:[@"" stringByPaddingToLength:64 withString:@"a" startingAtIndex:0] appID:@"board"];
    __block BOOL expired = NO;
    [delayed invoke:@"agentCompanion" arguments:@[@"start",@""] reply:^(NSDictionary *row) {
      expired = [row[@"error"][@"code"] isEqual:@"cancelled"];
    }];
    assert(approve && [@"off" writeToURL:marker atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    assert([NSUUID.UUID.UUIDString writeToURL:marker atomically:YES encoding:NSUTF8StringEncoding error:nil]);
    approve(YES);
    assert(expired && [[delayed submitEvent:@"过时授权" context:@{}] isEqual:@"inactive"]);
    [delayed close];
    puts("PASS Apple companion model routing, cancellation, private tickets and late replies");
  }
}
