#import "PHDirect.h"
#import "PHHLSReader.h"
#import "PHVideoDownloads.h"
#if PH_MEDIA_HAS_CLEAR_KEY
#include <atomic>
#include <memory>
// AVFoundation also declares AVMediaType (an NSString, not FFmpeg's enum).
#define AVMediaType PHFFmpegMediaType
#include "../../../plugins/phub_media/native/clear_key.hpp"
#undef AVMediaType

// One media lease per load. The serial queue owns every adapter operation.
// Only the cancellation flag crosses threads. No key is put in a source
// dictionary, URL, playback handle, event, file, or download candidate.
struct PHMovieLease {
  std::atomic_bool active{true};
  dispatch_queue_t queue = dispatch_queue_create("phub.media.authorized",DISPATCH_QUEUE_SERIAL);
  phub_media::ClearKeyMovie movie;
  std::string kid, key;
  void forget() {
    for (auto *value : {&key,&kid}) {
      volatile char *bytes = value->data();
      for (size_t i = 0; i < value->size(); ++i) bytes[i] = 0;
      value->clear();
    }
  }
  ~PHMovieLease() { forget(); }
};
using PHMovie = std::shared_ptr<PHMovieLease>;

static PHMovie PHAuthorizedMovie(NSString *key, NSString *kid) {
  if (![key isKindOfClass:NSString.class] || ![kid isKindOfClass:NSString.class] ||
      key.length != 32 || kid.length != 32 || ![key canBeConvertedToEncoding:NSASCIIStringEncoding] ||
      ![kid canBeConvertedToEncoding:NSASCIIStringEncoding]) return {};
  PHMovie movie(new PHMovieLease(), [](PHMovieLease *lease) {
    dispatch_async(lease->queue, ^{ delete lease; });
  });
  movie->key.assign(key.UTF8String,32);
  movie->kid.assign(kid.UTF8String,32);
  if (!phub_media::ClearKeyMovie::Valid(movie->kid,movie->key)) return {};
  return movie;
}
#endif

// Each asset has an independent grant, headers, byte length and set of reads.
// AVFoundation sees only opaque resource IDs and cannot open linked media.
@interface PHTrackLoader : NSObject<AVAssetResourceLoaderDelegate>
@property(nonatomic,readonly) AVURLAsset *asset;
@property(nonatomic,copy) dispatch_block_t onFailure;
- (instancetype)initWithContext:(PHDirect *)context source:(NSDictionary *)source audio:(BOOL)audio;
#if PH_MEDIA_HAS_CLEAR_KEY
- (void)prepareMovie:(PHMovie)lease ready:(void (^)(BOOL))ready;
#endif
- (uint64_t)takeEstimate;
- (phub::hls::Stream *)stream;
- (void)useAudioOf:(PHTrackLoader *)video;
- (void)prepareHLS:(NSString *)identifier estimate:(uint64_t)estimate cursor:(phub::hls::Cursor)cursor ready:(void (^)(NSArray *options))ready;
- (void)close;
@end

@implementation PHTrackLoader {
  PHDirect *_context;
  NSDictionary *_source;
  NSMapTable<AVAssetResourceLoadingRequest *, dispatch_block_t> *_requests;
  long long _contentLength;
  BOOL _audio, _closed;
  std::shared_ptr<PHHLSReader> _reader;
#if PH_MEDIA_HAS_CLEAR_KEY
  PHMovie _movie;
  dispatch_block_t _abortMovie;
#endif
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
  if (_reader) { _reader->Close(); _reader.reset(); }
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) { _movie->active = false; _movie.reset(); }
  if (_abortMovie) { _abortMovie(); _abortMovie = nil; }
