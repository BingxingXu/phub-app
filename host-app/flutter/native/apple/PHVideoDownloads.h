// Lives with one approved PHDirect page. Never persist request URLs, headers,
// grant tokens or partial files in the durable library. Only a matching
// Flutter confirmation for the currently prepared item can create a job.
#import <objc/runtime.h>
#import <Network/Network.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/mount.h>
#include <unistd.h>

@interface PHVideoJob : NSObject
@property(nonatomic,weak) PHDirect *context;
@property(nonatomic,copy) NSString *key;
@property(nonatomic,copy) NSArray<NSDictionary *> *sources;
@property(nonatomic,strong) NSURL *temporary, *destination;
@property(nonatomic,copy) dispatch_block_t abort;
@property(nonatomic,copy) NSString *validator;
@property(nonatomic,copy) NSData *background;
@property(nonatomic) NSInteger track;
@property(nonatomic) NSUInteger epoch;
@property(nonatomic) long long length, offset, bytes;
@property(nonatomic) BOOL running, queued, failed, restartRequired, unmetered;
- (void)pause;
- (void)resume;
- (void)next;
- (void)verify;
@end

@interface PHPageDownloads : NSObject
@property(nonatomic,weak) PHDirectPlayer *player;
// This handle belongs to the mounted item. Downloading consumes only "candidate".
@property(nonatomic,copy) NSString *playable;
@property(nonatomic,weak) AVPlayerItem *loadedItem;
@property(nonatomic) NSUInteger jumps;
@property(nonatomic) float speed;
@property(nonatomic,weak) PHVideoJob *collecting;
@property(nonatomic,copy) NSString *episode;
@property(nonatomic,strong) nw_path_monitor_t monitor;
@property(nonatomic) BOOL unmetered;
- (void)watchNetwork;
@property(nonatomic,copy) NSArray *sources;
@property(nonatomic,copy) NSString *candidate;
@property(nonatomic,copy) NSString *title, *query, *source, *answer;
@property(nonatomic,copy) void (^emit)(NSString *);
@property(nonatomic) BOOL meta, prepTracks;
@property(nonatomic,copy) NSString *downloadKey, *trackKind;
@property(nonatomic,copy) NSDictionary *trackSegments, *trackPage;
@property(nonatomic) NSUInteger segment, cursor;
@property(nonatomic) NSTimeInterval deadline;
- (void)cancelQuery;
@property(nonatomic,strong) NSMutableArray<PHVideoJob *> *jobs;
- (void)advance;
@end

@implementation PHPageDownloads
- (void)dealloc {
  if (_monitor) nw_path_monitor_cancel(_monitor);
}
- (void)watchNetwork {
  if (_monitor) return;
  _monitor = nw_path_monitor_create();
  if (!_monitor) return;
  __weak PHPageDownloads *weak = self;
  nw_path_monitor_set_queue(_monitor, dispatch_get_main_queue());
  nw_path_monitor_set_update_handler(_monitor, ^(nw_path_t path) {
    PHPageDownloads *state = weak;
    if (!state.monitor) return;
    state.unmetered = nw_path_get_status(path) == nw_path_status_satisfied &&
                      !nw_path_is_expensive(path) && !nw_path_is_constrained(path);
    [state advance];
  });
  nw_path_monitor_start(_monitor);
}
- (void)advance {
  for (PHVideoJob *job in _jobs) if (job.running) return;
  for (PHVideoJob *job in _jobs) {
    if (!job.queued || (job.unmetered && !_unmetered)) continue;
    job.queued = NO;
    [job resume];
    if (job.running) return;
    job.failed = YES;
  }
}
- (void)cancelQuery {
  _query = _source = _answer = nil;
  _collecting = nil;
  _trackKind = nil;
  _trackPage = nil;
  _deadline = 0;
}
- (void)invalidated:(NSNotification *)note {
  [self cancelQuery];
  _meta = _prepTracks = NO;
  _downloadKey = nil;
  _title = nil;
  (void)note;
  for (PHVideoJob *job in _jobs) [job pause];
  [_jobs removeAllObjects];
  if (_monitor) nw_path_monitor_cancel(_monitor);
  _monitor = nil;
  _unmetered = NO;
  _sources = nil;
  _candidate = nil;
  _player = nil;
  _playable = nil;
  _loadedItem = nil;
}
@end

