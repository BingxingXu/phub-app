#import "../lynx/PHCoachPipe.h"
#include <cassert>

static NSString *json(NSDictionary *object) {
  NSData *bytes = [NSJSONSerialization dataWithJSONObject:object options:0 error:nil];
  return [[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding];
}
static NSString *frame(NSDictionary *object) {
  return [[json(object) dataUsingEncoding:NSUTF8StringEncoding] base64EncodedStringWithOptions:0];
}
static void tick() {
  [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:.1]];
}

@interface FastPipe : PHCoachPipe
@end
@implementation FastPipe
- (NSTimeInterval)timeoutFor:(NSString *)op { (void)op; return .025; }
@end

int main() {
  @autoreleasepool {
    NSMutableArray<NSDictionary *> *sent = [NSMutableArray array], *responses = [NSMutableArray array];
    NSMutableArray<NSArray *> *events = [NSMutableArray array];
    __block BOOL visible = YES, bound = YES;
    __block NSInteger revision = 4;
    __block NSUInteger prompts = 0;
    __block void (^decide)(BOOL);
    PHCoachPipe *pipe = [[FastPipe alloc] initWithForeground:^BOOL{ return visible; }
        validSession:^BOOL(NSString *handle,NSNumber *expected) {
          return bound && [handle isEqual:@"session"] && (!expected || expected.integerValue == revision);
        } consent:^(void (^answer)(BOOL)) {
          prompts++;
          decide = answer;
        } send:^(NSString *encoded) {
          NSData *bytes = [[NSData alloc] initWithBase64EncodedString:encoded options:0];
          NSDictionary *packet = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
          assert([[NSUUID alloc] initWithUUIDString:packet[@"id"]]);
          assert([[NSUUID alloc] initWithUUIDString:packet[@"stream"]]);
          assert(!packet[@"handle"] && !packet[@"expectedRevision"]);
          [sent addObject:packet];
        } emit:^(NSString *event,NSString *value) {
          [events addObject:@[event,value]];
        }];
    PHCoachReply collect = ^(NSDictionary *response) { [responses addObject:response]; };
    void (^invoke)(NSString *,NSDictionary *) = ^(NSString *op,NSDictionary *fields) {
      NSMutableDictionary *message = [@{@"protocolVersion":@1} mutableCopy];
      [message addEntriesFromDictionary:fields];
      [pipe invoke:op request:json(message) reply:collect];
    };
    void (^ack)(NSDictionary *) = ^(NSDictionary *packet) {
      [pipe receive:frame(@{@"id":packet[@"id"],@"ok":@YES})];
    };
    BOOL (^failed)(NSString *) = ^BOOL(NSString *code) {
      return [responses.lastObject[@"ok"] isEqual:@NO] &&
          [responses.lastObject[@"error"][@"code"] isEqual:code];
    };
    NSString *prepare = @"prepareLiveCoach", *start = @"startLiveCoach";
    NSString *update = @"updateLiveCoach", *stop = @"stopLiveCoach";
    NSDictionary *snapshot = @{@"state":@{@"回合":@4},@"event":@"公开投票",@"announce":@YES};
    NSDictionary *input = @{@"handle":@"session",@"snapshot":snapshot,@"expectedRevision":@4};
    invoke(prepare,@{@"protocolVersion":@YES});
    assert(failed(@"version_mismatch"));
    invoke(start,@{@"snapshot":snapshot});
    assert(failed(@"closed"));
    invoke(start,@{@"handle":@"foreign",@"snapshot":snapshot,@"expectedRevision":@4});
    assert(failed(@"closed"));
    invoke(start,@{@"handle":@"session",@"snapshot":snapshot,@"expectedRevision":@5});
    assert(failed(@"stale_turn"));
    NSString *large = [@"字" stringByPaddingToLength:345 withString:@"字" startingAtIndex:0];
    for (id bad in @[@{},@{@"state":@[]},@{@"state":@{},@"extra":@0},
          @{@"state":@{},@"announce":@1},@{@"state":@{},@"announce":@YES},
          @{@"state":@{},@"event":@" "},@{@"state":@{@"value":large}}]) {
      invoke(start,@{@"handle":@"session",@"snapshot":bad,@"expectedRevision":@4});
      assert(failed(@"invalid_value"));
    }
    assert(!prompts && !sent.count);

    invoke(prepare,@{});
    decide(NO);
    assert([responses.lastObject[@"granted"] isEqual:@NO]);
    invoke(start,input);
    decide(NO);
    assert(failed(@"consent_required"));
    invoke(start,input);
    revision++;
    decide(YES);
    assert(failed(@"closed") && !sent.count);
    revision--;
    invoke(prepare,@{});
    decide(YES);
    assert(prompts == 4 && !sent.count && [responses.lastObject[@"granted"] isEqual:@YES]);
    invoke(start,input);
    assert(prompts == 4 && sent.count == 1);
    NSDictionary *first = sent.lastObject;
    NSString *stream = first[@"stream"];
    assert(first.count == 4 && [first[@"op"] isEqual:@"start"] && [first[@"snapshot"] isEqual:snapshot]);
    NSDictionary *caption = @{@"stream":stream,@"event":@"caption",@"value":@"字幕"};
    [pipe receive:frame(caption)];
    [pipe receive:@"bad base64"];
    [pipe receive:frame(@{@"id":@"stale",@"ok":@YES})];
    assert(!events.count);
    invoke(start,input);
    assert(failed(@"busy"));
    ack(first);
    assert([responses.lastObject[@"stream"] isEqual:stream] && [responses.lastObject[@"ok"] isEqual:@YES]);
    NSUInteger replies = responses.count;
    ack(first);
    [pipe receive:frame(@{@"stream":@"other",@"event":@"caption",@"value":@"stale"})];
    assert(replies == responses.count && !events.count);
    [pipe receive:frame(caption)];
    assert(events.count == 1 && [events.lastObject.firstObject isEqual:@"hostLiveCaption"]);
    assert([events.lastObject.lastObject isEqual:[stream stringByAppendingString:@"|字幕"]]);

    NSDictionary *stopFields = @{@"stream":stream,@"handle":@"session"};
    NSDictionary *(^change)(NSNumber *) = ^NSDictionary *(NSNumber *seq) {
      return @{@"stream":stream,@"handle":@"session",@"snapshot":snapshot,@"seq":seq};
    };
    invoke(update,change(@YES));
    assert(failed(@"invalid_value"));
    invoke(stop,@{@"stream":stream,@"handle":@"wrong"});
    assert(failed(@"closed"));
    invoke(update,change(@1));
    NSDictionary *packet = sent.lastObject;
    assert(packet.count == 5 && [packet[@"op"] isEqual:@"update"] && [packet[@"seq"] isEqual:@1]);
    ack(packet);
    invoke(update,change(@1));
    assert(failed(@"stale_turn"));
    invoke(update,change(@2));
    packet = sent.lastObject;
    invoke(stop,stopFields);
    assert(failed(@"cancelled") && sent.lastObject.count == 3 && [sent.lastObject[@"op"] isEqual:@"stop"]);
    replies = responses.count;
    ack(packet);
    [pipe receive:frame(caption)];
    assert(events.count == 1 && responses.count == replies);
    ack(sent.lastObject);
    assert([responses.lastObject[@"ok"] isEqual:@YES] && events.count == 2);
    assert([events.lastObject.firstObject isEqual:@"hostLiveEnded"] && [events.lastObject.lastObject isEqual:stream]);

    invoke(start,input);
    assert(prompts == 5); // Prepared authority was consumed once.
    decide(YES);
    packet = sent.lastObject;
    assert(![packet[@"stream"] isEqual:stream]);
    ack(packet);
    [pipe receive:frame(caption)];
    assert(events.count == 2);
    [pipe receive:frame(@{@"event":@"ended",@"stream":packet[@"stream"],@"value":@""})];
    assert(events.count == 3 && [events.lastObject.lastObject isEqual:packet[@"stream"]]);
    [pipe receive:frame(@{@"event":@"ended",@"stream":packet[@"stream"],@"value":@""})];
    assert(events.count == 3);

    invoke(start,input);
    decide(YES);
    packet = sent.lastObject;
    tick();
    assert(failed(@"timeout") && [sent.lastObject[@"op"] isEqual:@"stop"]);
    assert([sent.lastObject[@"stream"] isEqual:packet[@"stream"]]);
    replies = responses.count;
    ack(packet);
    assert(responses.count == replies && !responses.lastObject[@"stream"]);
    invoke(start,input);
    void (^oldConsent)(BOOL) = decide;
    [pipe revoke];
    NSUInteger count = sent.count;
    invoke(start,input);
    oldConsent(YES);
    assert(sent.count == count);
    decide(YES);
    packet = sent.lastObject;
    [pipe revoke];
    assert(failed(@"cancelled") && [sent.lastObject[@"op"] isEqual:@"stop"]);
    replies = responses.count;
    ack(packet);
    assert(responses.count == replies);

    invoke(start,input);
    decide(YES);
    [pipe receive:frame(@{@"id":sent.lastObject[@"id"],@"ok":@1})];
    assert(failed(@"invalid_response"));
    invoke(start,input);
    decide(YES);
    [pipe receive:frame(@{@"id":sent.lastObject[@"id"],@"ok":@NO,@"code":@"untrusted diagnostic"})];
    assert(failed(@"unavailable"));
    invoke(start,input);
    decide(YES);
    ack(sent.lastObject);
    packet = sent.lastObject;
    visible = NO;
    [pipe receive:frame(@{@"stream":packet[@"stream"],@"event":@"caption",@"value":@"stale"})];
    assert([sent.lastObject[@"op"] isEqual:@"stop"] && events.count == 4);
    assert([events.lastObject.firstObject isEqual:@"hostLiveEnded"]);
    [pipe receive:frame(@{@"stream":packet[@"stream"],@"event":@"caption",@"value":@"stale"})];
    assert(events.count == 4);
    visible = YES;
    invoke(start,input);
    decide(YES);
    bound = NO;
    ack(sent.lastObject);
    assert(failed(@"cancelled") && [sent.lastObject[@"op"] isEqual:@"stop"]);
    bound = YES;
    visible = NO;
    invoke(prepare,@{});
    assert(failed(@"closed"));
    visible = YES;
    invoke(prepare,@{});
    count = sent.count;
    tick();
    assert(failed(@"timeout"));
    decide(YES);
    assert(sent.count == count);
    invoke(start,input);
    assert(sent.count == count);
    decide(YES);
    packet = sent.lastObject;
    [pipe close];
    assert(failed(@"closed") && [sent.lastObject[@"op"] isEqual:@"stop"]);
    replies = responses.count;
    ack(packet);
    decide(YES);
    tick();
    assert(responses.count == replies);
    invoke(start,input);
    assert(failed(@"closed"));
    puts("PASS CoachPipe consent, session, snapshots, ordering, captions, hangup, timeout, revoke, close and late replies");
  }
}
