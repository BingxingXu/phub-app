#import "PHDirect.h"
#import "PHVideoDownloads.h"

// Each asset has an independent grant, headers, byte length and set of reads.
// AVFoundation sees only opaque resource IDs and cannot open linked media.
@interface PHTrackLoader : NSObject<AVAssetResourceLoaderDelegate>
@property(nonatomic,readonly) AVURLAsset *asset;
@property(nonatomic,copy) dispatch_block_t onFailure;
- (instancetype)initWithContext:(PHDirect *)context source:(NSDictionary *)source audio:(BOOL)audio;
- (void)close;
@end

@implementation PHTrackLoader {
  PHDirect *_context;
  NSDictionary *_source;
  NSMapTable<AVAssetResourceLoadingRequest *, dispatch_block_t> *_requests;
  long long _contentLength;
  BOOL _audio, _closed;
}
- (instancetype)initWithContext:(PHDirect *)context source:(NSDictionary *)source audio:(BOOL)audio {
  if (!(self = [super init])) return nil;
  _context = context;
  _source = source;
  _audio = audio;
  _requests = [NSMapTable strongToStrongObjectsMapTable];
  NSURL *url = [NSURL URLWithString:[NSString stringWithFormat:@"phub-range://%@/file.%@",
      NSUUID.UUID.UUIDString, audio ? @"m4a" : @"mp4"]];
  _asset = [AVURLAsset URLAssetWithURL:url options:@{
      AVURLAssetReferenceRestrictionsKey:@(AVAssetReferenceRestrictionForbidAll)}];
  [_asset.resourceLoader setDelegate:self queue:dispatch_get_main_queue()];
  return self;
}
- (void)close {
  _closed = YES;
  _onFailure = nil;
  [_asset.resourceLoader setDelegate:nil queue:nil];
  NSArray *aborts = _requests.objectEnumerator.allObjects;
  [_requests removeAllObjects];
  for (dispatch_block_t abort in aborts) abort();
  [_asset cancelLoading];
}
- (BOOL)resourceLoader:(AVAssetResourceLoader *)loader shouldWaitForLoadingOfRequestedResource:
    (AVAssetResourceLoadingRequest *)request {
  if (_closed || ![request.request.URL isEqual:_asset.URL]) return NO;
  [_requests setObject:^{} forKey:request];
  [self read:request];
  return YES;
}
- (void)resourceLoader:(AVAssetResourceLoader *)loader didCancelLoadingRequest:(AVAssetResourceLoadingRequest *)request {
  dispatch_block_t cancel = [_requests objectForKey:request];
  [_requests removeObjectForKey:request];
  if (cancel) cancel();
}
- (void)read:(AVAssetResourceLoadingRequest *)request {
  AVAssetResourceLoadingDataRequest *range = request.dataRequest;
  long long start = MAX(range.currentOffset, range.requestedOffset);
  long long remaining = range ? (range.requestsAllDataToEndOfResource ? 512*1024 :
      range.requestedLength - (start - range.requestedOffset)) : 2;
  if (remaining <= 0 || start < 0 || start > LLONG_MAX - 512*1024) {
    [_requests removeObjectForKey:request];
    [request finishLoadingWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorBadURL userInfo:nil]];
    if (_onFailure) _onFailure();
    return;
  }
  long long end = start + MIN(remaining,512*1024) - 1;
  __weak PHTrackLoader *weak = self;
  dispatch_block_t abort = [_context readSource:_source from:start to:end reply:^(NSData *data, NSHTTPURLResponse *response) {
    PHTrackLoader *strong = weak;
    if (!strong || ![strong->_requests objectForKey:request]) return;
    NSString *header = [response valueForHTTPHeaderField:@"Content-Range"];
    long long first = -1, last = -1, total = 0;
    char trailing = 0;
    NSString *mime = response.MIMEType.lowercaseString;
    if (response.statusCode != 206 || !header || !data.length ||
        [mime containsString:@"mpegurl"] || [mime isEqual:@"application/dash+xml"] ||
        sscanf(header.UTF8String, "bytes %lld-%lld/%lld%c", &first,&last,&total,&trailing) != 3 ||
        (strong->_contentLength && total != strong->_contentLength) ||
        first != start || last < first || last > end || last-first+1 != (long long)data.length || last >= total) {
      [strong->_requests removeObjectForKey:request];
      [request finishLoadingWithError:[NSError errorWithDomain:NSURLErrorDomain
          code:NSURLErrorBadServerResponse userInfo:nil]];
      if (strong.onFailure) strong.onFailure();
      return;
    }
    strong->_contentLength = total;
    request.contentInformationRequest.contentType = strong->_audio ? @"public.mpeg-4-audio" : @"public.mpeg-4";
    request.contentInformationRequest.contentLength = total;
    request.contentInformationRequest.byteRangeAccessSupported = YES;
    if (range) [range respondWithData:data];
    if (range && last+1 < total && (range.requestsAllDataToEndOfResource ||
        range.currentOffset - range.requestedOffset < range.requestedLength)) {
      [strong read:request];
    } else {
      [strong->_requests removeObjectForKey:request];
      [request finishLoading];
    }
  }];
  if (abort && [_requests objectForKey:request]) [_requests setObject:abort forKey:request];
}
@end