static PHPageDownloads *PHDownloads(PHDirect *page) {
  static char association;
  if (!page) return nil;
  PHPageDownloads *state = objc_getAssociatedObject(page,&association);
  if (!state) {
    state = [PHPageDownloads new];
    state.jobs = [NSMutableArray array];
    objc_setAssociatedObject(page,&association,state,OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    [NSNotificationCenter.defaultCenter addObserver:state selector:@selector(invalidated:)
        name:@"PHDirectInvalidated" object:page];
  }
  return state;
}

static BOOL PHDisplayText(id value, NSUInteger limit) {
  if (![value isKindOfClass:NSString.class] || [value length] > limit) return NO;
  NSString *trimmed = [value stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
  return trimmed.length && ![trimmed hasPrefix:@"//"] && ![value containsString:@"://"] &&
      ![[value lowercaseString] containsString:@"access_token="] &&
      [value rangeOfCharacterFromSet:[NSCharacterSet characterSetWithRange:NSMakeRange(0,1)]].location == NSNotFound;
}

// Keep only user-facing text and cue times. Never persist the page RPC envelope.
static NSData *PHPrepBackground(NSDictionary *data, NSString *episode) {
  NSDictionary *video = data[@"video"], *status = data[@"status"];
  if (![video isKindOfClass:NSDictionary.class] || ![status isKindOfClass:NSDictionary.class] ||
      ![status[@"video"] isEqual:@"ready"] || !episode.length) return nil;
  if (![episode isEqual:video[@"episode"]]) return nil;
  NSMutableDictionary *info = [NSMutableDictionary dictionary];
  for (NSString *key in @[@"title",@"description",@"author",@"part"]) {
    NSString *value = video[key];
    if (PHDisplayText(value,220)) info[key] = value;
  }
  NSMutableDictionary *meta = [@{@"video":info} mutableCopy];
  for (NSString *key in @[@"comments",@"danmaku",@"subtitles"]) {
    if (![data[key] isKindOfClass:NSArray.class]) continue;
    NSMutableArray *rows = [NSMutableArray array];
    for (id row in data[key]) {
      if (![row isKindOfClass:NSDictionary.class] || !PHDisplayText(row[@"text"],100)) continue;
      if ([key isEqual:@"comments"]) [rows addObject:@{@"text":row[@"text"]}];
      else if ([row[@"from"] isKindOfClass:NSNumber.class] && [row[@"from"] doubleValue] >= 0 &&
               [row[@"from"] doubleValue] <= 86400)
        [rows addObject:@{@"from":row[@"from"],@"text":row[@"text"]}];
      if (rows.count >= 8) break;
    }
    meta[key] = rows;
  }
  return [NSJSONSerialization dataWithJSONObject:meta options:0 error:nil];
}

static BOOL PHTrackNumber(id n, NSUInteger max) {
  return [n isKindOfClass:NSNumber.class] && CFGetTypeID((__bridge CFTypeRef)n) != CFBooleanGetTypeID() &&
      [n doubleValue] >= 0 && [n doubleValue] <= max && [n doubleValue] == [n unsignedIntegerValue];
}

// One outstanding tool call per page. The worker pulls the next page only
// while preparation is active. No page RPC, URL or episode ID goes to disk.
static BOOL PHRequestTrack(PHPageDownloads *state) {
  if (!state.trackKind || !state.emit || ![state.source isEqual:state.downloadKey]) return NO;
  state.query = NSUUID.UUID.UUIDString;
  state.deadline = NSProcessInfo.processInfo.systemUptime + 12;
  NSDictionary *args = @{@"kind":state.trackKind,@"segment":@(state.segment),@"cursor":@(state.cursor)};
  NSData *packet = [NSJSONSerialization dataWithJSONObject:
      @{@"id":state.query,@"name":@"page.prepTracks",@"arguments":args} options:0 error:nil];
  state.emit([[NSString alloc] initWithData:packet encoding:NSUTF8StringEncoding]);
  return YES;
}

static NSDictionary *PHTrackPage(NSDictionary *result, PHPageDownloads *state) {
  NSArray *rows = result[@"rows"];
  NSNumber *next = result[@"next"];
  // Missing subtitles (for example when signed out) need not suppress
  // independent public tracks. Never accept cue data on an error response.
  if (result.count == 1 && [result[@"error"] isKindOfClass:NSString.class]) {
    rows = @[];
    next = @0;
  } else if (![state.episode isEqual:result[@"episode"]] || ![rows isKindOfClass:NSArray.class] ||
      rows.count > 256 || !PHTrackNumber(next,20000) ||
      (next.integerValue && (!rows.count || next.unsignedIntegerValue != state.cursor + rows.count))) return nil;
  NSMutableArray *safe = [NSMutableArray array];
  for (NSDictionary *row in rows) {
    if (![row isKindOfClass:NSDictionary.class]) return nil;
    NSString *text = row[@"text"];
    NSNumber *from = row[@"from"];
    if (!PHDisplayText(text,320) ||
        ![from isKindOfClass:NSNumber.class] || CFGetTypeID((__bridge CFTypeRef)from) == CFBooleanGetTypeID() ||
        from.doubleValue < 0 || from.doubleValue > 86400) continue;
    [safe addObject:@{@"from":from,@"text":text}];
  }
  state.cursor = next.unsignedIntegerValue;
  NSString *kind = state.trackKind;
  if (!state.cursor && ++state.segment > [state.trackSegments[kind] unsignedIntegerValue]) {
    state.segment = 1;
    state.trackKind = [kind isEqual:@"subtitles"] && [state.trackSegments[@"danmaku"] integerValue] ?
        @"danmaku" : nil;
  }
  return @{@"kind":kind,@"rows":safe,@"more":@(state.trackKind != nil)};
}

@implementation PHVideoJob
- (void)dealloc {
  if (_abort) _abort();
  if (_temporary) [NSFileManager.defaultManager removeItemAtURL:_temporary error:nil];
}
- (void)pause {
  _running = _queued = NO;
  ++_epoch;
  dispatch_block_t cancel = _abort;
  _abort = nil;
  if (cancel) cancel();
}
- (void)fail {
  [self pause];
  _failed = YES;
  [PHDownloads(_context) advance];
}
- (void)resume {
  if (_running || !_context.available || !_sources.count) return;
  if (_restartRequired) {
    // A changed representation or an undecodable finished file cannot
    // resume at the old offset. Stage the retry in a fresh directory.
    NSURL *folder = [[NSURL fileURLWithPath:NSTemporaryDirectory() isDirectory:YES]
        URLByAppendingPathComponent:NSUUID.UUID.UUIDString];
    if (![NSFileManager.defaultManager createDirectoryAtURL:folder withIntermediateDirectories:NO
        attributes:@{NSFilePosixPermissions:@0700} error:nil]) return;
    [NSFileManager.defaultManager removeItemAtURL:_temporary error:nil];
    _temporary = folder;
    _track = _bytes = _length = _offset = 0;
    _validator = nil;
    _restartRequired = NO;
  }
  _failed = NO;
  _running = YES;
  ++_epoch;
  [self next];
}
// Probe the local tracks off the main queue before publishing. The asset
// must never follow a reference from a downloaded file to another resource.
- (void)verify {
  NSURL *folder = _temporary;
  BOOL split = _sources.count == 2;
  NSUInteger epoch = _epoch;
  __weak PHVideoJob *weak = self;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
    NSDictionary *options = @{AVURLAssetReferenceRestrictionsKey:@(AVAssetReferenceRestrictionForbidAll)};
    AVURLAsset *video = [AVURLAsset URLAssetWithURL:[folder URLByAppendingPathComponent:@"video.mp4"] options:options];
    AVAssetTrack *picture = [video tracksWithMediaType:AVMediaTypeVideo].firstObject;
    BOOL ok = video.playable && picture && CMTIME_IS_NUMERIC(picture.timeRange.duration) &&
              CMTimeGetSeconds(picture.timeRange.duration) > 0;
    if (ok && split) {
      AVURLAsset *audio = [AVURLAsset URLAssetWithURL:[folder URLByAppendingPathComponent:@"audio.m4a"] options:options];
      AVAssetTrack *sound = [audio tracksWithMediaType:AVMediaTypeAudio].firstObject;
      ok = audio.playable && sound && CMTimeGetSeconds(CMTimeRangeGetIntersection(picture.timeRange,sound.timeRange).duration)>0;
    }
    if (ok) {
      AVAssetImageGenerator *probe = [AVAssetImageGenerator assetImageGeneratorWithAsset:video];
      probe.maximumSize = CGSizeMake(96,96);
      CMTime end = CMTimeRangeGetEnd(picture.timeRange);
      CMTime sample = CMTimeMaximum(picture.timeRange.start,CMTimeSubtract(end,CMTimeMake(1,4)));
      CGImageRef frame = [probe copyCGImageAtTime:sample actualTime:nullptr error:nil];
      ok = frame != nullptr;
      if (frame) CGImageRelease(frame);
    }
    dispatch_async(dispatch_get_main_queue(), ^{
      PHVideoJob *job = weak;
      if (!job || job.epoch != epoch || !job.running) return;
      PHPageDownloads *state = PHDownloads(job.context);
      job.restartRequired = !ok;
      if (ok && job.background)
        [job.background writeToURL:[folder URLByAppendingPathComponent:@"background.json"] atomically:YES];
      if (!ok || ![state.jobs containsObject:job] ||
          ![NSFileManager.defaultManager moveItemAtURL:folder toURL:job.destination error:nil]) {
        [job fail]; return;
      }
      job.temporary = nil;
      job.running = NO;
      [state.jobs removeObject:job];
      [state advance];
    });
  });
}
- (void)next {
  if (!_running) return;
  if (_track == (NSInteger)_sources.count) {
    [self verify];
    return;
  }
  NSUInteger epoch = _epoch;
  if (_unmetered && !PHDownloads(_context).unmetered) {
    _running = NO;
    _queued = YES;
    [PHDownloads(_context) advance];
    return;
  }
  long long start = _offset, end = start + 512*1024 - 1;
  __weak PHVideoJob *weak = self;
  dispatch_block_t abort = [_context readSource:_sources[_track] from:start to:end reply:^(NSData *data,NSHTTPURLResponse *response) {
    PHVideoJob *job = weak;
    if (!job || !job.running || job.epoch != epoch) return;
    job.abort = nil;
    NSString *header = [response valueForHTTPHeaderField:@"Content-Range"];
    NSString *validator = [response valueForHTTPHeaderField:@"ETag"] ?: [response valueForHTTPHeaderField:@"Last-Modified"];
    long long first = -1, last = -1, total = 0;
    char extra = 0;
    BOOL changed = job.validator && ![job.validator isEqual:validator];
    if (response.statusCode != 206 || !data.length || !header ||
        sscanf(header.UTF8String,"bytes %lld-%lld/%lld%c",&first,&last,&total,&extra) != 3 ||
        first != start || last < start || last > end || last >= total || last-start+1 != (long long)data.length ||
        total > LLONG_MAX - job.bytes + start - 512*1024 ||
        (job.length && total != job.length) || changed ||
        (!start && (data.length < 12 || memcmp((const char *)data.bytes+4,"ftyp",4)))) {
      job.restartRequired = response.statusCode == 206 && (changed || (job.length && total && total != job.length));
      [job fail]; return;
    }
    if (!start) {
      struct statfs disk;
      if (statfs(job.temporary.fileSystemRepresentation,&disk) != 0 ||
          (uint64_t)disk.f_bavail * disk.f_bsize < (uint64_t)total + 96*1024*1024) {
        [job fail]; return;
      }
      job.validator = validator;
    }
    job.length = total;
    NSURL *file = [job.temporary URLByAppendingPathComponent:job.track ? @"audio.m4a" : @"video.mp4"];
    // One bounded write per reply. Resume only at the last committed byte,
    // including after ENOSPC. No file name comes from the network.
    int fd = open(file.fileSystemRepresentation,O_CREAT|O_WRONLY|O_NOFOLLOW,0600);
    if (fd < 0) { [job fail]; return; }
    struct stat info;
    if (fstat(fd,&info) || !S_ISREG(info.st_mode) || info.st_nlink != 1 || info.st_size != start) {
      close(fd); job.restartRequired = YES; [job fail]; return;
    }
    ssize_t count = pwrite(fd,data.bytes,data.length,start);
    BOOL good = count == (ssize_t)data.length;
    if (!good && ftruncate(fd,start)) { close(fd); job.restartRequired = YES; [job fail]; return; }
    if (close(fd) != 0 || !good) { job.restartRequired = good; [job fail]; return; }
    job.bytes += count;
    job.offset += count;
    if (job.offset == total) {
      job.offset = 0;
      job.length = 0;
      job.validator = nil;
      job.track++;
    }
    [job next];
  }];
  if (_running && _epoch == epoch) _abort = abort;
}
@end