#endif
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
#if PH_MEDIA_HAS_CLEAR_KEY
- (void)prepareMovie:(PHMovie)lease ready:(void (^)(BOOL))ready {
  _movie = lease;
  [self collect:0 expected:0 ready:ready];
}
- (void)collect:(long long)start expected:(long long)expected ready:(void (^)(BOOL))ready {
  if (_closed || !_movie || !_movie->active) return;
  long long end = start + 512*1024 - 1;
  if (expected) end = MIN(end,expected-1);
  __weak PHTrackLoader *weak = self;
  dispatch_block_t abort = [_context readSource:_source from:start to:end reply:^(NSData *data, NSHTTPURLResponse *response) {
    PHTrackLoader *loader = weak;
    if (!loader || loader->_closed || !loader->_movie) return;
    loader->_abortMovie = nil;
    long long total = PHRangeLength(data,response,start,end,expected);
    if (!total || (uint64_t)total > phub_media::ClearKeyMovie::kLimit) { ready(NO); return; }
    PHMovie lease = loader->_movie;
    long long next = start + data.length;
    dispatch_async(lease->queue, ^{
      if (!lease->active) return;
      bool ok = lease->movie.Append((const uint8_t *)data.bytes,data.length);
      size_t size = 0;
      if (ok && next == total) {
        ok = lease->movie.Prepare(lease->kid,lease->key,[lease] { return lease->active.load(); });
        lease->forget();
        if (ok) size = lease->movie.Size();
      }
      dispatch_async(dispatch_get_main_queue(), ^{
        PHTrackLoader *current = weak;
        if (!current || current->_closed || !lease->active) return;
        if (!ok) { ready(NO); return; }
        if (next < total) { [current collect:next expected:total ready:ready]; return; }
        current->_contentLength = size;
        ready(size > 0 && [current->_context validateSources:@[current->_source] primary:current->_source[@"src"]]);
      });
    });
  }];
  if (!_closed) _abortMovie = abort;
}
#endif
- (void)respond:(AVAssetResourceLoadingRequest *)request bytes:(NSData *)data total:(long long)total {
  AVAssetResourceLoadingDataRequest *range = request.dataRequest;
  if (![_requests objectForKey:request]) return;
  if (!total || !data) {
    [_requests removeObjectForKey:request];
    [request finishLoadingWithError:[NSError errorWithDomain:NSURLErrorDomain
        code:NSURLErrorBadServerResponse userInfo:nil]];
    if (_onFailure) _onFailure();
    return;
  }
  _contentLength = total;
  request.contentInformationRequest.contentType = _audio ? @"public.mpeg-4-audio" : @"public.mpeg-4";
  request.contentInformationRequest.contentLength = total;
  request.contentInformationRequest.byteRangeAccessSupported = YES;
  if (range) [range respondWithData:data];
  if (range && range.currentOffset < total && (range.requestsAllDataToEndOfResource ||
      range.currentOffset - range.requestedOffset < range.requestedLength)) {
    [self read:request];
  } else {
    [_requests removeObjectForKey:request];
    [request finishLoading];
  }
}
- (phub::hls::Stream *)stream { return _reader ? &_reader->stream : nullptr; }
- (void)useAudioOf:(PHTrackLoader *)video {
  _reader=video->_reader;
  _contentLength=_reader->stream.Audio()->Size();
}
- (uint64_t)takeEstimate { return _reader ? _reader->stream.TakeEstimate() : 0; }
- (void)prepareHLS:(NSString *)identifier estimate:(uint64_t)estimate cursor:(phub::hls::Cursor)cursor ready:(void (^)(NSArray *options))ready {
  auto reader=_reader=std::make_shared<PHHLSReader>(_context);
  NSString *address=_source[@"src"];
  __weak PHTrackLoader *weak=self;
  dispatch_async(reader->queue, ^{
    NSMutableArray *options=nil;
    long long total=0;
    try {
      reader->stream.Open(address.UTF8String,identifier.UTF8String,estimate,cursor);
      total=reader->stream.Size();
      options=[NSMutableArray array];
      for (int height:reader->stream.Heights()) {
        if (!options.count) [options addObject:@{@"id":@"auto",@"label":@"自动"}];
        [options addObject:@{@"id":@(height).stringValue,@"label":[NSString stringWithFormat:@"%dP",height]}];
      }
    } catch (...) { options=nil; }
    dispatch_async(dispatch_get_main_queue(), ^{
      PHTrackLoader *loader=weak;
      if (!loader || !reader->active) return;
      loader->_contentLength=total;
      ready([loader->_context validateSources:@[loader->_source] primary:address] ? options : nil);
    });
  });
}
- (void)read:(AVAssetResourceLoadingRequest *)request {
  AVAssetResourceLoadingDataRequest *range = request.dataRequest;
  long long start = MAX(range.currentOffset, range.requestedOffset);
  long long remaining = range ? (range.requestsAllDataToEndOfResource ? 512*1024 :
      range.requestedLength - (start - range.requestedOffset)) : 2;
  if (remaining <= 0 || start < 0 || start > LLONG_MAX - 512*1024) {
    [self respond:request bytes:nil total:0];
    return;
  }
  long long end = start + MIN(remaining,512*1024) - 1;
  __weak PHTrackLoader *weak = self;
  if (_reader) {
    auto reader=_reader;
    BOOL audio=_audio;
    long long total=_contentLength;
    dispatch_async(reader->queue, ^{
      if (!reader->active) return;
      NSData *data=nil;
      try {
        auto value=(audio ? reader->stream.Audio() : &reader->stream)->Read(start,end-start+1);
        data=[NSData dataWithBytes:value.data() length:value.size()];
      } catch (...) {}
      dispatch_async(dispatch_get_main_queue(), ^{
        PHTrackLoader *loader=weak;
        if (!loader || !reader->active || ![loader->_requests objectForKey:request]) return;
        BOOL ok=data.length && [loader->_context validateSources:@[loader->_source] primary:loader->_source[@"src"]];
        [loader respond:request bytes:data total:ok ? total : 0];
      });
    });
    return;
  }
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) {
    PHMovie lease = _movie;
    long long total = _contentLength;
    if (start >= total || ![_context validateSources:@[_source] primary:_source[@"src"]]) {
      [self respond:request bytes:nil total:0];
      return;
    }
    NSUInteger count = MIN(end+1,total)-start;
    dispatch_async(lease->queue, ^{
      if (!lease->active) return;
      NSMutableData *data = [NSMutableData dataWithLength:count];
      BOOL ok = lease->movie.Read(start,(uint8_t *)data.mutableBytes,count) == count;
      dispatch_async(dispatch_get_main_queue(), ^{
        if (lease->active) [weak respond:request bytes:ok ? data : nil total:total];
      });
    });
    return;
  }
