#import "../lynx/PHGameAgent.h"
#include <cassert>

@interface FixtureAgent : PHGameAgent
@property(nonatomic,copy) NSString *spoken;
@end
@implementation FixtureAgent
- (void)say:(NSString *)line { self.spoken = line; }
@end

int main() {
  @autoreleasepool {
    for (NSString *engine in @[@"cloud", @"custom", @"apple"]) {
      FixtureAgent *agent = [[FixtureAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL
        foreground:^BOOL { return YES; } consent:^(NSString *, void (^answer)(BOOL)) { answer(YES); }];
      [agent configureCompanion:[@"" stringByPaddingToLength:64 withString:@"f" startingAtIndex:0] appID:@"left"];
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
      NSDate *end = [NSDate dateWithTimeIntervalSinceNow:1];
      while (!message && end.timeIntervalSinceNow > 0)
        [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
      assert([message[@"engine"] isEqual:engine] && [message[@"prompt"] isEqual:@"破纪录了"]);
      auto answer = ^(NSString *identifier) {
        NSData *data = [NSJSONSerialization dataWithJSONObject:@{@"id":identifier, @"text":@"好厉害！"}
                                                       options:0 error:nil];
        [agent receiveCompanion:[data base64EncodedStringWithOptions:0]];
      };
      answer(NSUUID.UUID.UUIDString);
      assert(!agent.spoken);
      answer(message[@"id"]);
      assert([agent.spoken isEqual:@"好厉害！"]);
      [agent close];
    }
    puts("PASS Apple companion model routing without any local GGUF");
  }
}