static id PHVideoJSON(NSString *raw, NSUInteger limit) {
  if (![raw isKindOfClass:NSString.class] || !raw.length || raw.length > limit) return nil;
  NSData *data = [raw dataUsingEncoding:NSUTF8StringEncoding];
  return data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
}

// Parse the same complete source tuple for initial loads and quality switches.
// Authorization and per-origin headers remain entirely with PHDirect.
static NSArray *PHVideoSources(NSString *primary, NSString *json, NSString *tracks) {
  if (![primary isKindOfClass:NSString.class] || !primary.length || (json && tracks)) return nil;
  if (!json && !tracks) return @[@{@"src":primary}];
  id value = PHVideoJSON(tracks ?: json,65536);
  if (!tracks) return [value isKindOfClass:NSArray.class] ? value : nil;
  if (![value isKindOfClass:NSDictionary.class] || [value count] != 2 ||
      ![value[@"videoSrc"] isKindOfClass:NSDictionary.class] ||
      ![value[@"audioSrc"] isKindOfClass:NSDictionary.class] ||
      [value[@"videoSrc"][@"src"] isEqual:value[@"audioSrc"][@"src"]]) return nil;
  return @[value[@"videoSrc"],value[@"audioSrc"]];
}

static NSArray *PHVideoOptions(NSDictionary *menu) {
  if (![menu isKindOfClass:NSDictionary.class]) return nil;
  NSArray *options = menu[@"options"];
  if (![options isKindOfClass:NSArray.class] || !options.count || options.count > 32) return nil;
  NSCharacterSet *invalid = [NSCharacterSet characterSetWithCharactersInString:
      @"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-"].invertedSet;
  NSMutableSet *seen = [NSMutableSet set];
  NSMutableArray *result = [NSMutableArray array];
  for (NSDictionary *entry in options) {
    if (![entry isKindOfClass:NSDictionary.class]) return nil;
    NSString *key = entry[@"id"], *label = entry[@"label"];
    if (![key isKindOfClass:NSString.class] || !key.length || key.length > 64 ||
        [key rangeOfCharacterFromSet:invalid].location != NSNotFound ||
        [key isEqual:@"auto"] || [seen containsObject:key] ||
        ![label isKindOfClass:NSString.class] || label.length > 32 ||
        ![label stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length ||
        [label rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound) return nil;
    [seen addObject:key];
    [result addObject:@{@"id":key,@"label":label}];
  }
  return [seen containsObject:menu[@"current"]] ? result : nil;
}

static void PHQualityReply(PHResponse reply, NSString *code) {
  if (reply) reply(code ? @{@"success":@NO,@"errorCode":code} : @{@"success":@YES,@"data":@"{}"});
}

@implementation PHDirectPlayer {
  PHDirect *_context;
  NSArray *_sources;
  NSUInteger _index;
  AVPlayerItem *_item;
  NSArray<PHTrackLoader *> *_loaders;
  id _revoke, _stall, _ended, _timeline;
  NSUInteger _generation;
  CMTime _resumeAt;
  BOOL _paused, _split, _didLoad;
  NSString *_playbackID;
  NSArray *_options, *_previousSources;
  NSString *_quality, *_target, *_token;
  PHResponse _selection;
  NSUInteger _deadline, _previousIndex;
  BOOL _previousSplit;
  float _resumeRate;
  AVPlayerItemVideoOutput *_probe;
}
- (instancetype)initWithContext:(PHDirect *)context {
  if (!(self = [super init])) return nil;
  _context = context;
  _player = [AVPlayer new];
  _player.muted = YES;
  _player.allowsExternalPlayback = NO;
  __weak PHDirectPlayer *weak = self;
  _revoke = [NSNotificationCenter.defaultCenter addObserverForName:@"PHDirectInvalidated" object:context
      queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification * __unused n) { [weak close]; }];
  return self;
}
- (void)reset {
  PHPageDownloads *state = PHDownloads(_context);
  if (state.player == self) { [state cancelQuery]; state.downloadKey = nil; state.player = nil; state.candidate = nil; state.sources = nil; }
  if (_timeline) { [_player removeTimeObserver:_timeline]; _timeline = nil; }
  if (_ended) { [NSNotificationCenter.defaultCenter removeObserver:_ended]; _ended = nil; }
  if (_stall) { [NSNotificationCenter.defaultCenter removeObserver:_stall]; _stall = nil; }
  if (_probe) { [_item removeOutput:_probe]; _probe = nil; }
  if (_item) {
    [_item removeObserver:self forKeyPath:@"status"];
    _item = nil;
  }
  for (PHTrackLoader *loader in _loaders) [loader close];
  _loaders = nil;
  [_player replaceCurrentItemWithPlayerItem:nil];
}
- (void)seek:(CMTime)position {
  if (!CMTIME_IS_NUMERIC(position) || CMTimeCompare(position,kCMTimeZero)<0) return;
  _resumeAt = position;
  if (_item.status == AVPlayerItemStatusReadyToPlay)
    [_player seekToTime:position toleranceBefore:kCMTimeZero toleranceAfter:kCMTimeZero];
}
- (void)play { _paused = NO; _resumeRate = 1; [_player play]; }
- (void)pause { _paused = YES; [_player pause]; }
- (void)stop {
  if (_previousSources && ![self restoreQuality]) { [self close]; return; }
  [self finishQuality:@"cancelled"];
  _playbackID = nil;
  [self pause];
  [self seek:kCMTimeZero];
}
- (void)close {
  ++_generation;
  [self pause];
  [self reset];
  _sources = nil;
  _playbackID = nil;
  [self finishQuality:@"cancelled"];
  [self updateQualityMenu:nil];
}
- (void)dealloc {
  [NSNotificationCenter.defaultCenter removeObserver:_revoke];
  [self close];
}
- (void)load:(NSString *)primary sources:(NSString *)json {
  [self load:primary sources:json tracks:nil];
}
- (void)fail {
  if (_previousSources && [self restoreQuality]) {
    [self finishQuality:@"video_error"];
    return;
  }
  [self finishQuality:@"video_error"];
  [self close];
  if (_onFailure) _onFailure();
}
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks {
  [self load:primary sources:json tracks:tracks playbackID:nil];
}
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks playbackID:(NSString *)playbackID {
  // Playback IDs carry no permissions. Only this mounted, live player can
  // transfer its timeline, never a different account, new element or session.
  BOOL resume = playbackID.length > 0 && [playbackID isEqual:_playbackID];
  BOOL ready = _item.status == AVPlayerItemStatusReadyToPlay;
  BOOL paused = ready ? _player.timeControlStatus == AVPlayerTimeControlStatusPaused : _paused;
  CMTime position = ready ? _player.currentTime : _resumeAt;
  [self close];
  if (playbackID && (playbackID.length > 128 ||
      ![playbackID stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length ||
      [playbackID rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound)) {
    [self fail]; return;
  }
  _playbackID = [playbackID copy];
  // Keep legacy initial autoplay for an anonymous clip. A later replacement
  // without explicit continuity, or any new named clip, requires play().
  _paused = resume ? paused : (_didLoad || playbackID != nil);
  _didLoad = YES;
  _resumeAt = resume && CMTIME_IS_NUMERIC(position) ? position : kCMTimeZero;
  _resumeRate = 1;
  _split = tracks != nil;
  _sources = PHVideoSources(primary,json,tracks);
  if (!_sources) { [self fail]; return; }
  NSUInteger generation = _generation;
  __weak PHDirectPlayer *weak = self;
  [_context authorizeSources:_sources primary:primary active:^BOOL {
    PHDirectPlayer *strong = weak;
    return strong && strong->_generation == generation;
  } answer:^(BOOL approved) {
    PHDirectPlayer *strong = weak;
    if (!strong || strong->_generation != generation) return;
    if (!approved) { [strong fail]; return; }
    strong->_index = 0;
    [strong prepare];
  }];
}
- (void)prepare {
  [self reset];
  if (_index >= _sources.count) { [self fail]; return; }
  PHTrackLoader *video = [[PHTrackLoader alloc] initWithContext:_context source:_sources[_index] audio:NO];
  if (!_split) {
    _loaders = @[video];
    [self install:video.asset];
    return;
  }
  PHTrackLoader *audio = [[PHTrackLoader alloc] initWithContext:_context source:_sources[1] audio:YES];
  _loaders = @[video,audio];
  // Do not install a playable item until both legs have loaded. One composition
  // supplies a single timeline for native controls, buffering, seek and mute.
  __weak PHDirectPlayer *weak = self;
  __block NSUInteger ready = 0;
  for (PHTrackLoader *loader in _loaders) {
    // Fail both legs on a rejected range, even if AVPlayer would otherwise
    // wait for more data indefinitely. Ignore callbacks from replaced loaders.
    __weak PHTrackLoader *weakLoader = loader;
    loader.onFailure = ^{
      dispatch_async(dispatch_get_main_queue(), ^{
        PHDirectPlayer *strong = weak;
        PHTrackLoader *current = weakLoader;
        if (strong && current && [strong->_loaders containsObject:current]) [strong fail];
      });
    };
    [loader.asset loadValuesAsynchronouslyForKeys:@[@"tracks",@"composable"] completionHandler:^{
      dispatch_async(dispatch_get_main_queue(), ^{
        PHDirectPlayer *strong = weak;
        if (!strong || ![strong->_loaders containsObject:loader]) return;
        if ([loader.asset statusOfValueForKey:@"tracks" error:nil] != AVKeyValueStatusLoaded ||
            [loader.asset statusOfValueForKey:@"composable" error:nil] != AVKeyValueStatusLoaded ||
            !loader.asset.composable) { [strong fail]; return; }
        if (++ready == 2) [strong merge:video audio:audio];
      });
    }];
  }
}
- (void)merge:(PHTrackLoader *)video audio:(PHTrackLoader *)audio {
  __weak PHDirectPlayer *weak = self;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0), ^{
    AVAssetTrack *picture = nil, *sound = nil;
    for (AVAssetTrack *track in video.asset.tracks)
      if ([track.mediaType isEqual:AVMediaTypeVideo]) { picture = track; break; }
    for (AVAssetTrack *track in audio.asset.tracks)
      if ([track.mediaType isEqual:AVMediaTypeAudio]) { sound = track; break; }
    AVMutableComposition *timeline = [AVMutableComposition composition];
    BOOL valid = NO;
    if (picture && sound) {
      CMTimeRange overlap = CMTimeRangeGetIntersection(picture.timeRange, sound.timeRange);
      AVMutableCompositionTrack *v = [timeline addMutableTrackWithMediaType:AVMediaTypeVideo
          preferredTrackID:kCMPersistentTrackID_Invalid];
      AVMutableCompositionTrack *a = [timeline addMutableTrackWithMediaType:AVMediaTypeAudio
          preferredTrackID:kCMPersistentTrackID_Invalid];
      valid = CMTIMERANGE_IS_VALID(overlap) && CMTIME_IS_NUMERIC(overlap.duration) &&
          CMTimeCompare(overlap.duration,kCMTimeZero)>0 &&
          [v insertTimeRange:overlap ofTrack:picture atTime:kCMTimeZero error:nil] &&
          [a insertTimeRange:overlap ofTrack:sound atTime:kCMTimeZero error:nil];
      v.preferredTransform = picture.preferredTransform;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
      PHDirectPlayer *strong = weak;
      if (!strong || strong->_loaders.firstObject != video) return;
      if (!valid) { [strong fail]; return; }
      [strong install:timeline];
    });
  });
}
- (void)install:(AVAsset *)asset {
  _item = [AVPlayerItem playerItemWithAsset:asset];
  if (_previousSources) {
    _probe = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:nil];
    [_item addOutput:_probe];
  }
  [_item addObserver:self forKeyPath:@"status" options:NSKeyValueObservingOptionNew context:nullptr];
  __weak PHDirectPlayer *weak = self;
  _ended = [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemDidPlayToEndTimeNotification
      object:_item queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *notification) {
    PHDirectPlayer *strong = weak;
    if (strong && notification.object == strong->_item) strong->_playbackID = nil;
  }];
  _stall = [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemFailedToPlayToEndTimeNotification
      object:_item queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *notification) {
    [weak failItem:notification.object];
  }];
  [_player replaceCurrentItemWithPlayerItem:_item];
  __weak AVPlayerItem *expected = _item;
  _timeline = [_player addPeriodicTimeObserverForInterval:CMTimeMake(33,100)
      queue:dispatch_get_main_queue() usingBlock:^(CMTime time) {
    PHDirectPlayer *strong = weak;
    AVPlayerItem *item = expected;
    if (!strong || !item || strong->_item != item || !strong.onTimeUpdate ||
        item.status != AVPlayerItemStatusReadyToPlay) return;
    double current = CMTimeGetSeconds(time), duration = CMTimeGetSeconds(item.duration);
    if (isfinite(current) && current >= 0 && isfinite(duration) && duration > 0)
      strong.onTimeUpdate(current,duration);
  }];
}
- (void)failItem:(AVPlayerItem *)item {
  if (!item || item != _item) return;
  if (_split) { [self fail]; return; }
  CMTime position = _player.currentTime;
  // Failed candidate timestamps cannot overwrite the original timeline.
  if (!_previousSources && CMTIME_IS_NUMERIC(position) && CMTimeGetSeconds(position)>0) _resumeAt = position;
  _index++;
  [self prepare];
}
- (void)observeValueForKeyPath:(NSString *)path ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
  dispatch_async(dispatch_get_main_queue(), ^{
    if (object != self->_item) return;
    if (self->_item.status == AVPlayerItemStatusFailed) {
      [self failItem:object];
    } else if (self->_item.status == AVPlayerItemStatusReadyToPlay) {
      if (CMTimeGetSeconds(self->_resumeAt)>0) [self seek:self->_resumeAt];
      if (!self->_paused) self->_player.rate = self->_resumeRate;
      if (self->_probe) [self checkFrame:object];
      else [self publishCandidate];
    }
  });
}
- (void)publishCandidate {
  PHPageDownloads *state = PHDownloads(_context);
  state.player = self;
  state.candidate = NSUUID.UUID.UUIDString;
  state.sources = _split ? _sources : @[_sources[_index]];
}

