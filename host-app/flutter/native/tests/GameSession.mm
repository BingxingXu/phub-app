#import "../lynx/PHGameSession.h"
#import "../apple/PHReviewedApps.h"
#import <Foundation/Foundation.h>
#include <unistd.h>
#import <CommonCrypto/CommonDigest.h>

#define CHECK(...) do { if (!(__VA_ARGS__)) { fprintf(stderr,"session fixture failed line %d\n",__LINE__); abort(); } } while (0)
static NSURL *root;
static BOOL sdkMode = NO;
static BOOL allow = YES, active = YES, hold = NO, bad = NO;
static NSInteger calls, ballots, extra, renewals;
static PHSessionReply delayed;
static NSMutableArray *events = [NSMutableArray array];

static NSDictionary *first(NSDictionary *input) {
  NSDictionary *a = [input[@"actions"] firstObject];
  NSMutableDictionary *c = [@{@"actionId":a[@"id"]} mutableCopy];
  if (a[@"lineIds"]) c[@"lineId"] = [a[@"lineIds"] firstObject];
  if ([input[@"expression"] isEqual:@"free"]) c[@"reply"] = @"ok";
  return @{@"ok":@YES,@"choice":c};
}
static PHGameSession *page(NSString *app = @"silent-seven", NSString *owner = @"a", NSString *release = @"1") {
  return [[PHGameSession alloc] initWithRoot:root appID:app
    owner:[@"" stringByPaddingToLength:64 withString:owner startingAtIndex:0] release:release
    foreground:^BOOL{ return active; } consent:^(NSString *op,NSDictionary *summary,void (^done)(BOOL)){
      if ([op isEqual:@"resumeSession"]) {
        extra += [summary[@"extraRequests"] integerValue];
        renewals += [summary[@"expired"] boolValue];
      }
      done(allow);
    } choose:^(NSString *seat,BOOL human,NSDictionary *input,PHSessionReply done) {
      CHECK(seat.length && !input[@"choices"] && !input[@"inputs"] && !input[@"humanChoice"]);
      if (sdkMode) {
        if (human) CHECK([PHGameSession actionLabels:input].count == [input[@"actions"] count]);
        else CHECK([PHGameSession personaForSeat:seat input:input].count);
      }
      if (human) { ++ballots; done(first(input)); return; }
      ++calls;
      if (hold) { delayed = [done copy]; return; }
      if (bad) { done(@{@"ok":@YES,@"choice":@{@"actionId":@"invalid"}}); return; }
      done(first(input));
      done(first(input)); // an accidental duplicate callback must be ignored
    } progress:^(NSDictionary *event) {
      CHECK(event.count == 4 && event[@"handle"] && event[@"turnId"] && event[@"received"] && event[@"total"]);
      [events addObject:event];
    }];
}
static NSString *raw(NSDictionary *input) {
  NSMutableDictionary *m = input.mutableCopy;
  m[@"protocolVersion"] = @1;
  return [[NSString alloc] initWithData:[NSJSONSerialization dataWithJSONObject:m options:0 error:nil]
                              encoding:NSUTF8StringEncoding];
}
static NSDictionary *run(PHGameSession *p,NSString *op,NSDictionary *input,NSString *error = nil) {
  __block NSDictionary *answer = nil;
  [p invoke:op request:raw(input) reply:^(NSDictionary *r){ CHECK(!answer); answer=r; }];
  CHECK(answer && (error ? [answer[@"error"][@"code"] isEqual:error] : [answer[@"ok"] isEqual:@YES]));
  return answer;
}
static NSDictionary *spec(int limit = 5,int ttl = 60000) {
  return @{@"rulesVersion":@"radio-v1",@"seed":@711,@"budget":@{@"maxRequests":@(limit),@"ttlMs":@(ttl)},
    @"expressions":@[@"action",@"lines",@"free"],
    @"seats":@[@{@"seatId":@"A",@"controller":@"agent"},@{@"seatId":@"D",@"controller":@"human"}]};
}
static NSMutableDictionary *turn(NSString *handle, NSArray *actors, int revision = 0) {
  NSMutableDictionary *inputs = [NSMutableDictionary dictionary];
  for (NSString *a in actors)
    inputs[a] = @{@"observation":@{@"seat":a},@"actions":@[@{@"id":@"x",@"label":@"pick"}]};
  return [@{@"handle":handle,@"actors":actors,@"inputs":inputs,@"expectedRevision":@(revision),
            @"turnId":@(revision).stringValue} mutableCopy];
}
static void exercise() {
  PHGameSession *p = page();
  CHECK([run(p,@"support",@{})[@"protocolVersion"] isEqual:@1]);
  run(page(@"../bad"),@"support",@{},@"not_declared");
  run(page(@"x",@"A"),@"support",@{},@"not_declared");
  run(p,@"resumeSession",@{},@"closed");
  NSMutableDictionary *s = spec().mutableCopy;
  s[@"seed"] = @YES;
  run(p,@"createSession",s,@"invalid_value");
  s = spec().mutableCopy;
  s[@"seats"] = @[s[@"seats"][0],s[@"seats"][0]];
  run(p,@"createSession",s,@"invalid_value");
  allow = NO;
  run(p,@"createSession",spec(),@"cancelled");
  allow = YES;
  NSString *h = run(p,@"createSession",spec())[@"session"][@"handle"];
  CHECK([p validHandle:h revision:nil] && [p validHandle:h revision:@0] && ![p validHandle:h revision:@1]);
  run(p,@"createSession",spec(),@"busy");
  run(page(@"other"),@"resumeSession",@{},@"closed");
  run(page(@"silent-seven",@"b"),@"resumeSession",@{},@"closed");
  run(page(@"silent-seven",@"a",@"2"),@"resumeSession",@{},@"version_mismatch");
  run(p,@"collect",turn(h,@[@"A",@"A"]),@"invalid_value");
  run(p,@"collect",turn(h,@[@"B"]),@"invalid_value");
  run(p,@"collect",turn(h,@[@"A"],1),@"stale_turn");
  NSMutableDictionary *invalid = turn(h,@[@"A"]);
  NSDictionary *action = @{@"id":@"x",@"label":@"pick"};
  for (NSDictionary *input in @[
      @{@"observation":@0,@"actions":@[action, action]},
      @{@"observation":@0,@"actions":@[action],@"expression":@"lines"},
      @{@"observation":@0,@"actions":@[action],@"scene":@"extra"},
      @{@"observation":[@"" stringByPaddingToLength:6000 withString:@"长" startingAtIndex:0],@"actions":@[action]}]) {
    invalid[@"inputs"][@"A"] = input;
    run(p,@"collect",invalid,@"invalid_value");
  }
  NSMutableDictionary *t = turn(h,@[@"D"]);
  run(p,@"collect",t,@"invalid_action");
  t[@"humanChoice"] = @{@"actionId":@"bad"};
  run(p,@"collect",t,@"invalid_action");
  t[@"humanChoice"] = @{@"actionId":@"x"};
  NSString *proposal = run(p,@"collect",t)[@"proposal"][@"proposalId"];
  CHECK([run(p,@"collect",t)[@"proposal"][@"proposalId"] isEqual:proposal] && calls == 0);
  run(p,@"finish",@{@"handle":h,@"result":@1},@"stale_turn");
  active = NO;
  CHECK(![p validHandle:h revision:nil]);
  [p revoke];
  run(p,@"pause",@{@"handle":h});
  CHECK(![p validHandle:h revision:nil]);
  active = YES;
  run(p,@"collect",t,@"closed");
  p = page();
  NSDictionary *v = run(p,@"resumeSession",@{})[@"session"];
  CHECK([v[@"sealedHumanChoice"] isEqual:t[@"humanChoice"]] && ![v[@"handle"] isEqual:h]);
  h = v[@"handle"];
  t[@"handle"] = h;
  CHECK([run(p,@"collect",t)[@"proposal"][@"proposalId"] isEqual:proposal]);
  NSMutableDictionary *commit = [@{@"handle":h,@"expectedRevision":@0,@"proposalId":proposal,
                                  @"publicEvents":@[@{@"event":@YES}]} mutableCopy];
  CHECK([run(p,@"commit",commit) isEqual:run(p,@"commit",commit)]);
  commit[@"publicEvents"] = @[@{@"event":@1}];
  run(p,@"commit",commit,@"stale_turn");
  run(p,@"collect",t,@"stale_turn");
  t = turn(h,@[@"A",@"D"],1);
  t[@"humanChoice"] = @{@"actionId":@"x"};
  run(p,@"collect",t,@"invalid_action");
  [t removeObjectForKey:@"humanChoice"];
  hold=YES;
  __block int cancelled = 0;
  [p invoke:@"collect" request:raw(t) reply:^(NSDictionary *r) {
    CHECK([r[@"error"][@"code"] isEqual:@"cancelled"]); ++cancelled;
  }];
  CHECK(delayed && ballots==1 && calls==1 && [events.lastObject[@"received"] isEqual:@1]);
  run(p,@"collect",t,@"busy");
  run(p,@"pause",@{@"handle":h});
  delayed(first(t[@"inputs"][@"A"]));
  delayed = nil; hold = NO;
  CHECK(cancelled==1);
  v = run(p,@"resumeSession",@{})[@"session"];
  CHECK(!v[@"sealedHumanChoice"] && [v[@"pending"][@"received"] isEqual:@1] && [v[@"records"] count]==1);
  h = v[@"handle"]; t[@"handle"] = h;
  t[@"turnId"] = @"different";
  run(p,@"collect",t,@"stale_turn");
  t[@"turnId"] = @"1";
  proposal = run(p,@"collect",t)[@"proposal"][@"proposalId"];
  CHECK(ballots==1 && calls==2);
  run(p,@"commit",@{@"handle":h,@"expectedRevision":@1,@"proposalId":proposal,@"publicEvents":@[]});
  NSDictionary *result = @{@"handle":h,@"result":@{@"ok":@YES}};
  CHECK([run(p,@"finish",result) isEqual:run(p,@"finish",result)] && ![p validHandle:h revision:nil]);
  run(p,@"finish",@{@"handle":h,@"result":@0},@"stale_turn");
  run(page(),@"resumeSession",@{},@"closed");

  h = run(p,@"createSession",spec(1,5))[@"session"][@"handle"];
  usleep(20000);
  CHECK(![p validHandle:h revision:@0]);
  run(p,@"collect",turn(h,@[@"A"]),@"session_expired");
  h = run(p,@"resumeSession",@{})[@"session"][@"handle"];
  CHECK(renewals == 1);
  run(p,@"abort",@{@"handle":h});
  h = run(p,@"createSession",spec(1))[@"session"][@"handle"];
  bad = YES;
  run(p,@"collect",turn(h,@[@"A"]),@"budget_exhausted");
  allow = NO;
  run(p,@"resumeSession",@{},@"cancelled");
  allow = YES;
  h = run(p,@"resumeSession",@{})[@"session"][@"handle"];
  CHECK(extra == 4);
  run(p,@"collect",turn(h,@[@"A"]),@"invalid_action");
  bad = NO;
  PHGameSession *replacement = page();
  NSString *newHandle = run(replacement,@"resumeSession",@{})[@"session"][@"handle"];
  CHECK(![p validHandle:h revision:nil]);
  run(p,@"collect",turn(h,@[@"A"]),@"closed");
  h = newHandle;
  allow = NO;
  run(replacement,@"abort",@{@"handle":h},@"cancelled");
  allow = YES;
  run(replacement,@"abort",@{@"handle":h});
  run(page(),@"resumeSession",@{},@"closed");
  h = run(p=page(),@"createSession",spec())[@"session"][@"handle"];
  hold = YES;
  [p invoke:@"collect" request:raw(turn(h,@[@"A"])) reply:^(NSDictionary *r){
    CHECK([r[@"error"][@"code"] isEqual:@"cancelled"]); ++cancelled;
  }];
  [p close];
  delayed(nil); delayed = nil;
  CHECK(cancelled == 2 && ![p validHandle:h revision:nil]);
  run(p,@"support",@{},@"closed");
}

