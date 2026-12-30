#import "../PHDirect.h"
#include <cassert>

// PHDirect still decides authorization. This subclass only delivers bytes
// from a local synthetic test clip, replacing all DNS and network work.
@interface LocalMovie : PHDirect
@property NSData *bytes;
@property BOOL delay;
@property BOOL oversize;
@property(copy) dispatch_block_t pending;
@property NSInteger reads, aborts;
@end
@implementation LocalMovie
- (dispatch_block_t)readSource:(NSDictionary *)source from:(long long)start to:(long long)end reply:(PHBytes)reply {
  NSString *address = source[@"src"];
  assert(source.count == 1 && [self validateSources:@[source] primary:address]);
  assert(start >= 0 && start < (long long)_bytes.length && end - start < 512*1024);
  ++_reads;
  long long total = _oversize ? (64LL << 20) + 1 : (long long)_bytes.length;
  end = MIN(MIN((long long)_bytes.length-1,end),start+8191);
  NSData *chunk = [_bytes subdataWithRange:NSMakeRange(start,end-start+1)];
  NSString *range = [NSString stringWithFormat:@"bytes %lld-%lld/%lld",start,end,total];
  NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:[NSURL URLWithString:address]
      statusCode:206 HTTPVersion:@"HTTP/1.1"
      headerFields:@{@"Content-Range":range,@"Content-Type":@"video/mp4"}];
  dispatch_block_t deliver = ^{ reply(chunk,response); };
  if (_delay) _pending = deliver;
  else dispatch_async(dispatch_get_main_queue(),deliver);
  return ^{ self.aborts++; };
}
@end

static void until(BOOL (^done)(void)) {
  NSDate *limit = [NSDate dateWithTimeIntervalSinceNow:6];
  while (!done() && limit.timeIntervalSinceNow > 0)
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:.01]];
  assert(done());
}