// No URL, headers or new grant crosses this interface. Revalidate both legs of a
// composition even when AVFoundation can continue playing from its local buffer.
static BOOL PHPlayable(PHPageDownloads *state, PHDirect *context) {
  AVPlayerItem *item = state.loadedItem;
  double duration = item ? CMTimeGetSeconds(item.duration) : 0;
  return state.playable && item && state.player.player.currentItem == item &&
    item.status == AVPlayerItemStatusReadyToPlay && isfinite(duration) && duration > 0 && duration <= 86400 &&
    context.downloadOwner.length == 64 && [context validateSources:state.sources primary:state.sources.firstObject[@"src"]];
}

static NSDictionary *PHControlPlayer(PHPageDownloads *state, PHDirect *context, NSString *action, NSString *key) {
  NSArray<NSString *> *parts = [action componentsSeparatedByString:@":"];
  if (parts.count != 5 || action.length > 160 || ![state.playable isEqual:key] ||
      ![context.downloadOwner isEqual:parts[1]] || !PHPlayable(state,context)) return nil;
  AVPlayer *player = state.player.player;
  long long duration = llround(CMTimeGetSeconds(player.currentItem.duration)*1000);
  NSString *op = parts[2];
  if (![op isEqual:@"state"]) {
    if (![parts[4] isEqual:@(state.jumps).stringValue]) return @{@"stale":@YES};
    NSScanner *scanner = [NSScanner scannerWithString:parts[3]];
    scanner.charactersToBeSkipped = nil;
    double value = 0;
    if (![scanner scanDouble:&value] || !scanner.isAtEnd || !isfinite(value)) return nil;
    if ([op isEqual:@"play"]) {
      [state.player play];
      if (state.speed != 1) player.rate = state.speed;
    } else if ([op isEqual:@"pause"]) {
      [state.player pause];
    } else if ([op isEqual:@"seek"] && value >= 0 && value <= duration && trunc(value) == value) {
      [state.player seek:CMTimeMake((int64_t)value,1000)];
    } else if ([op isEqual:@"speed"] && value >= .25 && value <= 4) {
      state.speed = (float)value;
      if (player.rate > 0) player.rate = state.speed;
    } else if ([op isEqual:@"volume"] && value >= 0 && value <= 1) {
      // Respect the mini-app's separate mute policy.
      player.volume = (float)value;
    } else return nil;
  }
  double position = CMTimeGetSeconds(player.currentTime);
  if (!isfinite(position)) return nil;
  long long ms = MAX(0, MIN(duration, llround(position*1000)));
  NSString *type = player.timeControlStatus == AVPlayerTimeControlStatusPlaying ? @"playing" :
    player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate ? @"buffering" :
    ms == duration ? @"ended" : @"paused";
  return @{@"type":type, @"durationMs":@(duration), @"positionMs":@(ms), @"jumps":@(state.jumps)};
}