#endif
  dispatch_block_t abort = [_context readSource:_source from:start to:end reply:^(NSData *data, NSHTTPURLResponse *response) {
    PHTrackLoader *strong = weak;
    if (!strong || ![strong->_requests objectForKey:request]) return;
    [strong respond:request bytes:data total:PHRangeLength(data,response,start,end,strong->_contentLength)];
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
  if (!tracks) {
    if (![value isKindOfClass:NSArray.class]) return nil;
    for (id row in value) {
      if (![row isKindOfClass:NSDictionary.class] || ![row[@"src"] isKindOfClass:NSString.class] ||
          [[NSURL URLWithString:row[@"src"]].pathExtension.lowercaseString isEqual:@"m3u8"]) return nil;
    }
    return value;
  }
  if (![value isKindOfClass:NSDictionary.class] || [value count] != 2 ||
      ![value[@"videoSrc"] isKindOfClass:NSDictionary.class] ||
      ![value[@"audioSrc"] isKindOfClass:NSDictionary.class] ||
      [value[@"videoSrc"][@"src"] isEqual:value[@"audioSrc"][@"src"]]) return nil;
  for (id row in @[value[@"videoSrc"],value[@"audioSrc"]])
    if (![row[@"src"] isKindOfClass:NSString.class] ||
        [[NSURL URLWithString:row[@"src"]].pathExtension.lowercaseString isEqual:@"m3u8"]) return nil;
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

static NSArray *PHDanmakuRows(NSString *raw) {
  if (![raw isKindOfClass:NSString.class] || raw.length > 32768 ||
      [raw lengthOfBytesUsingEncoding:NSUTF8StringEncoding] > 32768) return @[];
  NSArray *rows = PHVideoJSON(raw,32768);
  if (![rows isKindOfClass:NSArray.class] || rows.count > 64) return @[];
  NSInteger previous = -1;
  NSMutableOrderedSet *unique = [NSMutableOrderedSet orderedSet];
  for (NSDictionary *row in rows) {
    if (![row isKindOfClass:NSDictionary.class] || row.count != 2) return @[];
    NSNumber *at = row[@"atMs"];
    NSString *text = row[@"text"];
    if (![at isKindOfClass:NSNumber.class] || CFGetTypeID((__bridge CFTypeRef)at) == CFBooleanGetTypeID() ||
        CFNumberIsFloatType((__bridge CFNumberRef)at) || at.doubleValue < 0 || at.doubleValue > 86400000 ||
        at.integerValue < previous || ![text isKindOfClass:NSString.class] || text.length > 100 ||
        ![text stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length) return @[];
    // Match encodeDanmaku's C0 / C1 check. Foundation's controlCharacterSet
    // also contains zero-width joiners used in valid emoji sequences.
    for (NSUInteger i=0; i<text.length; ++i) {
      unichar c = [text characterAtIndex:i];
      if (c < 0x20 || (c >= 0x7f && c <= 0x9f)) return @[];
    }
    [unique addObject:row];
    previous = at.integerValue;
  }
  return unique.array;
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
  id _revoke, _stall, _ended, _timeline, _jump;
  NSUInteger _generation;
  CMTime _resumeAt;
  phub::hls::Cursor _cursor;
  BOOL _paused, _split, _didLoad, _didEnd, _hls;
  NSArray *_danmaku;
  NSString *_playbackID;
  NSArray *_options, *_previousSources;
  NSString *_quality, *_target, *_token;
  PHResponse _selection;
  NSUInteger _deadline, _previousIndex;
  BOOL _previousSplit;
  float _resumeRate;
  uint64_t _estimate;
  NSTimeInterval _nextAdaptation;
  AVPlayerItemVideoOutput *_probe;
#if PH_MEDIA_HAS_CLEAR_KEY
  PHMovie _movie, _previousMovie;
  PHTrackLoader *_previousLoader;
#endif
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
- (void)updateDanmaku:(NSString *)raw {
  NSArray *rows = _sources ? PHDanmakuRows(raw) : @[];
  if ([_danmaku isEqual:rows]) return;
  _danmaku = rows;
  if (_onDanmaku) _onDanmaku(_item,rows);
}
- (void)reset {
  if (_item && _onDanmaku) _onDanmaku(nil,@[]);
  PHPageDownloads *state = PHDownloads(_context);
  if (state.player == self) {
    [state cancelQuery];
    state.downloadKey = nil;
    state.player = nil;
    state.candidate = nil;
    state.sources = nil;
    state.playable = nil;
    state.loadedItem = nil;
  }
  if (_jump) { [NSNotificationCenter.defaultCenter removeObserver:_jump]; _jump = nil; }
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
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) { [self close]; return; }
#endif
  if (_previousSources && ![self restoreQuality]) { [self close]; return; }
  [self finishQuality:@"cancelled"];
  _playbackID = nil;
  [self pause];
  [self seek:kCMTimeZero];
}
- (void)close {
  ++_generation;
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) { _movie->active = false; _movie.reset(); }
#endif
  _cursor={};
  _hls = NO;
  _nextAdaptation=0;
  _danmaku = nil;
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
- (void)rejectSource {
  [self close];
  if (_onFailure) _onFailure();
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
  [self load:primary sources:json tracks:tracks playbackID:playbackID cencKey:nil cencKid:nil];
}
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks playbackID:(NSString *)playbackID
     cencKey:(NSString *)key cencKid:(NSString *)kid {
  // Playback IDs carry no permissions. Only this mounted, live player can
  // transfer its timeline, never a different account, new element or session.
  BOOL resume = !key && !kid && playbackID.length > 0 && [playbackID isEqual:_playbackID];
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) resume = NO;
#endif
  BOOL ready = _item.status == AVPlayerItemStatusReadyToPlay;
  BOOL paused = ready ? _player.timeControlStatus == AVPlayerTimeControlStatusPaused : _paused;
  CMTime position = ready ? _player.currentTime : _resumeAt;
  [self close];
  if (key || kid) {
#if PH_MEDIA_HAS_CLEAR_KEY
    if (json || tracks || !(_movie = PHAuthorizedMovie(key, kid))) { [self fail]; return; }
#else
    [self fail]; return;
#endif
  }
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
  _hls=_hlsHint || ([primary isKindOfClass:NSString.class] &&
      [[NSURL URLWithString:primary].pathExtension.lowercaseString isEqual:@"m3u8"]);
  if (_hls && (key || kid || tracks || json)) { [self fail]; return; }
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
    if (_hls) {
      __weak PHDirectPlayer *weak=self;
      __weak PHTrackLoader *weakLoader=video;
      NSString *selected=_previousSources ? _target : (_quality ?: @"auto");
      [video prepareHLS:selected estimate:_previousSources ? _estimate : 0 cursor:_cursor ready:^(NSArray *options) {
        PHDirectPlayer *strong=weak;
        PHTrackLoader *loader=weakLoader;
        if (!strong || !loader || strong->_loaders.firstObject!=loader) return;
        if (!options || (strong->_previousSources && ![[options valueForKey:@"id"] containsObject:selected])) {
          [strong fail]; return;
        }
        auto stream=loader.stream;
        if (stream->Finished()) {
          [strong finishEpisode];
          return;
        }
        if (!strong->_cursor.url.empty()) strong->_resumeAt=CMTimeMake(stream->Resume(),1000);
        if (!strong->_previousSources) {
          strong->_options=options;
          strong->_quality=options.count ? selected : nil;
          if (strong.onQualityMenu) strong.onQualityMenu(options,strong->_quality);
        }
        if (stream->Audio()) {
          PHTrackLoader *audio=[[PHTrackLoader alloc] initWithContext:strong->_context source:strong->_sources[strong->_index] audio:YES];
          [audio useAudioOf:loader];
          [strong prepareVideo:loader audio:audio];
        } else [strong install:loader.asset];
      }];
      return;
    }
#if PH_MEDIA_HAS_CLEAR_KEY
    if (_movie) {
      __weak PHDirectPlayer *weak = self;
      __weak PHTrackLoader *weakLoader = video;
      [video prepareMovie:_movie ready:^(BOOL ok) {
        PHDirectPlayer *strong = weak;
        PHTrackLoader *current = weakLoader;
        if (!strong || !current || strong->_loaders.firstObject != current) return;
        if (!ok) { [strong fail]; return; }
        [strong install:current.asset];
      }];
      return;
    }
#endif
    [self install:video.asset];
    return;
  }
  PHTrackLoader *audio = [[PHTrackLoader alloc] initWithContext:_context source:_sources[1] audio:YES];
  [self prepareVideo:video audio:audio];
}
- (void)prepareVideo:(PHTrackLoader *)video audio:(PHTrackLoader *)audio {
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
- (void)finishEpisode {
  if (_didEnd) return;
  _didEnd=YES;
  NSString *episode=_playbackID;
  _playbackID=nil;
  if (_onEnded) _onEnded(episode ? @{@"playbackId":episode} : @{});
}
- (void)install:(AVAsset *)asset {
  _item = [AVPlayerItem playerItemWithAsset:asset];
  if (_previousSources) {
    _probe = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:nil];
    [_item addOutput:_probe];
  }
  [_item addObserver:self forKeyPath:@"status" options:NSKeyValueObservingOptionNew context:nullptr];
  __weak PHDirectPlayer *weak = self;
  _didEnd = NO;
  _ended = [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemDidPlayToEndTimeNotification
      object:_item queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *notification) {
    PHDirectPlayer *strong = weak;
    if (!strong || notification.object != strong->_item || strong->_didEnd || strong->_probe) return;
    if (strong->_hls) {
      auto next=strong->_loaders.firstObject.stream->Next();
      if (next.follow) {
        strong->_cursor=std::move(next);
        strong->_resumeAt=kCMTimeZero;
        strong->_paused=NO;
        [strong prepare];
        return;
      }
    }
    [strong finishEpisode];
  }];
  _stall = [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemFailedToPlayToEndTimeNotification
      object:_item queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *notification) {
    [weak failItem:notification.object];
  }];
  [_player replaceCurrentItemWithPlayerItem:_item];
  if (_onDanmaku) _onDanmaku(_item,_danmaku ?: @[]);
  __weak AVPlayerItem *expected = _item;
  _timeline = [_player addPeriodicTimeObserverForInterval:CMTimeMake(33,100)
      queue:dispatch_get_main_queue() usingBlock:^(CMTime time) {
    PHDirectPlayer *strong = weak;
    AVPlayerItem *item = expected;
    if (!strong || !item || strong->_item != item ||
        item.status != AVPlayerItemStatusReadyToPlay) return;
    double current = CMTimeGetSeconds(time), duration = CMTimeGetSeconds(item.duration);
    if (isfinite(current) && current >= 0 && isfinite(duration) && duration > 0) {
      if (strong.player.rate > 0 && current + .05 < duration) strong->_didEnd = NO;
      if (strong->_hls && strong.player.rate>0) strong->_resumeRate=strong.player.rate;
      if (strong.onTimeUpdate) strong.onTimeUpdate(current,duration);
      if (strong->_item==item && strong->_hls && [strong->_quality isEqual:@"auto"] &&
          !strong->_target && strong.player.rate>0 && current+4<duration &&
          NSProcessInfo.processInfo.systemUptime>=strong->_nextAdaptation) {
        uint64_t estimate=[strong->_loaders.firstObject takeEstimate];
        if (estimate) {
          strong->_estimate=estimate;
          [strong selectQuality:@"auto" reply:nil];
        }
      }
    }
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
  if (_hls) return;
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie) return;
#endif
  PHPageDownloads *state = PHDownloads(_context);
  state.player = self;
  state.playable = NSUUID.UUID.UUIDString;
  state.loadedItem = _item;
  state.speed = _player.rate > 0 ? _player.rate : 1;
  state.jumps = 0;
  __weak PHPageDownloads *page = state;
  _jump = [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemTimeJumpedNotification
      object:_item queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
    PHPageDownloads *live = page;
    if (live.loadedItem == note.object) live.jumps += 1;
  }];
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
  if (_hls) return;
  NSDictionary *menu = PHVideoJSON(raw,16384);
  NSArray *options = _sources ? PHVideoOptions(menu) : nil;
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_movie && raw && (!_playbackID.length || !options.count)) { [self fail]; return; }
#endif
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
  BOOL adapting=_estimate!=0;
  _estimate=0;
  ++_deadline;
  _target = nil;
  _token = nil;
  _selection = nil;