int main(int argc,char **argv) {
  @autoreleasepool {
    __block BOOL permit = NO;
    __block NSInteger prompts = 0;
    LocalMovie *page = [[LocalMovie alloc] initWithOwner:[@"a" stringByPaddingToLength:64 withString:@"a" startingAtIndex:0]
      appID:@"fixture" preview:YES manifest:@{@"mediaDomains":@[@"video.example.com"]}
      hosts:[NSSet setWithObject:@"video.example.com"] consent:^(NSArray *origins,BOOL persist,void (^answer)(BOOL)) {
        assert(origins.count == 1 && !persist);
        ++prompts;
        answer(permit);
      }];
    [page restrictToMemory];
    assert(page.available);
    PHDirectPlayer *controller = [[PHDirectPlayer alloc] initWithContext:page];
    NSString *src = @"https://video.example.com/local.mp4";
    // Public test inputs from plugins/phub_media/native/tests/fixture.sh.
    NSString *kid = @"00112233445566778899aabbccddeeff";
    NSString *key = @"0123456789abcdef0123456789abcdef";
    __block NSInteger failures = 0;
    controller.onFailure = ^{ failures++; };
    auto load = ^(NSString *secret,NSString *identifier,NSString *sources,NSString *tracks) {
      [controller load:src sources:sources tracks:tracks playbackID:@"local" cencKey:secret cencKid:identifier];
    };
    load(nil,kid,nil,nil);
    load(key,nil,nil,nil);
    load(@"",kid,nil,nil);
    load(key,@"zz112233445566778899aabbccddeeff",nil,nil);
    load(key,kid,@"[]",nil);
    load(key,kid,nil,@"{}");
    assert(failures == 6 && !page.reads && !prompts && !controller.player.currentItem);
    __block NSDictionary *support;
    [page invoke:@"getVideoSupport" arguments:@[] reply:^(NSDictionary *value) { support = value[@"capabilities"]; }];
    assert(support);
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
    assert(argc == 3 && [support[@"clearKey"] isEqual:@1] && [support[@"clearKeyQuality"] isEqual:@1]);
    page.bytes = [NSData dataWithContentsOfFile:@(argv[1])];
    NSData *plain = [NSData dataWithContentsOfFile:@(argv[2])];
    assert(page.bytes.length > 8192 && plain.length > 8192);
    load(key,kid,nil,nil);
    assert(failures == 7 && prompts == 1 && !page.reads);
    permit = YES;
    page.delay = YES;
    load(key,kid,nil,nil);
    assert(page.pending && !controller.player.currentItem);
    [controller stop];
    page.pending();
    page.pending = nil;
    assert(page.aborts == 1 && !controller.player.currentItem);
    load(key,kid,nil,nil);
    [page revoke];
    page.pending();
    page.pending = nil;
    assert(page.aborts == 2 && !controller.player.currentItem);
    load(key,kid,nil,nil);
    [controller updateQualityMenu:@"{}"];
    assert(page.aborts == 3 && !controller.player.currentItem);
    load(key,kid,nil,nil);
    dispatch_block_t retired = page.pending;
    [controller load:@"https://video.example.com/next.mp4" sources:nil tracks:nil playbackID:@"next"
             cencKey:key cencKid:kid];
    assert(page.aborts == 4 && page.pending != retired);
    NSInteger reads = page.reads;
    retired();
    assert(page.reads == reads && !controller.player.currentItem);
    [controller stop];
    page.pending = nil;
    page.delay = NO;
    NSInteger before = failures;
    page.oversize = YES;
    load(key,kid,nil,nil);
    until(^BOOL { return failures > before; });
    assert(page.reads == reads + 1 && !controller.player.currentItem);
    page.oversize = NO;
    before = failures;
    load(key,@"ff112233445566778899aabbccddeeff",nil,nil);
    until(^BOOL { return failures > before; });
    assert(!controller.player.currentItem);
    NSData *licensed = page.bytes;
    page.bytes = plain;
    before = failures;
    load(key,kid,nil,nil);
    until(^BOOL { return failures > before; });
    assert(!controller.player.currentItem);
    page.bytes = licensed;
    before = failures;
    load(key,kid,nil,nil);
    until(^BOOL { return controller.player.currentItem.status == AVPlayerItemStatusReadyToPlay || failures > before; });
    assert(failures == before);
    [controller play];
    until(^BOOL { return CMTimeGetSeconds(controller.player.currentTime) > .15; });
    [controller pause];
    [controller seek:CMTimeMake(1000,1000)];
    until(^BOOL { return fabs(CMTimeGetSeconds(controller.player.currentTime) - 1) < .08; });
    // Complete only a requested level. A failed second switch must restore
    // the prior approved item without exporting it or changing pause/position.
    __block NSString *token = nil, *eventName = nil;
    controller.onQualityEvent = ^(NSString *name, NSDictionary *detail) {
      assert(!detail[@"src"] && !detail[@"clearKey"]);
      eventName = name;
      token = detail[@"token"];
    };
    [controller updateQualityMenu:@"{\"current\":\"sd\",\"options\":[{\"id\":\"sd\",\"label\":\"360P\"},{\"id\":\"hd\",\"label\":\"720P\"}]}"];
    auto change = ^(NSString *level, BOOL valid) {
      [controller selectQuality:level reply:nil];
      assert(token.length && [eventName isEqual:@"qualityrequest"]);
      NSMutableDictionary *response = [@{@"action":@"resolve",@"token":token,@"src":src} mutableCopy];
      if (valid) response[@"clearKey"] = @{@"key":key,@"kid":kid};
      NSData *data = [NSJSONSerialization dataWithJSONObject:response options:0 error:nil];
      [controller quality:[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]
                    reply:^(__unused NSDictionary *result) {}];
      until(^BOOL { return ![eventName isEqual:@"qualityrequest"]; });
    };
    change(@"hd", NO);
    assert([eventName isEqual:@"qualityerror"]);
    change(@"hd", YES);
    assert([eventName isEqual:@"qualitychange"] && !controller.player.rate);
    page.oversize = YES;
    change(@"sd", YES);
    assert([eventName isEqual:@"qualityerror"]);
    page.oversize = NO;
    until(^BOOL { return controller.player.currentItem.status == AVPlayerItemStatusReadyToPlay &&
      fabs(CMTimeGetSeconds(controller.player.currentTime) - 1) < .1; });
    assert(!controller.player.rate && failures == before);
    NSDictionary *state = [PHDirectPlayer downloads:page action:@"read" key:@""];
    assert(!state[@"candidate"] && !state[@"authorizedSourceId"]);
    [page revoke];
    assert(!controller.player.currentItem);
    puts("PASS authorized local movie, size cap, play, pause, seek, no export, source replacement, cancellation and revocation");
#else
    (void)argc; (void)argv; (void)until;
    load(key,kid,nil,nil);
    assert(!support[@"clearKey"] && failures == 7 && !prompts && !page.reads && !controller.player.currentItem);
    puts("PASS unavailable capability and fail-closed attributes");
#endif
    [controller close];
    [page close];
  }
}