// A ready item can still be audio-only or fail decoding at the seek position.
// Probe until a video frame is available, including when AVKit is paused.
- (void)checkFrame:(AVPlayerItem *)item {
  if (!_probe || item != _item) return;
  CMTime position = _player.currentTime;
  if (CMTIME_IS_NUMERIC(position) && [_probe hasNewPixelBufferForItemTime:position]) {
    [_item removeOutput:_probe];
    _probe = nil;
    [self publishCandidate];
    [self finishQuality:nil];
    return;
  }
  __weak PHDirectPlayer *weak = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW,50*NSEC_PER_MSEC),dispatch_get_main_queue(), ^{
    [weak checkFrame:item];
  });
}

- (void)updateQualityMenu:(NSString *)raw {
  NSDictionary *menu = PHVideoJSON(raw,16384);
  NSArray *options = _sources ? PHVideoOptions(menu) : nil;
  if (_target && !_previousSources) [self finishQuality:@"cancelled"];
  if (!options && !_options) return;
  _options = options;
  if (!options) _quality = nil;
  else if (![[options valueForKey:@"id"] containsObject:_quality]) _quality = menu[@"current"];
  if (_onQualityMenu) _onQualityMenu(_options ?: @[],_quality);
}

- (void)finishQuality:(NSString *)code {
  if (!_target) return;
  PHResponse reply = _selection;
  NSString *target = _target;
  ++_deadline;
  _target = nil;
  _token = nil;
  _selection = nil;
  _previousSources = nil;
  if (!code) {
    if ([[_options valueForKey:@"id"] containsObject:target]) _quality = target;
    if (_onQualityMenu) _onQualityMenu(_options ?: @[],_quality);
    if (_onQualityEvent) _onQualityEvent(@"qualitychange",@{@"id":target});
  } else if (![code isEqual:@"cancelled"] && _onQualityEvent) {
    _onQualityEvent(@"qualityerror",@{@"id":target,@"code":code});
  }
  PHQualityReply(reply,code);
}

