#import "../PHDirect.h"
#import "../PHMacVideo.h"
#import "../PHPinnedTransfer.h"
#include <cassert>

// A real AVURLAsset, AVPlayerItem and decoder. Only the network boundary is
// substituted, using local bytes and reserved hostnames. No credentials or I/O.
@interface Fixture : PHDirect
@property(copy) NSString *libraryOwner;
@property NSData *data;
@property BOOL rejectHigh;
@property NSUInteger liveReads, keyReads;
@property NSData *audio;
@property NSData *mixed;
@property NSUInteger audioReads;
@property BOOL failAudio;
@property BOOL delayAudio;
@property(copy) PHBytes delayed;
@property NSUInteger cancelled;
@property NSUInteger primaryReads;
@property NSUInteger backupReads;
@property BOOL visitedLaterRange;
@end

@implementation Fixture
- (NSString *)downloadOwner { return _libraryOwner; }
- (dispatch_block_t)readHLS:(NSString *)address limit:(NSUInteger)limit offset:(int64_t)offset reply:(PHBytes)reply {
  NSURL *url=[NSURL URLWithString:address];
  assert([url.host isEqual:@"backup.example.com"]);
  NSData *data=nil;
  if ([url.path isEqual:@"/live.m3u8"]) {
    NSUInteger seq=MIN(1,_liveReads/2);
    ++_liveReads;
    data=[[NSString stringWithFormat:@"#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:%lu\n"
           @"#EXT-X-MAP:URI=\"low-init.mp4\"\n#EXTINF:2,\nlow%lu.m4s\n%@",
           seq,seq,_liveReads>3 ? @"#EXT-X-ENDLIST\n" : @""] dataUsingEncoding:NSUTF8StringEncoding];
  } else if ([url.path isEqual:@"/master.m3u8"]) {
    data=[@"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180\nlow.m3u8\n"
          @"#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=640x360\nhigh.m3u8\n"
          dataUsingEncoding:NSUTF8StringEncoding];
  } else if (!_rejectHigh || ![url.path isEqual:@"/high.m3u8"]) {
    data=[NSData dataWithContentsOfFile:[@"build/apple-direct/" stringByAppendingString:url.lastPathComponent]];
  }
  if ([url.lastPathComponent hasPrefix:@"key"]) ++_keyReads;
  NSDictionary *headers=@{};
  if (offset>=0) {
    headers=@{@"Content-Range":[NSString stringWithFormat:@"bytes %lld-%lld/%lu",offset,offset+(int64_t)limit-1,data.length]};
    data=[data subdataWithRange:NSMakeRange(offset,limit)];
  }
  assert(data.length<=limit);
  dispatch_async(dispatch_get_main_queue(), ^{
    reply(data,[[NSHTTPURLResponse alloc] initWithURL:url statusCode:data ? (offset>=0 ? 206 : 200) : 404 HTTPVersion:@"HTTP/1.1" headerFields:headers]);
  });
  return nil;
}
- (dispatch_block_t)readSource:(NSDictionary *)source from:(long long)start to:(long long)end reply:(PHBytes)reply {
  NSURL *url = [NSURL URLWithString:source[@"src"]];
  assert([self validateSources:@[source] primary:source[@"src"]]);
  assert(start >= 0 && end >= start && end-start < 512*1024);
  assert([source[@"headers"][@"Referer"] isEqual:@"https://app.example.com/"]);
  if ([url.host isEqual:@"primary.example.com"]) {
    ++_primaryReads;
    dispatch_async(dispatch_get_main_queue(), ^{ reply(nil,nil); });
    return nil;
  }
  BOOL audio = [url.host isEqual:@"audio.example.com"];
  if (audio) {
    assert([source[@"headers"][@"User-Agent"] isEqual:@"AudioOnly"]);
    ++_audioReads;
    if (_delayAudio) {
      _delayed = [reply copy];
      return ^{ self.cancelled++; };
    }
    if (_failAudio) {
      dispatch_async(dispatch_get_main_queue(), ^{ reply(nil,nil); });
      return nil;
    }
  } else {
    assert([source[@"headers"][@"User-Agent"] isEqual:@"PHubFixture"]);
    assert([url.host isEqual:@"backup.example.com"]);
    ++_backupReads;
    if (start >= 512*1024) _visitedLaterRange = YES;
  }
  NSData *file = audio ? _audio : [url.path isEqual:@"/mixed.mp4"] ? _mixed : _data;
  long long total = file.length;
  end = MIN(end,total-1);
  if (start > end) { reply(nil,nil); return nil; }
  NSData *chunk = [file subdataWithRange:NSMakeRange(start, end-start+1)];
  NSString *range = [NSString stringWithFormat:@"bytes %lld-%lld/%lld",start,end,total];
  NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:url statusCode:206 HTTPVersion:@"HTTP/1.1"
      headerFields:@{@"Content-Range":range,@"Content-Type":audio ? @"audio/mp4" : @"video/mp4"}];
  dispatch_async(dispatch_get_main_queue(), ^{ reply(chunk,response); });
  return nil;
}
@end

static void waitFor(BOOL (^condition)(void), int line=__builtin_LINE()) {
  NSDate *limit = [NSDate dateWithTimeIntervalSinceNow:8];
  while (!condition() && limit.timeIntervalSinceNow > 0) {
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
  }
  if (!condition()) fprintf(stderr,"player condition timed out at line %d\n",line);
  assert(condition());
}

