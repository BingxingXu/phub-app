#import "../lynx/PHGameAgent.h"
#include <cassert>
#include <signal.h>

static NSDictionary *call(PHGameAgent *agent, NSString *method, NSArray *args) {
  __block NSDictionary *answer = nil;
  [agent invoke:method arguments:args reply:^(NSDictionary *result) {
    assert(!answer);
    answer = result;
  }];
  NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:45];
  while (!answer && deadline.timeIntervalSinceNow > 0) {
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
  }
  assert(answer);
  return answer;
}
static NSString *packet(NSDictionary *d) {
  return [[NSString alloc] initWithData:[NSJSONSerialization dataWithJSONObject:d options:0 error:nil]
                              encoding:NSUTF8StringEncoding];
}
static BOOL denied(NSDictionary *r,NSString *code) {
  return [r[@"ok"] isEqual:@NO] && [r[@"error"][@"code"] isEqual:code];
}
static NSDictionary *decide(PHGameAgent *agent, NSString *seat, NSDictionary *input, NSString *persona) {
  __block NSDictionary *answer = nil;
  [agent decideSeat:seat input:input persona:@{@"name":seat,@"persona":persona} reply:^(NSDictionary *result) {
    assert(NSThread.isMainThread && !answer);
    answer = result;
  }];
  NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:65];
  while (!answer && deadline.timeIntervalSinceNow > 0)
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
  assert(answer);
  return answer;
}
static void multiSeat(PHGameAgent *game) {
  NSData *fixture = [NSData dataWithContentsOfURL:[NSBundle.mainBundle URLForResource:@"seats" withExtension:@"json"]];
  NSArray *cases = [NSJSONSerialization JSONObjectWithData:fixture options:0 error:nil];
  assert(cases.count == 12);
  NSMutableSet *personas = [NSMutableSet set];
  int speeches = 0, ballots = 0;
  for (NSDictionary *row in cases) {
    @autoreleasepool {
      NSString *seat = row[@"id"];
      NSDictionary *input = row[@"input"];
      assert([input[@"observation"][@"seat"][@"id"] isEqual:seat]);
      assert([PHGameAgent validSeatInput:input]);
      [personas addObject:row[@"persona"]];
      NSDictionary *result = decide(game, seat, input, row[@"persona"]);
      if (![result[@"ok"] boolValue]) NSLog(@"Decision failed seat %@: %@", seat, result[@"error"][@"code"]);
      NSDictionary *choice = result[@"choice"];
      NSDictionary *match = nil;
      for (NSDictionary *action in input[@"actions"])
        if ([action[@"id"] isEqual:choice[@"actionId"]]) match = action;
      assert(match && [choice[@"actionId"] containsString:@":"]);
      if ([input[@"expression"] isEqual:@"lines"]) {
        assert(choice.count == 2 && [match[@"lineIds"] containsObject:choice[@"lineId"]]);
        ++speeches;
      } else {
        assert(choice.count == 1 && [choice[@"actionId"] hasPrefix:@"vote:"]);
        assert(packet(input[@"observation"]).length > 2000);
        ++ballots;
      }
    }
  }
  assert(personas.count == 4 && speeches == 8 && ballots == 4);
  puts("PASS Silent Seven: 4 personas, 8 action/line pairs and 4 seat-private ballots");

  NSDictionary *action = @{@"id":@"闲聊:开场", @"label":@"打招呼"};
  NSDictionary *speech = @{@"observation":@"初次见面", @"actions":@[action], @"expression":@"free"};
  NSDictionary *choice = decide(game, @"甲", speech, @"你是小皮，向朋友问好。")[@"choice"];
  assert(choice.count == 2 && [choice[@"actionId"] isEqual:action[@"id"]] &&
         [choice[@"reply"] length] && [choice[@"reply"] lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] <= 800);
  NSMutableArray *lines = [NSMutableArray array];
  for (int i = 0; i < 13; ++i) [lines addObject:[NSString stringWithFormat:@"台词:%d",i]];
  NSDictionary *many = @{@"observation":NSNull.null, @"actions":@[@{@"id":@"a", @"label":@"问好", @"lineIds":lines}],
                         @"expression":@"lines"};
  choice = decide(game, @"乙", many, @"你是另一名角色。")[@"choice"];
  assert(choice.count == 2 && [choice[@"actionId"] isEqual:@"a"] && [lines containsObject:choice[@"lineId"]]);
  puts("PASS Chinese action IDs, free reply and >12 legal lines");
}
static void invalidSeatInputs(PHGameAgent *game) {
  NSDictionary *a = @{@"id":@"a",@"label":@"A"};
  NSDictionary *line = @{@"id":@"x",@"label":@"B",@"lineIds":@[@"p",@"p"]};
  NSString *large = [@"甲" stringByPaddingToLength:6000 withString:@"甲" startingAtIndex:0];
  NSArray *bad = @[@{}, @{@"actions":@[a]}, @{@"observation":@1,@"actions":@[a,a]},
      @{@"observation":@1,@"actions":@[a],@"expression":@"lines"},
      @{@"observation":@1,@"actions":@[line],@"expression":@"lines"},
      @{@"observation":@1,@"actions":@[line],@"expression":@"free"},
      @{@"observation":@1,@"actions":@[a],@"expression":@"custom"},
      @{@"observation":@1,@"actions":@[a],@"context":@[]},
      @{@"observation":large,@"actions":@[a]}, @{@"observation":@1,@"actions":@[a],@"scene":large}];
  for (NSDictionary *input in bad) {
    assert(![PHGameAgent validSeatInput:input]);
    assert(denied(decide(game, @"A", input, @"测试角色"), @"invalid_value"));
  }
}
int main() {
  @autoreleasepool {
    signal(SIGPIPE, SIG_IGN);
    __block BOOL visible = YES, permit = NO;
    __block int prompts = 0;
    NSURL *root = [NSBundle.mainBundle.bundleURL URLByAppendingPathComponent:@"Contents"];
    PHGameAgent *game = [[PHGameAgent alloc] initWithContents:root foreground:^BOOL{ return visible; }
        consent:^(NSString *op, void (^answer)(BOOL)) { assert(op.length); ++prompts; answer(permit); }];
    NSString *play = @"agentPlay", *companion = @"agentCompanion";
    assert(denied(call(game,companion,@[@"authorizeSeat",@"pilot"]),@"invalid_value"));
    [game configureCompanion:[@"" stringByPaddingToLength:64 withString:@"e" startingAtIndex:0] appID:@"ice-x"];
    NSDictionary *choice = @{@"id":@"east", @"label":@"向右"};
    NSString *duplicate = packet(@{@"observation":@"公开回合", @"actions":@[choice, choice]});
    assert(denied(call(game,companion,@[@"act",duplicate]),@"invalid_actions"));
    assert(denied(call(game,companion,@[@"authorizeSeat",@"stranger"]),@"invalid_value"));
    visible = NO;
    assert(denied(call(game,play,@[@"你好"]),@"background"));
    visible = YES;
    assert(!prompts);
    assert(denied(call(game,play,@[@"你好"]),@"consent_required"));
    permit = YES;
    NSDictionary *r = call(game,play,@[@"只回复算式 7+5 的计算结果。"]);
    assert([r[@"reply"] containsString:@"12"]);
    NSDictionary *decision = @{@"observation":@"出口在右边",
        @"actions":@[choice,@{@"id":@"west",@"label":@"向左"}]};
    r = call(game,companion,@[@"act",packet(decision)]);
    assert(([@[@"east",@"west"] containsObject:r[@"actionId"]]));
    puts("PASS signed Rig local game advice and legal action");
    r = call(game,companion,@[@"authorizeSeat",@"pilot"]);
    NSString *token = r[@"handle"];
    assert(token.length && [r[@"limit"] isEqual:@5]);
    NSString *seat = packet(@{@"decision":decision,@"handle":token});
    NSString *fake = packet(@{@"decision":decision,@"handle":@"wrong"});
    assert(denied(call(game,companion,@[@"seatAction",fake]),@"inactive"));
    for (int i = 0; i < 5; ++i) {
      r = call(game,companion,@[@"seatAction",seat]);
      assert(([@[@"east",@"west"] containsObject:r[@"actionId"]]));
    }
    assert(prompts == 4);
    assert(denied(call(game,companion,@[@"seatAction",seat]),@"inactive"));
    r = call(game,companion,@[@"authorizeSeat",@"pilot"]);
    assert(![r[@"handle"] isEqual:token]);
    seat = packet(@{@"decision":decision,@"handle":r[@"handle"]});
    __block int replies = 0;
    [game invoke:companion arguments:@[@"seatAction",seat] reply:^(NSDictionary *reply){
      assert(denied(reply,@"cancelled")); ++replies;
    }];
    assert(denied(call(game,play,@[@"你好"]),@"busy"));
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.50]];
    visible = NO;
    [game revoke];
    visible = YES;
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:1.0]];
    assert(replies == 1);
    assert(denied(call(game,companion,@[@"seatAction",seat]),@"inactive"));
    const int before = prompts;
    invalidSeatInputs(game);
    multiSeat(game);
    assert(prompts == before);
    __block int callbacks = 0;
    [game decideSeat:@"A" input:decision persona:@{@"name":@"甲",@"persona":@""} reply:^(NSDictionary *result) {
      assert(denied(result,@"cancelled"));
      ++callbacks;
    }];
    assert(denied(decide(game, @"B", decision, @"乙"), @"busy"));
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.30]];
    [game revoke];
    assert(callbacks == 1);
    NSDictionary *next = decide(game, @"B", decision, @"乙");
    assert(next[@"choice"] && callbacks == 1 && prompts == before);
    visible = NO;
    assert(denied(decide(game, @"C", decision, @"丙"), @"background"));
    visible = YES;
    assert([call(game,companion,@[@"restore",@""])[@"active"] isEqual:@NO]);
    permit = NO;
    assert(denied(call(game,companion,@[@"start",@""]),@"consent_required"));
    permit = YES;
    assert([call(game,companion,@[@"start",@""])[@"active"] isEqual:@YES]);
    NSString *expired = packet(@{@"protocol":@"game.feedback.v1",@"ttlMs":@999,@"prompt":@"闯关成功"});
    assert(denied(call(game,companion,@[@"event",expired]),@"invalid_event"));
    NSDictionary *receipt = call(game,companion,@[@"event",@"闯关成功"]);
    assert([receipt[@"active"] isEqual:@YES] && !receipt[@"reply"]);
    assert([call(game,companion,@[@"invalidate",@""])[@"active"] isEqual:@YES]);
    assert([call(game,companion,@[@"suspend",@""])[@"active"] isEqual:@NO]);
    assert(denied(call(game,companion,@[@"event",@"闯关成功"]),@"inactive"));
    [game close];
    assert(denied(decide(game, @"C", decision, @"丙"), @"closed"));
    assert(denied(call(game,play,@[@"重开"]),@"closed"));
    puts("PASS seat owner, five-step limit, renewal, cancellation, stale handle and close");
  }
}