- (BOOL)restoreQuality {
  NSArray *previous = _previousSources;
  _previousSources = nil;
  if (!previous || ![_context validateSources:previous primary:previous.firstObject[@"src"]]) return NO;
  _sources = previous;
  _split = _previousSplit;
  _index = _previousIndex;
  [self prepare];
  return YES;
}

- (void)qualityDeadline {
  NSUInteger deadline = ++_deadline;
  __weak PHDirectPlayer *weak = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW,15*NSEC_PER_SEC),dispatch_get_main_queue(), ^{
    PHDirectPlayer *strong = weak;
    if (!strong || strong->_deadline != deadline) return;
    BOOL fatal = strong->_previousSources && ![strong restoreQuality];
    [strong finishQuality:@"timeout"];
    if (fatal) [strong fail];
  });
}

- (void)selectQuality:(NSString *)identifier reply:(PHResponse)reply {
  if (_target && !_token) return PHQualityReply(reply,@"busy");
  if (![[_options valueForKey:@"id"] containsObject:identifier] || !_item ||
      _item.status != AVPlayerItemStatusReadyToPlay) return PHQualityReply(reply,@"invalid_value");
  [self finishQuality:@"cancelled"];
  if ([_quality isEqual:identifier]) return PHQualityReply(reply,nil);
  _target = identifier;
  _selection = [reply copy];
  _token = NSUUID.UUID.UUIDString;
  [self qualityDeadline];
  if (_onQualityEvent) _onQualityEvent(@"qualityrequest",@{@"id":identifier,@"token":_token});
}