int main(int argc, char **argv) {
  @autoreleasepool {
    assert(argc == 4);
    NSURL *api = [NSURL URLWithString:@"https://app.example.com/"];
    NSArray *(^cookies)(NSString *) = ^NSArray *(NSString *name) {
      NSString *line = [name stringByAppendingString:@"=123456789; Path=/; Secure"];
      return [NSHTTPCookie cookiesWithResponseHeaderFields:@{@"Set-Cookie":line} forURL:api];
    };
    NSArray *identity = cookies(@"ExampleUserID");
    assert(identity.count == 1);
    NSData *profile = [@"{\"data\":{\"mid\":123456789}}" dataUsingEncoding:NSUTF8StringEncoding];
    assert(PHCheckedResponse(profile,NO,YES,identity));
    assert(!PHCheckedResponse(profile,NO,YES,[identity arrayByAddingObjectsFromArray:cookies(@"session")]));
    for (NSString *body in @[@"{\"mid\":\"123456789\"}",@"{\"other\":123456789}",
        @"{\"url\":\"?x=123456789\"}",@"{\"url\":\"?x=%3123456789\"}"]) {
      assert(!PHCheckedResponse([body dataUsingEncoding:NSUTF8StringEncoding],NO,YES,identity));
    }
    // Even if a supplied DNS record were unsafe, the actual socket guard
    // rejects the reserved loopback peer before creating a connection.
    __block BOOL blocked = NO;
    PHPinnedFetch([NSURLRequest requestWithURL:[NSURL URLWithString:@"https://app.example.com/"]],
        @[@"127.0.0.1"], @"direct", 64, ^(NSData *bytes,NSHTTPURLResponse *response) {
          assert(!bytes && !response);
          blocked = YES;
        });
    waitFor(^BOOL { return blocked; });
    NSDictionary *manifest = @{@"networkGroups":@[@{@"id":@"login",@"origins":@[@"https://app.example.com"]}],
        @"mediaDomains":@[@"*.example.com"]};
    Fixture *(^make)(NSString *) = ^Fixture *(NSString *owner) {
      Fixture *fixture = [[Fixture alloc] initWithOwner:owner appID:@"sample" preview:YES manifest:manifest
        hosts:[NSSet setWithObject:@"app.example.com"] consent:^(NSArray *origins, BOOL persist, void (^answer)(BOOL)) {
          assert(!persist && origins.count);
          answer(YES);
        }];
      [fixture restrictToMemory];
      assert(fixture.available);
      return fixture;
    };
    {
      Fixture *host=make(@"stream");
      PHDirectPlayer *live=[[PHDirectPlayer alloc] initWithContext:host];
      [live load:@"https://backup.example.com/pair.m3u8" sources:nil tracks:nil playbackID:@"pair"];
      waitFor(^BOOL { return live.player.currentItem.status==AVPlayerItemStatusReadyToPlay; });
      assert([live.player.currentItem.asset isKindOfClass:AVComposition.class]);
      assert(live.player.currentItem.asset.tracks.count==2);
      [live play];
      waitFor(^BOOL { return CMTimeGetSeconds(live.player.currentTime)>.15; });
#if PH_MEDIA_HAS_CLEAR_KEY
      [live load:@"https://backup.example.com/combined.m3u8" sources:nil tracks:nil playbackID:@"encrypted"];
      waitFor(^BOOL { return live.player.currentItem.status==AVPlayerItemStatusReadyToPlay; });
      [live seek:CMTimeMake(25,10)];
      [live play];
      waitFor(^BOOL { return CMTimeGetSeconds(live.player.currentTime)>2.7; });
      assert(host.keyReads>=2 && live.player.currentItem.asset.tracks.count==2);
      puts("AVPlayer HLS ADTS audio / AES-128 rotation / implicit and explicit IV / ranges passed");
#endif
      [live load:@"https://backup.example.com/multilive.m3u8" sources:nil tracks:nil playbackID:@"switch"];
      waitFor(^BOOL { return live.player.currentItem.status==AVPlayerItemStatusReadyToPlay; });
      [live seek:CMTimeMake(25,10)];
      waitFor(^BOOL { return CMTimeGetSeconds(live.player.currentTime)>2.4; });
      for (NSString *target in @[@"180",@"360"]) {
        __block NSDictionary *result=nil;
        [live selectQuality:target reply:^(NSDictionary *r){ result=r; }];
        waitFor(^BOOL { return result!=nil; });
        assert([result[@"success"] boolValue] && live.player.rate==0);
        assert(live.player.currentItem.asset.tracks.count==2);
        assert(live.player.currentItem.presentationSize.height==target.intValue);
        assert(fabs(CMTimeGetSeconds(live.player.currentTime)-.5)<.15);
      }
      puts("AVPlayer live quality switch with independent audio sequences passed");
      __block NSUInteger ends=0;
      live.onEnded=^(NSDictionary *event) {
        assert([event[@"playbackId"] isEqual:@"stream"] && host.liveReads==4);
        ++ends;
      };
      [live load:@"https://backup.example.com/live.m3u8" sources:nil tracks:nil playbackID:@"stream"];
      [live play];
      waitFor(^BOOL { return ends>0; });
      assert(ends==1);
      [live close];
      puts("AVPlayer HLS external audio / live refresh / one final ended passed");
    }
    {
      Fixture *hlsHost=make(@"hls");
      PHDirectPlayer *hls=[[PHDirectPlayer alloc] initWithContext:hlsHost];
      __block NSArray *choices=nil;
      __block NSString *current=nil;
      hls.onQualityMenu=^(NSArray *rows,NSString *selected){ choices=rows; current=selected; };
      [hls load:@"https://backup.example.com/master.m3u8" sources:nil tracks:nil playbackID:@"episode"];
      [hls updateQualityMenu:nil];
      waitFor(^BOOL { return hls.player.currentItem.status==AVPlayerItemStatusReadyToPlay; });
      assert(([[choices valueForKey:@"id"] isEqual:@[@"auto",@"360",@"180"]]));
      assert([current isEqual:@"auto"] && CMTimeGetSeconds(hls.player.currentItem.duration)>3.9);
      [hls seek:CMTimeMake(25,10)];
      waitFor(^BOOL { return CMTimeGetSeconds(hls.player.currentTime)>2.4; });
      for (NSString *target in @[@"180",@"360",@"auto",@"180"]) {
        __block NSDictionary *result=nil;
        [hls selectQuality:target reply:^(NSDictionary *r) { result=r; }];
        waitFor(^BOOL { return result!=nil; });
        assert([result[@"success"] boolValue] && [current isEqual:target]);
        assert(hls.player.rate==0 && fabs(CMTimeGetSeconds(hls.player.currentTime)-2.5)<.15);
        if (![target isEqual:@"auto"]) assert(hls.player.currentItem.presentationSize.height==target.intValue);
      }
      [hls.player setRate:1.25f];
      waitFor(^BOOL { return hls.player.rate>1.2; });
      __block NSDictionary *switched=nil;
      [hls selectQuality:@"360" reply:^(NSDictionary *r){ switched=r; }];
      waitFor(^BOOL { return switched!=nil; });
      assert([switched[@"success"] boolValue] && hls.player.rate>1.2);
      [hls pause];
      switched=nil;
      [hls selectQuality:@"180" reply:^(NSDictionary *r){ switched=r; }];
      waitFor(^BOOL { return switched!=nil; });
      assert([switched[@"success"] boolValue]);
      hlsHost.rejectHigh=YES;
      __block NSDictionary *failure=nil;
      [hls selectQuality:@"360" reply:^(NSDictionary *r){ failure=r; }];
      waitFor(^BOOL { return failure && hls.player.currentItem.status==AVPlayerItemStatusReadyToPlay; });
      assert(![failure[@"success"] boolValue] && [current isEqual:@"180"]);
      [hlsHost revoke];
      assert(!hls.player.currentItem);
      puts("AVPlayer HLS auto / 180 / 360 / seek / rollback / revoke passed");
    }
    Fixture *host = make(@"owner1");
    Fixture *other = make(@"owner2");
    [host invoke:@"getVideoSupport" arguments:@[] reply:^(NSDictionary *value) {
      assert([value[@"qualityVersion"] isEqual:@1]);
    }];
    [host invoke:@"getNetworkSupport" arguments:@[] reply:^(NSDictionary *value){
      assert([value[@"ok"] boolValue] && !value[@"capabilities"][@"securePersistence"]);
    }];
    [host invoke:@"createNetworkSession" arguments:@[@"https://app.example.com",@"{\"group\":\"login\",\"persist\":true}"]
         reply:^(NSDictionary *value){ assert(![value[@"ok"] boolValue]); }];
    host.data = [NSData dataWithContentsOfFile:@(argv[1])];
    assert(host.data.length > 512*1024);
    NSString *primary = @"https://primary.example.com/clip.mp4";
    NSDictionary *headers = @{@"Referer":@"https://app.example.com/",@"User-Agent":@"PHubFixture"};
    NSArray *sources = @[@{@"src":primary, @"headers":headers},
        @{@"src":@"https://backup.example.com/clip.mp4",@"headers":headers}];
    NSData *json = [NSJSONSerialization dataWithJSONObject:sources options:0 error:nil];
    PHDirectPlayer *controller = [[PHDirectPlayer alloc] initWithContext:host];
    AVPlayer *player = controller.player;
    PHMacVideo *surface = [PHMacVideo new];
    NSView *inlineRoot = [[NSView alloc] initWithFrame:NSMakeRect(0,0,640,360)];
    [inlineRoot addSubview:surface];
    surface.frame = inlineRoot.bounds;
    surface.player = player;
    surface.controller = controller;
    surface.controlsStyle = AVPlayerViewControlsStyleDefault;
    controller.onQualityMenu = ^(NSArray *options,NSString *current){ [surface displayQualities:options current:current]; };
    [surface layoutSubtreeIfNeeded];
    PHDanmakuView *overlay = surface.danmaku;
    assert(overlay.superview && overlay.bounds.size.width > 0 && overlay.bounds.size.height > 0);
    __block NSArray *labels;
    controller.onDanmaku = ^(AVPlayerItem *item,NSArray *rows) {
      [overlay displayItem:item rows:rows];
      labels = rows;
    };
    __block double position = -1;
    controller.onTimeUpdate = ^(double current, double duration) {
      assert(isfinite(current) && current >= 0 && isfinite(duration) && duration > 0);
      position = current;
    };
    controller.onFailure = ^{ assert(!"AVPlayer failed on the local backup"); };
    [controller load:primary sources:[[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding]];
    assert(![other validateSources:sources primary:primary]);
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && CMTimeGetSeconds(player.currentTime) > .05; });
    assert(host.primaryReads && host.backupReads && player.muted);
    [other revoke];
    assert([host validateSources:sources primary:primary]);
    [player pause];
    __block BOOL sought = NO;
    [player seekToTime:CMTimeMakeWithSeconds(1,600) toleranceBefore:kCMTimeZero toleranceAfter:kCMTimeZero
        completionHandler:^(BOOL finished){ sought = finished; }];
    waitFor(^BOOL { return sought && fabs(position-1) < 0.1; });
    assert(player.rate == 0 && fabs(CMTimeGetSeconds(player.currentTime)-1) < 0.1);
    // A confirmation belongs to one ready player on one authorized page.
    NSString *random = [NSUUID.UUID.UUIDString.lowercaseString stringByReplacingOccurrencesOfString:@"-" withString:@""];
    host.libraryOwner = [random stringByAppendingString:random];
    NSURL *library = [[NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory inDomains:NSUserDomainMask].firstObject
        URLByAppendingPathComponent:[@"PHub/Videos-v1" stringByAppendingPathComponent:host.libraryOwner]];
    NSDictionary *(^command)(NSString *,NSString *) = ^NSDictionary *(NSString *op, NSString *key) {
      return [PHDirectPlayer downloads:host action:op key:key];
    };
    NSString *old = command(@"read",@"")[@"candidate"];
    assert(old && !command(@"download",NSUUID.UUID.UUIDString));
    // Bind the existing, paused AVPlayer. The online handle never authorizes a download.
    NSString *online = command(@"read",@"")[@"authorizedSourceId"];
    assert(online && ![online isEqual:old] && !command(@"download",online));
    auto control = ^NSDictionary *(NSString *handle, NSString *op, NSString *value, NSNumber *jumps) {
      NSString *action = [NSString stringWithFormat:@"player:%@:%@:%@:%@",host.libraryOwner,op,value,jumps];
      return command(action,handle);
    };
    NSDictionary *attached = control(online,@"state",@"0",@0);
    assert([attached[@"type"] isEqual:@"paused"] && [attached[@"positionMs"] integerValue] == 1000);
    NSNumber *beforeSeek = attached[@"jumps"];
    assert(!control(old,@"play",@"0",beforeSeek) && !control(primary,@"play",@"0",beforeSeek));
    assert(!command(@"player:wrong:play:0:0",online) && !control(online,@"watch",@"0",beforeSeek));
    assert(!control(online,@"volume",@"2",beforeSeek) && !control(online,@"seek",@"-1",beforeSeek));
    assert(control(online,@"volume",@"0.45",beforeSeek) && fabs(player.volume-.45)<.01 && player.muted);
    assert(control(online,@"speed",@"1.5",beforeSeek) && !player.rate);
    assert(control(online,@"play",@"0",beforeSeek));
    waitFor(^BOOL { return player.rate == 1.5 && CMTimeGetSeconds(player.currentTime)>1.1; });
    assert(control(online,@"pause",@"0",beforeSeek) && player.rate == 0);
    assert(control(online,@"seek",@"1500",beforeSeek));
    waitFor(^BOOL { return ![control(online,@"state",@"0",@0)[@"jumps"] isEqual:beforeSeek] &&
      fabs(CMTimeGetSeconds(player.currentTime)-1.5)<.01; });
    assert([control(online,@"play",@"0",beforeSeek)[@"stale"] boolValue] && player.rate == 0);
    puts("PASS authorized item binding, state, mute, speed, play, pause, seek, stale writes and URL rejection");
    NSString *(^encode)(id) = ^NSString *(id obj) {
      return [[NSString alloc] initWithData:[NSJSONSerialization dataWithJSONObject:obj options:0 error:nil]
                                   encoding:NSUTF8StringEncoding];
    };
    NSString *scroll = @"[{\"atMs\":100,\"text\":\"first\"},{\"atMs\":100,\"text\":\"first\"}]";
    [controller updateDanmaku:scroll];
    assert(labels.count == 1);
    AVSynchronizedLayer *clock = (AVSynchronizedLayer *)overlay.layer.sublayers.firstObject;
    CATextLayer *first = (CATextLayer *)clock.sublayers.firstObject;
    assert(clock.playerItem == player.currentItem && first && clock.sublayers.count == 1);
    CABasicAnimation *animation = (CABasicAnimation *)[first animationForKey:@"scroll"];
    assert(animation && !animation.removedOnCompletion && animation.beginTime == .1 && animation.duration > 1);
    [controller updateDanmaku:@"[{\"atMs\":100,\"text\":\"first\"},{\"atMs\":400,\"text\":\"second\"}]"];
    assert(clock.sublayers.firstObject == first && clock.sublayers.count == 2 &&
           clock.sublayers.firstObject.position.y != clock.sublayers.lastObject.position.y);
    auto x = ^double {
      double now = CMTimeGetSeconds(player.currentTime);
      double progress = (now - animation.beginTime)/animation.duration;
      return [animation.fromValue doubleValue]*(1-progress) + [animation.toValue doubleValue]*progress;
    };
    double pausedX = x();
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:.065]];
    assert(fabs(x()-pausedX)<.01);
    [controller play];
    int moved = 0;
    double prev = x();
    for (int frame=0;frame<20;frame++) {
      [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:1.0/60]];
      double now = x();
      if (prev-now>.1) ++moved;
      prev = now;
    }
    [controller pause];
    assert(moved>=15 && prev < pausedX);
    [controller seek:CMTimeMakeWithSeconds(.6,600)];
    waitFor(^BOOL { return fabs(CMTimeGetSeconds(player.currentTime)-.6)<.05; });
    assert(x() > pausedX && clock.sublayers.firstObject == first);
    printf("PASS synchronized overlay, %d/20 moving media-time samples, pause, rewind, incremental reuse and lane separation\n",moved);
    [controller updateDanmaku:encode(@[@{@"atMs":@0,@"text":@"👩‍💻"}])];
    assert(labels.count == 1);
    NSString *line = [@"弹" stringByPaddingToLength:100 withString:@"弹" startingAtIndex:0];
    NSMutableArray *limit = [NSMutableArray array];
    for (NSInteger i=0;i<64;i++) [limit addObject:@{@"atMs":@(i),@"text":line}];
    [controller updateDanmaku:encode(limit)];
    assert(labels.count == 64 && clock.sublayers.count <= 8);
    NSString *overBytes = [encode(limit) stringByPaddingToLength:32768 withString:@" " startingAtIndex:0];
    [limit addObject:@{@"atMs":@86400000,@"text":line}];
    for (NSString *invalid in @[overBytes, encode(limit), encode(@[@{@"atMs":@0,@"text":[line stringByAppendingString:@"a"]}]),
        encode(@[@{@"atMs":@0,@"text":@"  "}]), @"", @"{}", @"[]", @"[{\"atMs\":true,\"text\":\"bad\"}]",
        @"[{\"atMs\":10,\"text\":\"bad\"},{\"atMs\":1,\"text\":\"late\"}]",
        @"[{\"atMs\":2,\"text\":\"bad\\nline\"}]", @"[{\"atMs\":86400001,\"text\":\"bad\"}]"]) {
      [controller updateDanmaku:invalid];
      assert(!labels.count && !overlay.layer.sublayers.count);
      [controller updateDanmaku:scroll];
    }
    __block NSDictionary *packet = nil;
    [PHDirectPlayer onTool:^(NSString *json) {
      packet = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
    } context:host];
    assert(!command(@"inspect",old));
    NSDictionary *(^pageCall)(NSString *,NSDictionary *) = ^NSDictionary *(NSString *op,NSDictionary *input) {
      NSData *encoded = [NSJSONSerialization dataWithJSONObject:input options:0 error:nil];
      return [PHDirectPlayer page:host operation:op json:[[NSString alloc] initWithData:encoded encoding:NSUTF8StringEncoding]];
    };
    NSDictionary *tool = @{@"name":@"page.metaInfo", @"inputSchema":@{@"type":@"object",
        @"properties":@{}, @"required":@[], @"additionalProperties":@NO}};
    NSDictionary *prep = @{@"name":@"page.prepTracks",@"inputSchema":@{@"type":@"object",
        @"properties":@{@"kind":@{@"type":@"string"},@"segment":@{@"type":@"integer"},
        @"cursor":@{@"type":@"integer"}},@"required":@[@"kind",@"segment",@"cursor"],
        @"additionalProperties":@NO}};
    NSDictionary *registration = @{@"tools":@[tool,prep], @"watch":@YES};
    assert([pageCall(@"register",registration)[@"ok"] boolValue]);
    assert(!command(@"inspect",NSUUID.UUID.UUIDString));
    NSString *nonce = command(@"inspect",old)[@"query"];
    assert([packet[@"id"] isEqual:nonce] && [packet[@"name"] isEqual:@"page.metaInfo"]);
    assert([command(@"inspection",nonce)[@"pending"] boolValue]);
    NSDictionary *response = @{@"id":nonce,@"result":@{@"positionSec":@5}};
    assert([pageCall(@"resolve",response)[@"ok"] boolValue]);
    assert(![pageCall(@"resolve",response)[@"ok"] boolValue]);
    assert(command(@"inspection",nonce)[@"answer"] && !command(@"inspection",nonce));
    nonce = command(@"inspect",old)[@"query"];
    NSDictionary *update = @{@"title":@"Another video",@"episode":@"episode-42"};
    assert([pageCall(@"media",update)[@"ok"] boolValue]);
    assert(!command(@"inspection",nonce));
    assert([command(@"inventory",@"-")[@"handles"] containsObject:old]);
    assert(![[PHDirectPlayer downloads:other action:@"inventory" key:@"-"][@"handles"] containsObject:old]);
    assert(![PHDirectPlayer downloads:other action:@"download" key:old]);
    assert([command(@"download",old)[@"jobs"][0][@"active"] boolValue]);
    assert(!command(@"download",old));
    assert(control(online,@"state",@"0",@0));
    NSDictionary *meta = @{@"status":@{@"video":@"ready"},@"video":@{@"episode":@"episode-42"},
        @"trackSegments":@{@"subtitles":@1,@"danmaku":@2}};
    assert([pageCall(@"resolve",@{@"id":packet[@"id"],@"result":meta})[@"ok"] boolValue]);
    assert(!command(@"prepStart",NSUUID.UUID.UUIDString));
    assert(command(@"prepStart",old));
    NSDictionary *mixedCues = @{@"episode":@"episode-42",@"next":@0,@"rows":@[
      @{@"from":@1,@"text":@"  //example.invalid/private"},
      @{@"from":@2,@"text":@"ACCESS_TOKEN=private"},
      @{@"from":@3,@"text":@"Cue",@"uid":@"secret"}]};
    assert([pageCall(@"resolve",@{@"id":packet[@"id"],@"result":mixedCues})[@"ok"] boolValue]);
    assert(([command(@"prepNext",old)[@"rows"] isEqual:@[@{@"from":@3,@"text":@"Cue"}]]));
    assert([command(@"prepStart",old)[@"pending"] boolValue]);
    assert([packet[@"name"] isEqual:@"page.prepTracks"]);
    assert(([packet[@"arguments"] isEqual:@{@"kind":@"subtitles",@"segment":@1,@"cursor":@0}]));
    auto resolveTrack = ^BOOL(NSString *episode, NSNumber *next) {
      NSDictionary *page = @{@"episode":episode,@"rows":@[@{@"from":@3,@"text":@"cue"}],@"next":next};
      return [pageCall(@"resolve",@{@"id":packet[@"id"],@"result":page})[@"ok"] boolValue];
    };
    assert(!resolveTrack(@"different",@0));
    assert(command(@"prepStart",old) && !resolveTrack(@"episode-42",@2));
    assert(command(@"prepStart",old) && resolveTrack(@"episode-42",@1));
    assert([command(@"prepNext",old)[@"rows"] count] == 1);
    assert(command(@"prepNext",old) && [packet[@"arguments"][@"cursor"] isEqual:@1]);
    assert(resolveTrack(@"episode-42",@0) && [command(@"prepNext",old)[@"more"] boolValue]);
    assert(command(@"prepNext",old) && [packet[@"arguments"][@"kind"] isEqual:@"danmaku"]);
    assert(resolveTrack(@"episode-42",@0) && [command(@"prepNext",old)[@"more"] boolValue]);
    assert(command(@"prepNext",old) && [packet[@"arguments"][@"segment"] isEqual:@2]);
    assert(resolveTrack(@"episode-42",@0) && ![command(@"prepNext",old)[@"more"] boolValue]);
    assert(![command(@"pause",old)[@"jobs"][0][@"active"] boolValue]);
    [controller load:primary sources:[[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding]];
    waitFor(^BOOL { return command(@"read",@"")[@"candidate"] != nil; });
    NSString *second = command(@"read",@"")[@"candidate"];
    assert(![second isEqual:old]);
    assert([pageCall(@"media",update)[@"ok"] boolValue]);
    assert([command(@"download",second)[@"jobs"] count] == 2);
    NSDictionary *onlySubtitles = @{@"status":@{@"video":@"ready"},@"video":@{@"episode":@"episode-42"},
        @"trackSegments":@{@"subtitles":@2}};
    assert([pageCall(@"resolve",@{@"id":packet[@"id"],@"result":onlySubtitles})[@"ok"] boolValue]);
    assert([command(@"prepStart",second)[@"pending"] boolValue]);
    assert(([packet[@"arguments"] isEqual:@{@"kind":@"subtitles",@"segment":@1,@"cursor":@0}]));
    assert(resolveTrack(@"episode-42",@0) && [command(@"prepNext",second)[@"more"] boolValue]);
    assert(command(@"prepNext",second) && [packet[@"arguments"][@"segment"] isEqual:@2]);
    assert(resolveTrack(@"episode-42",@0) && ![command(@"prepNext",second)[@"more"] boolValue]);
    NSArray *queued = command(@"resume",old)[@"jobs"];
    assert([queued[0][@"id"] isEqual:second] && [queued[1][@"queued"] boolValue]);
    assert(![command(@"pause",second)[@"jobs"][1][@"queued"] boolValue]);
    assert([command(@"discard",second)[@"jobs"] count] == 1);
    [host revoke];
    assert(!command(@"resume",old));
    assert(![NSFileManager.defaultManager fileExistsAtPath:[library URLByAppendingPathComponent:old].path]);
    assert(!player.currentItem && ![host validateSources:sources primary:primary]);
    host.audio = [NSData dataWithContentsOfFile:@(argv[2])];
    host.mixed = [NSData dataWithContentsOfFile:@(argv[3])];
    NSDictionary *sound = @{@"src":@"https://audio.example.com/music.m4a",
        @"headers":@{@"Referer":@"https://app.example.com/",@"User-Agent":@"AudioOnly"}};
    NSDictionary *picture = sources.lastObject;
    NSString *tracks = encode(@{@"videoSrc":picture,@"audioSrc":sound});
    NSString *video = picture[@"src"];
    [controller load:video sources:nil tracks:tracks playbackID:@"clip-1"];
    [controller play];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && CMTimeGetSeconds(player.currentTime) > .05; });
    assert(host.audioReads && player.currentItem.asset.tracks.count == 2);
    assert(!labels.count && !overlay.layer.sublayers.count);
    NSString *key = command(@"read",@"")[@"candidate"];
    assert(key && ![key isEqual:old] && !command(@"download",old));
    assert(!control(online,@"state",@"0",@0));
    NSString *splitHandle = command(@"read",@"")[@"authorizedSourceId"];
    assert(splitHandle && control(splitHandle,@"state",@"0",@0));
    assert([command(@"download",key)[@"jobs"][0][@"active"] boolValue]);
    assert(![command(@"pause",key)[@"jobs"][0][@"active"] boolValue]);
    assert([command(@"resume",key)[@"jobs"][0][@"active"] boolValue]);
    waitFor(^BOOL { return [command(@"read",@"")[@"jobs"] count] == 0; });
    NSURL *saved = [library URLByAppendingPathComponent:key];
    assert([[NSData dataWithContentsOfURL:[saved URLByAppendingPathComponent:@"video.mp4"]] isEqual:host.data]);
    assert([[NSData dataWithContentsOfURL:[saved URLByAppendingPathComponent:@"audio.m4a"]] isEqual:host.audio]);
    assert([NSFileManager.defaultManager removeItemAtURL:library error:nil]);
    assert(player.currentItem.tracks.count == 2);
    for (AVPlayerItemTrack *track in player.currentItem.tracks) {
      assert(track.enabled && CMTimeCompare(track.assetTrack.timeRange.start,kCMTimeZero) == 0);
      assert(fabs(CMTimeGetSeconds(track.assetTrack.timeRange.duration)-3) < .05);
    }
    assert([player.currentItem.asset isKindOfClass:AVComposition.class]);
    [controller pause];
    [controller seek:CMTimeMakeWithSeconds(1,600)];
    waitFor(^BOOL { return player.rate == 0 && fabs(CMTimeGetSeconds(player.currentTime) - 1) < 0.1; });
    [controller play];
    waitFor(^BOOL { return CMTimeGetSeconds(player.currentTime) > 1.15; });
    assert(host.visitedLaterRange);
    [player pause]; // Also cover pause from AVKit's native control surface.
    double frozen = CMTimeGetSeconds(player.currentTime);
    NSString *mixed = @"https://backup.example.com/mixed.mp4";
    NSString *mixedSources = encode(@[@{@"src":mixed,@"headers":headers}]);
    __block NSString *token, *selected, *error;
    __block NSDictionary *result;
    controller.onQualityEvent = ^(NSString *name, NSDictionary *detail) {
      if ([name isEqual:@"qualityrequest"]) token = detail[@"token"];
      else if ([name isEqual:@"qualitychange"]) selected = detail[@"id"];
      else if ([name isEqual:@"qualityerror"]) error = detail[@"code"];
      else assert(false);
    };
    PHResponse done = ^(NSDictionary *value) { result = value; };
    void (^select)(NSString *) = ^(NSString *key) {
      result = nil;
      [controller quality:encode(@{@"action":@"select",@"id":key}) reply:done];
    };
    PHResponse accepted = ^(NSDictionary *value) { assert([value[@"success"] boolValue]); };
    NSDictionary *low = @{@"id":@"low",@"label":@"360P"}, *high = @{@"id":@"high",@"label":@"720P"};
    [controller updateQualityMenu:encode(@{@"current":@"low",@"options":@[low,low]})];
    select(@"low");
    assert([result[@"errorCode"] isEqual:@"invalid_value"] && !token);
    [controller updateQualityMenu:encode(@{@"current":@"low",@"options":@[low,high]})];
    assert(!surface.qualityButton.hidden && [surface.qualityButton.title containsString:@"360P"]);
    assert(surface.qualityButton.menu.numberOfItems == 2 && NSContainsRect(surface.bounds,surface.qualityButton.frame));
    // AVKit's native volume slider occupies the top-right 210 pt at 1x.
    auto checkToolbar = ^(NSView *host) {
      NSRect button = surface.qualityButton.frame;
      CGFloat top = host.isFlipped ? NSMinY(button) : NSHeight(host.bounds)-NSMaxY(button);
      assert(NSContainsRect(host.bounds,button));
      assert(top >= 48 || (NSMinX(button) >= 52 && NSMaxX(button) <= NSWidth(host.bounds)-210));
    };
    checkToolbar(surface);
    assert(surface.qualityButton.layer.backgroundColor != nil);
    surface.frame = NSMakeRect(0,0,320,180);
    [surface layoutSubtreeIfNeeded];
    checkToolbar(surface);
    surface.frame = inlineRoot.bounds;
    [surface layoutSubtreeIfNeeded];
    checkToolbar(surface);
    assert([surface hitTest:NSMakePoint(NSMidX(surface.qualityButton.frame),NSMidY(surface.qualityButton.frame))] == surface.qualityButton);
    NSView *fullRoot = [[NSView alloc] initWithFrame:NSMakeRect(0,0,1440,900)];
    [surface mountControl:fullRoot];
    assert(surface.qualityButton.superview == fullRoot && NSContainsRect(fullRoot.bounds,surface.qualityButton.frame));
    checkToolbar(fullRoot);
    [surface chooseQuality:[surface.qualityButton.menu itemAtIndex:1]];
    assert(token);
    [controller updateDanmaku:@"[{\"atMs\":100,\"text\":\"pending\"}]"];
    [controller quality:encode(@{@"action":@"reject",@"token":token,@"code":@"network_error"}) reply:accepted];
    assert([error isEqual:@"network_error"]);
    [surface mountControl:surface];
    assert(surface.qualityButton.superview == surface);
    puts("PASS inline and fullscreen host placement, hit target and native quality action");
    [controller quality:encode(@{@"action":@"list"}) reply:done];
    assert([result[@"data"] containsString:@"720P"] && ![result[@"data"] containsString:@"https"]);
    select(@"high");
    assert(!result && token);
    NSString *stale = token;
    [controller selectQuality:@"low" reply:accepted];
    assert([result[@"errorCode"] isEqual:@"cancelled"]);
    select(@"high");
    assert(![stale isEqual:token]);
    [controller quality:encode(@{@"action":@"reject",@"token":stale}) reply:^(NSDictionary *value) {
      assert([value[@"errorCode"] isEqual:@"cancelled"]);
    }];
    [controller quality:encode(@{@"action":@"reject",@"token":token,@"code":@"network_error"}) reply:accepted];
    assert([error isEqual:@"network_error"] && [result[@"errorCode"] isEqual:error] && !selected);
    select(@"high");
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":@"https://denied.test/media.mp4"}) reply:accepted];
    assert([result[@"errorCode"] isEqual:@"consent_required"] && !selected);
    select(@"high");
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":primary,
                                @"mediaSources":encode(@[sources.firstObject])}) reply:accepted];
    [controller selectQuality:@"low" reply:^(NSDictionary *value) {
      assert([value[@"errorCode"] isEqual:@"busy"]);
    }];
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":mixed}) reply:^(NSDictionary *value) {
      assert([value[@"errorCode"] isEqual:@"cancelled"]);
    }];
    waitFor(^BOOL { return result && player.currentItem.status == AVPlayerItemStatusReadyToPlay &&
        fabs(CMTimeGetSeconds(player.currentTime)-frozen)<.1; });
    assert([result[@"errorCode"] isEqual:@"video_error"] && !selected && !player.rate);
    assert(!control(splitHandle,@"state",@"0",@0));
    select(@"high");
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":mixed,@"mediaSources":mixedSources}) reply:accepted];
    waitFor(^BOOL { return result != nil; });
    assert([result[@"success"] boolValue] && [selected isEqual:@"high"] && player.muted);
    assert([surface.qualityButton.title containsString:@"720P"]);
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && player.rate == 0 &&
        fabs(CMTimeGetSeconds(player.currentTime)-frozen)<.1; });
    assert([player.currentItem.asset isKindOfClass:AVURLAsset.class] && player.currentItem.asset.tracks.count == 2);
    [controller play];
    waitFor(^BOOL { return CMTimeGetSeconds(player.currentTime)>frozen+.08; });
    select(@"low");
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":video,@"mediaTracks":tracks}) reply:accepted];
    waitFor(^BOOL { return result != nil; });
    assert([result[@"success"] boolValue] && [selected isEqual:@"low"]);
    puts("PASS quality menu, stale token, denial, rollback, paused MP4 and playing split-track switches");
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && player.rate > 0 &&
        CMTimeGetSeconds(player.currentTime)>frozen; });
    // Replacing a mounted source invalidates the pending request. The normal
    // playback-ID path must still preserve AVKit pause and seek state.
    [player pause];
    frozen = CMTimeGetSeconds(player.currentTime);
    select(@"high");
    assert(!result);
    [controller load:mixed sources:mixedSources tracks:nil playbackID:@"clip-1"];
    assert([result[@"errorCode"] isEqual:@"cancelled"]);
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":video,@"mediaTracks":tracks})
        reply:^(NSDictionary *value) { assert([value[@"errorCode"] isEqual:@"cancelled"]); }];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && player.rate == 0 &&
        fabs(CMTimeGetSeconds(player.currentTime)-frozen)<.1; });
    assert([player.currentItem.asset isKindOfClass:AVURLAsset.class]);
    [controller play];
    waitFor(^BOOL { return CMTimeGetSeconds(player.currentTime)>frozen+.08; });
    [controller load:video sources:nil tracks:tracks playbackID:@"clip-1"];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay && player.rate > 0 &&
        CMTimeGetSeconds(player.currentTime)>frozen; });
    [controller load:mixed sources:mixedSources tracks:nil playbackID:@"clip-2"];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay; });
    assert(player.rate == 0 && CMTimeGetSeconds(player.currentTime)<.05);
    [controller play];
    waitFor(^BOOL { return CMTimeGetSeconds(player.currentTime)>.15; });
    [host revoke];
    assert(!player.currentItem);
    [controller load:video sources:nil tracks:tracks playbackID:@"clip-2"];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay; });
    assert(player.rate == 0 && CMTimeGetSeconds(player.currentTime)<.05);
    [controller updateQualityMenu:encode(@{@"current":@"low",@"options":@[low,high]})];
    select(@"high");
    assert(!result);
    [host revoke];
    assert(!player.currentItem && [result[@"errorCode"] isEqual:@"cancelled"]);
    [controller quality:encode(@{@"action":@"resolve",@"token":token,@"src":mixed,@"mediaSources":mixedSources})
        reply:^(NSDictionary *value) { assert([value[@"errorCode"] isEqual:@"cancelled"]); }];
    assert(!player.currentItem);
    __block NSInteger failures = 0;
    controller.onFailure = ^{ failures++; };
    host.failAudio = YES;
    [controller load:video sources:nil tracks:tracks];
    waitFor(^BOOL { return failures == 1; });
    assert(!player.currentItem);
    host.failAudio = NO;
    [controller load:primary sources:nil tracks:encode(@{@"videoSrc":sources.firstObject,@"audioSrc":sound})];
    waitFor(^BOOL { return failures == 2; });
    assert(!player.currentItem);

    // Invalid second tracks must fail before the approved video starts.
    NSUInteger previous = host.audioReads + host.primaryReads + host.backupReads;
    for (NSDictionary *bad in @[
        @{@"src":@"https://bad.example.net/a.m4a"},
        @{@"src":@"https://audio.example.com/list.mpd"},
        @{@"src":@"https://audio.example.com/live.m3u8"},
        @{@"src":sound[@"src"],@"headers":@{@"Cookie":@"denied"}},
        @{@"src":sound[@"src"],@"sessionId":@"ng:other"},
        picture]) {
      NSInteger before = failures;
      [controller load:video sources:nil tracks:encode(@{@"videoSrc":picture,@"audioSrc":bad})];
      assert(!player.currentItem && failures == before+1);
    }
    NSInteger before = failures;
    [controller load:primary sources:nil tracks:tracks];
    [controller load:video sources:encode(@[picture]) tracks:tracks];
    [controller load:video sources:nil tracks:@"{}"];
    [controller load:video sources:nil tracks:tracks playbackID:@" "];
    [controller load:video sources:nil tracks:tracks playbackID:@"clip\n"];
    assert(failures == before+5 && previous == host.audioReads + host.primaryReads + host.backupReads);

    // A late permission reply for a replaced pair cannot create a new grant.
    __block void (^lateApproval)(BOOL);
    PHDirect *pending = [[PHDirect alloc] initWithOwner:@"pending" appID:@"sample" preview:YES manifest:manifest
        hosts:[NSSet setWithObject:@"app.example.com"] consent:^(NSArray *origins, BOOL persist, void (^answer)(BOOL)) {
          assert(origins.count == 2 && !persist);
          lateApproval = answer;
        }];
    PHDirectPlayer *inactive = [[PHDirectPlayer alloc] initWithContext:pending];
    [inactive load:video sources:nil tracks:tracks];
    [inactive close];
    assert(lateApproval);
    lateApproval(YES);
    lateApproval = nil;
    assert((![pending validateSources:@[picture,sound] primary:video]));
    [pending close];

    // Cancel the old range immediately on replacement. Its delayed failure
    // cannot tear down the new single source or leak into its callback.
    host.delayAudio = YES;
    controller.onFailure = ^{ assert(!"stale split-track failure"); };
    [controller load:video sources:nil tracks:tracks];
    waitFor(^BOOL { return host.delayed != nil; });
    [controller load:video sources:encode(@[picture]) tracks:nil];
    assert(host.cancelled);
    host.delayed(nil,nil);
    host.delayed = nil;
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay; });
    assert(player.rate == 0 && CMTimeGetSeconds(player.currentTime)<.05);
    [controller play];
    waitFor(^BOOL { return CMTimeGetSeconds(player.currentTime) > .05; });
    assert(player.currentItem.asset.tracks.count == 1);
    [controller load:video sources:nil tracks:tracks];
    waitFor(^BOOL { return host.delayed != nil; });
    [host revoke];
    assert(host.cancelled >= 2 && !player.currentItem);
    host.delayed(nil,nil);
    host.delayed = nil;
    assert((![host validateSources:@[picture,sound] primary:video]));
    host.delayAudio = NO;
    __block int ends = 0;
    __weak PHDirectPlayer *weakController = controller;
    controller.onEnded = ^(NSDictionary *detail) {
      assert([detail[@"playbackId"] isEqual:@"episode-one"]);
      ends++;
      dispatch_async(dispatch_get_main_queue(), ^{
        [weakController load:mixed sources:mixedSources tracks:nil playbackID:@"episode-two"];
        [weakController play];
      });
    };
    [controller load:video sources:nil tracks:tracks playbackID:@"episode-one"];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay; });
    AVPlayerItem *retired = player.currentItem;
    [controller seek:CMTimeMakeWithSeconds(2.65,600)];
    [controller play];
    waitFor(^BOOL { return ends == 1; });
    [NSNotificationCenter.defaultCenter postNotificationName:AVPlayerItemDidPlayToEndTimeNotification object:retired];
    assert(ends == 1);
    waitFor(^BOOL { return player.currentItem != retired && player.currentItem.status == AVPlayerItemStatusReadyToPlay
      && player.rate > 0 && CMTimeGetSeconds(player.currentTime) > .05; });
    [NSNotificationCenter.defaultCenter postNotificationName:AVPlayerItemDidPlayToEndTimeNotification object:retired];
    waitFor(^BOOL { return player.currentItem.status == AVPlayerItemStatusReadyToPlay; });
    assert(ends == 1 && player.currentItem != retired);
    [controller close];
    puts("PASS natural ended with playbackId, next item playing, duplicate and retired-source events ignored");
    [host close]; [other close];
    puts("PASS split to mixed paused, mixed to split playing, different playback ID reset");
    puts("PASS denied track/headers/session, failed video, cancellation on replace/revoke, stale range and stale consent");
    puts("PASS synchronized AVComposition with independent MP4/M4A, play/pause/seek/resume, revoke and missing audio");
    puts("PASS filtered cookie echoes, blocked loopback, memory-only grants, owner isolation, AVPlayer MP4 backup, muted playback, pause/seek, revoke");
  }
}