@implementation PHDirectPlayer (Downloads)
+ (void)onTool:(void (^)(NSString *))emit context:(PHDirect *)context {
  PHDownloads(context).emit = emit;
}
+ (NSDictionary *)page:(PHDirect *)context operation:(NSString *)op json:(NSString *)raw {
  NSAssert(NSThread.isMainThread, @"page tools run on the main queue");
  NSDictionary *failure = @{@"ok":@NO,@"error":@{@"code":@"unavailable"}};
  if (!context.available || ![raw isKindOfClass:NSString.class] || raw.length > 16384) return failure;
  id input = [NSJSONSerialization JSONObjectWithData:[raw dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
  if (![input isKindOfClass:NSDictionary.class]) return failure;
  PHPageDownloads *state = PHDownloads(context);
  if ([op isEqual:@"register"]) {
    [state cancelQuery];
    state.meta = state.prepTracks = NO;
    state.downloadKey = nil;
    BOOL meta = NO, tracks = NO;
    NSArray *tools = input[@"tools"];
    if (![tools isKindOfClass:NSArray.class] || tools.count > 16 || raw.length > 8192) return failure;
    for (id tool in tools) {
      if (![tool isKindOfClass:NSDictionary.class]) return failure;
      if ([tool[@"name"] isEqual:@"page.prepTracks"]) {
        NSDictionary *schema = tool[@"inputSchema"];
        if (![schema isKindOfClass:NSDictionary.class] || tracks ||
            ![schema[@"type"] isEqual:@"object"] || ![schema[@"additionalProperties"] isEqual:@NO] ||
            ![schema[@"required"] isEqual:@[@"kind",@"segment",@"cursor"]] ||
            ![schema[@"properties"] isEqual:@{@"kind":@{@"type":@"string"},
              @"segment":@{@"type":@"integer"},@"cursor":@{@"type":@"integer"}}]) return failure;
        tracks = YES;
        continue;
      }
      if (![tool[@"name"] isEqual:@"page.metaInfo"]) continue;
      if (meta || ![tool[@"inputSchema"] isEqual:@{@"type":@"object",@"additionalProperties":@NO,
          @"properties":@{},@"required":@[]}]) return failure;
      meta = YES;
    }
    state.meta = meta && input[@"watch"] == (__bridge id)kCFBooleanTrue;
    state.prepTracks = tracks && state.meta;
  } else if ([op isEqual:@"media"]) {
    [state cancelQuery];
    NSString *title = input[@"title"];
    state.title = nil;
    state.episode = nil;
    state.downloadKey = nil;
    if (![title isKindOfClass:NSString.class] || title.length > 1024 || input[@"src"] || input[@"sessionId"]) return failure;
    if ([input[@"episode"] isKindOfClass:NSString.class] && [input[@"episode"] length] <= 128)
      state.episode = input[@"episode"];
    if (title.length <= 160) state.title = title;
  } else if ([op isEqual:@"resolve"]) {
    id result = input[@"result"];
    if (!state.query || ![state.query isEqual:input[@"id"]] || state.answer || state.trackPage ||
        ![(state.trackKind ? state.downloadKey : state.collecting ? state.collecting.key : state.candidate) isEqual:state.source] ||
        NSProcessInfo.processInfo.systemUptime >= state.deadline ||
        ![result isKindOfClass:NSDictionary.class]) return failure;
    NSData *payload = [NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
    NSString *answer = [[NSString alloc] initWithData:payload encoding:NSUTF8StringEncoding];
    if (!answer || answer.length > 4096) return failure;
    if (state.trackKind) {
      state.trackPage = PHTrackPage(result,state);
      if (!state.trackPage) { [state cancelQuery]; return failure; }
    } else if (state.collecting) {
      NSData *metadata = PHPrepBackground(result, state.episode);
      if (!metadata) { [state cancelQuery]; return failure; }
      state.collecting.background = metadata;
      NSDictionary *counts = result[@"trackSegments"];
      if (state.collecting.background && state.prepTracks && [counts isKindOfClass:NSDictionary.class]) {
        NSMutableDictionary *segments = [NSMutableDictionary dictionary];
        for (NSString *kind in @[@"subtitles", @"danmaku"]) {
          NSNumber *count = counts[kind];
          if (PHTrackNumber(count,240) && !CFNumberIsFloatType((__bridge CFNumberRef)count) && count.integerValue > 0)
            segments[kind] = count;
        }
        if (segments.count) {
          state.trackSegments = segments;
          state.downloadKey = state.source;
        }
      }
      [state cancelQuery];
    } else state.answer = answer;
  } else if (![op isEqual:@"state"]) return failure;
  return @{@"ok":@YES,@"active":@NO};
}
+ (NSDictionary *)downloads:(PHDirect *)context action:(NSString *)action key:(NSString *)key {
  NSAssert(NSThread.isMainThread, @"native page queue");
  if (!context.available) return nil;
  PHPageDownloads *state = PHDownloads(context);
  if ([action hasPrefix:@"player:"]) return PHControlPlayer(state,context,action,key);
  if ([action isEqual:@"inventory"]) {
    NSMutableSet<NSString *> *handles = [NSMutableSet set];
    if (state.candidate) [handles addObject:state.candidate];
    if (state.query) [handles addObject:state.query];
    if (state.downloadKey) [handles addObject:state.downloadKey];
    for (PHVideoJob *job in state.jobs) if (job.key) [handles addObject:job.key];
    return @{@"handles":handles.allObjects};
  }
  if ([action isEqual:@"prepStart"] || [action isEqual:@"prepNext"]) {
    if (![key isEqual:state.downloadKey] || !state.prepTracks || !state.meta || !state.player) return nil;
    if ([action isEqual:@"prepStart"]) {
      [state cancelQuery];
      state.source = key;
      state.cursor = 0;
      state.segment = 1;
      state.trackKind = [state.trackSegments[@"subtitles"] integerValue] ? @"subtitles" : @"danmaku";
      if (![state.trackSegments[state.trackKind] integerValue]) return nil;
    } else if (![key isEqual:state.source]) return nil;
    if (state.trackPage) {
      NSDictionary *page = state.trackPage;
      state.trackPage = nil;
      state.query = nil;
      if (!state.trackKind) [state cancelQuery];
      return page;
    }
    if (!state.query && !PHRequestTrack(state)) return nil;
    if (NSProcessInfo.processInfo.systemUptime >= state.deadline) { [state cancelQuery]; return nil; }
    return @{@"pending":@YES};
  }
  if ([action isEqual:@"inspect"]) {
    if (!state.meta || !state.emit || ![state.candidate isEqual:key] ||
        state.player.player.currentItem.status != AVPlayerItemStatusReadyToPlay) return nil;
    [state cancelQuery];
    state.query = NSUUID.UUID.UUIDString;
    state.source = key;
    state.deadline = NSProcessInfo.processInfo.systemUptime + 5;
    NSString *nonce = state.query;
    __weak PHPageDownloads *weak = state;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW,5*NSEC_PER_SEC),dispatch_get_main_queue(),^{
      if ([weak.query isEqual:nonce]) [weak cancelQuery];
    });
    NSData *packet = [NSJSONSerialization dataWithJSONObject:@{@"id":nonce,@"name":@"page.metaInfo",@"arguments":@{}}
          options:0 error:nil];
    state.emit([[NSString alloc] initWithData:packet encoding:NSUTF8StringEncoding]);
    return @{@"query":nonce};
  }
  if ([action isEqual:@"inspection"]) {
    if (![state.query isEqual:key] || ![state.candidate isEqual:state.source] ||
        NSProcessInfo.processInfo.systemUptime >= state.deadline) return nil;
    if (!state.answer) return @{@"pending":@YES};
    NSString *answer = state.answer;
    [state cancelQuery];
    return @{@"answer":answer};
  }
  PHVideoJob *job = nil;
  for (PHVideoJob *item in state.jobs) if ([item.key isEqual:key]) job = item;
  BOOL restricted = [action isEqual:@"downloadUnmetered"];
  if (restricted || [action isEqual:@"download"]) {
    if (job || state.jobs.count >= 8 || ![state.candidate isEqual:key] || !state.sources.count ||
        state.player.player.currentItem.status != AVPlayerItemStatusReadyToPlay) return nil;
    NSString *owner = context.downloadOwner;
    if (owner.length != 64 || [owner rangeOfCharacterFromSet:
        [NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"].invertedSet].location != NSNotFound) return nil;
    NSFileManager *fm = NSFileManager.defaultManager;
    NSURL *root = [fm URLsForDirectory:NSApplicationSupportDirectory inDomains:NSUserDomainMask].firstObject;
    root = [[root URLByAppendingPathComponent:@"PHub/Videos-v1"] URLByAppendingPathComponent:owner];
    NSDictionary *mode = @{NSFilePosixPermissions:@0700};
    if (![fm createDirectoryAtURL:root withIntermediateDirectories:YES attributes:mode error:nil]) return nil;
    [root setResourceValue:@YES forKey:NSURLIsExcludedFromBackupKey error:nil];
    NSURL *temp = [[NSURL fileURLWithPath:NSTemporaryDirectory() isDirectory:YES] URLByAppendingPathComponent:NSUUID.UUID.UUIDString];
    if (![fm createDirectoryAtURL:temp withIntermediateDirectories:NO attributes:mode error:nil]) return nil;
    job = [PHVideoJob new];
    job.context = context;
    job.unmetered = restricted;
    if (restricted) [state watchNetwork];
    job.key = state.candidate;
    // A metadata reply can arrive after a short download completes. Keep the
    // already displayed, approved title without persisting the page envelope.
    if (PHDisplayText(state.title,160))
      job.background = [NSJSONSerialization dataWithJSONObject:@{@"video":@{@"title":state.title}} options:0 error:nil];
    job.sources = state.sources;
    job.temporary = temp;
    job.destination = [root URLByAppendingPathComponent:job.key];
    state.candidate = nil;
    job.queued = YES;
    [state.jobs addObject:job];
    if (state.meta && state.emit && state.episode.length) {
      [state cancelQuery];
      state.query = NSUUID.UUID.UUIDString;
      state.source = key;
      state.collecting = job;
      state.deadline = NSProcessInfo.processInfo.systemUptime + 3;
      NSData *packet = [NSJSONSerialization dataWithJSONObject:
        @{@"id":state.query,@"name":@"page.metaInfo",@"arguments":@{}} options:0 error:nil];
      state.emit([[NSString alloc] initWithData:packet encoding:NSUTF8StringEncoding]);
    }
  } else if (![action isEqual:@"read"]) {
    if (!job) return nil;
    if ([action isEqual:@"pause"]) [job pause];
    else if ([action isEqual:@"resume"] && !job.running && !job.queued) {
      job.failed = NO;
      job.queued = YES;
      [state.jobs removeObject:job];
      [state.jobs addObject:job];
    } else if ([action isEqual:@"discard"] && !job.running && !job.queued) {
      [state.jobs removeObject:job];
    } else return nil;
  }
  [state advance];
  NSMutableArray *rows = [NSMutableArray array];
  for (PHVideoJob *item in state.jobs) {
    NSInteger pct = item.track == (NSInteger)item.sources.count ? 99 : item.length ?
        (item.track*100 + (NSInteger)((double)item.offset*100/item.length))/(NSInteger)item.sources.count : -1;
    [rows addObject:@{@"id":item.key,@"bytes":@(item.bytes),@"percent":@(pct),
        @"active":@(item.running || item.queued),@"waitingNetwork":@(item.queued && item.unmetered && !state.unmetered),@"queued":@(item.queued),@"failed":@(item.failed)}];
  }
  NSMutableDictionary *result = [@{@"jobs":rows} mutableCopy];
  if (PHPlayable(state,context)) result[@"authorizedSourceId"] = state.playable;
  if (state.jobs.count < 8 && state.candidate && state.player.player.currentItem.status == AVPlayerItemStatusReadyToPlay) {
    result[@"candidate"] = state.candidate;
    if (state.meta && state.emit) result[@"metaTool"] = @YES;
    if (state.title.length) result[@"mediaTitle"] = state.title;
    result[@"split"] = @(state.sources.count == 2);
  }
  return result;
}
@end