- (void)quality:(NSString *)raw reply:(PHResponse)reply {
  NSDictionary *request = PHVideoJSON(raw,256*1024);
  if (![request isKindOfClass:NSDictionary.class]) return PHQualityReply(reply,@"invalid_value");
  NSString *action = request[@"action"];
  if ([action isEqual:@"list"]) {
    NSDictionary *menu = @{@"current":_quality ?: NSNull.null,@"options":_options ?: @[]};
    NSData *json = [NSJSONSerialization dataWithJSONObject:menu options:0 error:nil];
    reply(@{@"success":@YES,@"data":[[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding]});
  } else if ([action isEqual:@"select"]) {
    [self selectQuality:request[@"id"] reply:reply];
  } else if ([action isEqual:@"resolve"] || [action isEqual:@"reject"]) {
    if (![_token isEqual:request[@"token"]]) return PHQualityReply(reply,@"cancelled");
    _token = nil;
    if ([action isEqual:@"reject"]) {
      NSArray *codes = @[@"timeout",@"video_error",@"network_error",@"invalid_url",@"invalid_value",
                         @"host_not_allowed",@"blocked_address",@"unavailable",@"session_revoked",
                         @"consent_required",@"not_declared",@"closed",@"background"];
      [self finishQuality:[codes containsObject:request[@"code"]] ? request[@"code"] : @"video_error"];
    } else {
      [self resolveQuality:request];
    }
    PHQualityReply(reply,nil);
  } else PHQualityReply(reply,@"invalid_value");
}

- (void)resolveQuality:(NSDictionary *)request {
  NSString *primary = request[@"src"];
  BOOL split = request[@"mediaTracks"] != nil;
  NSArray *sources = PHVideoSources(primary,request[@"mediaSources"],request[@"mediaTracks"]);
  if (!sources) { [self finishQuality:@"invalid_value"]; return; }
  [self qualityDeadline];
  NSUInteger deadline = _deadline;
  __weak PHDirectPlayer *weak = self;
  [_context authorizeSources:sources primary:primary active:^BOOL {
    PHDirectPlayer *strong = weak;
    return strong && strong->_deadline == deadline;
  } answer:^(BOOL approved) {
    PHDirectPlayer *strong = weak;
    if (!strong || strong->_deadline != deadline) return;
    if (!approved) { [strong finishQuality:@"consent_required"]; return; }
    if (strong->_item.status != AVPlayerItemStatusReadyToPlay) {
      [strong finishQuality:@"video_error"]; return;
    }
    // Capture the live AVKit timeline only after resolving the new grant.
    strong->_previousSources = strong->_sources;
    strong->_previousIndex = strong->_index;
    strong->_previousSplit = strong->_split;
    strong->_resumeAt = strong.player.currentTime;
    strong->_paused = strong.player.timeControlStatus == AVPlayerTimeControlStatusPaused;
    strong->_resumeRate = strong.player.rate > 0 ? strong.player.rate : 1;
    strong->_sources = sources;
    strong->_split = split;
    strong->_index = 0;
    [strong prepare];
  }];
}
@end