#if PH_MEDIA_HAS_CLEAR_KEY
  [_previousLoader close];
  _previousLoader = nil;
  _previousMovie.reset();
#endif
  _previousSources = nil;
  if (!code) {
    if ([[_options valueForKey:@"id"] containsObject:target]) _quality = target;
    if (_onQualityMenu) _onQualityMenu(_options ?: @[],_quality);
    if (!adapting && _onQualityEvent) _onQualityEvent(@"qualitychange",@{@"id":target});
  } else if (!adapting && ![code isEqual:@"cancelled"] && _onQualityEvent) {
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
#if PH_MEDIA_HAS_CLEAR_KEY
  if (_previousLoader) {
    [self reset];
    _movie = std::move(_previousMovie);
    _loaders = @[_previousLoader];
    _previousLoader = nil;
    [self install:[_loaders.firstObject asset]];
    return YES;
  }
#endif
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
  if (!_estimate && [_quality isEqual:identifier]) return PHQualityReply(reply,nil);
  _target = identifier;
  _selection = [reply copy];
  if (_hls) {
    _nextAdaptation=NSProcessInfo.processInfo.systemUptime+12;
    [self qualityDeadline];
    [self switchToSources:_sources split:NO];
    return;
  }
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
  if ([primary isKindOfClass:NSString.class] &&
      [[NSURL URLWithString:primary].pathExtension.lowercaseString isEqual:@"m3u8"]) {
    [self finishQuality:@"invalid_value"]; return;
  }
  BOOL split = request[@"mediaTracks"] != nil;
#if PH_MEDIA_HAS_CLEAR_KEY
  PHMovie replacement;
  if (_movie) {
    NSDictionary *pair = request[@"clearKey"];
    if (![pair isKindOfClass:NSDictionary.class] || pair.count != 2 || split ||
        request[@"mediaSources"] || !(_playbackID.length) ||
        !(replacement = PHAuthorizedMovie(pair[@"key"],pair[@"kid"]))) {
      [self finishQuality:@"invalid_value"]; return;
    }
  } else
#endif
  if (request[@"clearKey"]) { [self finishQuality:@"invalid_value"]; return; }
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
#if PH_MEDIA_HAS_CLEAR_KEY
    if (replacement) {
      // Keep just the last approved loader alive until a frame confirms the new level.
      strong->_previousLoader = strong->_loaders.firstObject;
      strong->_previousMovie = strong->_movie;
      strong->_loaders = nil;
      strong->_movie = replacement;
    }
#endif
    [strong switchToSources:sources split:split];
  }];
}
- (void)switchToSources:(NSArray *)sources split:(BOOL)split {
  // Capture the live AVKit timeline only after resolving the new grant.
  _previousSources=_sources;
  _previousIndex=_index;
  _previousSplit=_split;
  _resumeAt=_player.currentTime;
  if (_hls && CMTIME_IS_NUMERIC(_resumeAt))
    _cursor=_loaders.firstObject.stream->Position(MAX(0,CMTimeGetSeconds(_resumeAt)*1000));
  _paused=_player.timeControlStatus==AVPlayerTimeControlStatusPaused;
  _resumeRate=_player.rate>0 ? _player.rate : 1;
  _sources=sources;
  _split=split;
  _index=0;
  [self prepare];
}
@end