static void roleBinding() {
  NSString *owner = [@"" stringByPaddingToLength:64 withString:@"d" startingAtIndex:0];
  NSURL *dir = [root URLByAppendingPathComponent:[@"PHub/Chat-v1/" stringByAppendingString:owner]];
  CHECK([NSFileManager.defaultManager createDirectoryAtURL:dir withIntermediateDirectories:YES attributes:nil error:nil]);
  NSURL *file = [dir URLByAppendingPathComponent:@"preferences.json"];
  NSString *version = NSUUID.UUID.UUIDString;
  NSDictionary *prefs = @{@"roles":@[
    @{@"name":@"小雨",@"persona":@"private-style",@"original":@"base-style",@"scenario":@"secret",@"greeting":@"private",@"seatBindings":@{@"silent-seven":@{@"seat":@"A",@"version":version}}},
    @{@"name":@"旁观",@"persona":@"unused",@"seatBindings":@{@"other":@{@"seat":@"A",@"version":NSUUID.UUID.UUIDString}}}]};
  CHECK([[NSJSONSerialization dataWithJSONObject:prefs options:0 error:nil] writeToURL:file atomically:YES]);
  PHGameSession *p = page(@"silent-seven",@"d");
  NSDictionary *v = run(p,@"createSession",spec())[@"session"];
  CHECK(!v[@"bindings"] && ![v.description containsString:@"private-style"]);
  hold = YES;
  [p invoke:@"collect" request:raw(turn(v[@"handle"],@[@"A"])) reply:^(NSDictionary *reply) {
    CHECK([reply[@"ok"] isEqual:@YES]);
  }];
  CHECK(p.seatStyle.count == 3 && [p.seatStyle[@"name"] isEqual:@"小雨"] &&
        [p.seatStyle[@"persona"] isEqual:@"base-style"] && [p.seatStyle[@"override"] isEqual:@"private-style"]);
  hold = NO;
  delayed(@{@"ok":@YES,@"choice":@{@"actionId":@"x"}});
  delayed = nil;
  CHECK(!p.seatStyle);
  CHECK([NSFileManager.defaultManager removeItemAtURL:file error:nil]);
  run(page(@"silent-seven",@"d"),@"resumeSession",@{},@"version_mismatch");
}
static void exactResume() {
  NSString *owner = [@"" stringByPaddingToLength:64 withString:@"c" startingAtIndex:0];
  NSURL *dir = [root URLByAppendingPathComponent:[NSString stringWithFormat:@"PHub-Game-v1/%@/silent-seven",owner]];
  PHGameSession *original = page(@"silent-seven",@"c");
  run(original,@"createSession",spec());
  NSString *name = [[NSFileManager.defaultManager contentsOfDirectoryAtPath:dir.path error:nil] firstObject];
  CHECK([name.pathExtension isEqual:@"active"]);
  NSData *body = [NSData dataWithContentsOfURL:[dir URLByAppendingPathComponent:name]];
  NSMutableData *image = [[[owner stringByAppendingString:name] dataUsingEncoding:NSUTF8StringEncoding] mutableCopy];
  [image appendData:body];
  uint8_t hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(image.bytes, (CC_LONG)image.length, hash);
  NSMutableString *selection = [NSMutableString stringWithFormat:@"%@ ", name.stringByDeletingPathExtension];
  for (uint8_t b : hash) [selection appendFormat:@"%02x", b];
  NSMutableDictionary *newer = spec().mutableCopy;
  newer[@"seed"] = @123;
  run(page(@"silent-seven",@"c"),@"createSession",newer);
  PHGameSession *selected = page(@"silent-seven",@"c");
  CHECK(![selected selectResume:@"../bad"]);
  CHECK([selected selectResume:selection]);
  allow = NO;
  run(selected,@"resumeSession",@{},@"cancelled");
  allow = YES;
  NSDictionary *resumed = run(selected,@"resumeSession",@{})[@"session"];
  CHECK([resumed[@"spec"][@"seed"] isEqual:@711]);
  PHGameSession *stale = page(@"silent-seven",@"c");
  CHECK([stale selectResume:selection]);
  run(stale,@"resumeSession",@{},@"stale_turn");

  // An installed replacement and a later rollback must each find their own game.
  run(page(@"silent-seven",@"f",@"baseline"),@"createSession",spec());
  run(page(@"silent-seven",@"f",@"update"),@"resumeSession",@{},@"version_mismatch");
  run(page(@"silent-seven",@"f",@"update"),@"createSession",spec());
  run(page(@"silent-seven",@"f",@"baseline"),@"resumeSession",@{});
  run(page(@"silent-seven",@"f",@"update"),@"resumeSession",@{});

  // Only explicitly compatible data may be upgraded after fresh consent.
  NSString *oldRelease = @"dec169230342d6b5e43931d4e7be6aff83d0bee3b1eda833924754425b0d4f4d";
  NSString *currentRelease = PHProfile(@"silent-seven")[@"bundle"];
  run(page(@"silent-seven",@"e",oldRelease),@"createSession",spec());
  NSString *scope = [@"" stringByPaddingToLength:64 withString:@"e" startingAtIndex:0];
  NSURL *folder = [root URLByAppendingPathComponent:[NSString stringWithFormat:@"PHub-Game-v1/%@/silent-seven",scope]];
  NSString *file = [NSFileManager.defaultManager contentsOfDirectoryAtPath:folder.path error:nil].firstObject;
  NSURL *save = [folder URLByAppendingPathComponent:file];
  NSData *source = [NSData dataWithContentsOfURL:save];
  run(page(@"silent-seven",@"e",@"unapproved"),@"resumeSession",@{},@"version_mismatch");
  PHGameSession *update = page(@"silent-seven",@"e",currentRelease);
  allow = NO;
  run(update,@"resumeSession",@{},@"cancelled");
  CHECK([[NSData dataWithContentsOfURL:save] isEqual:source]);
  allow = YES;
  run(update,@"resumeSession",@{});
  CHECK([[NSData dataWithContentsOfURL:[save URLByAppendingPathExtension:@"previous"]] isEqual:source]);
  run(page(@"silent-seven",@"e",oldRelease),@"resumeSession",@{},@"version_mismatch");
}

// Optional line protocol for the real TypeScript SDK and silent-seven reducer.
static void bridge() {
  sdkMode = YES;
  PHGameSession *p = page();
  char *line = nullptr; size_t size = 0;
  while (getline(&line,&size,stdin) > 0) @autoreleasepool {
    NSData *wire = [NSData dataWithBytes:line length:strlen(line)];
    NSArray *msg = [NSJSONSerialization JSONObjectWithData:wire options:0 error:nil];
    CHECK(msg.count==2);
    [p invoke:msg[0] request:msg[1] reply:^(NSDictionary *result) {
      NSData *out = [NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
      CHECK(fwrite(out.bytes,1,out.length,stdout) == out.length);
      fputc('\n',stdout); fflush(stdout);
    }];
  }
  free(line);
  CHECK(ballots == 1 && calls > 0);
}
int main(int argc,const char **argv) {
  @autoreleasepool {
    CHECK(argc == 3);
    root = [NSURL fileURLWithPath:@(argv[1]) isDirectory:YES];
    if (!strcmp(argv[2],"bridge")) bridge();
    else {
      exercise();
      exactResume();
      roleBinding();
      puts("PASS game session validation, isolation, resume, sealed ballots, replay, expiry and cancellation");
    }
  }
  return 0;
}
