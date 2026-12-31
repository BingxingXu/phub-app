#import "PHGameAgent.h"
#import "PHGameHeadline.h"
#import "../apple/PHReviewedApps.h"
#import <AVFoundation/AVFoundation.h>
#include "GameFeedback.h"
#include "../voice/weight_pins.h"
#import "PHGameFiles.h"
#include <sys/stat.h>
#import <TargetConditionals.h>
#import <CommonCrypto/CommonDigest.h>
#include <fcntl.h>
#include <dlfcn.h>
#include "PHGameState.h"
#include <unistd.h>

namespace {
NSNumber *nowMs() { return @((int64_t)(NSProcessInfo.processInfo.systemUptime * 1000)); }
std::string readPrivateFile(NSURL *url, off_t limit = 2097152) {
  int fd = open(url.fileSystemRepresentation,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK);
  if (fd < 0) return {};
  struct stat st{};
  if (fstat(fd,&st) || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_size > limit) {
    close(fd);
    return {};
  }
  std::string bytes((size_t)st.st_size,0);
  size_t pos = 0;
  while (pos < bytes.size()) {
    ssize_t count = read(fd,&bytes[pos],bytes.size()-pos);
    if (count <= 0) { bytes.clear(); break; }
    pos += (size_t)count;
  }
  close(fd);
  return bytes;
}
NSDictionary *failure(NSString *code) {
  return @{@"ok":@NO, @"error":@{@"code":code, @"message":@"本次角色操作不可用"}};
}
BOOL boundedText(id text, NSUInteger limit);
BOOL validText(id s) {
  return [s isKindOfClass:NSString.class] &&
    [s stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length;
}
NSDictionary *object(NSString *raw, NSUInteger limit) {
  NSData *bytes = [raw dataUsingEncoding:NSUTF8StringEncoding];
  if (!bytes.length || bytes.length > limit) return nil;
  id o = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
  return [o isKindOfClass:NSDictionary.class] ? o : nil;
}
NSArray *actionIDs(NSDictionary *decision) {
  if (decision.count != 2 || !validText(decision[@"observation"])) return nil;
  NSArray *actions = decision[@"actions"];
  if (![actions isKindOfClass:NSArray.class] || !actions.count || actions.count > 12) return nil;
  NSMutableArray *ids = [NSMutableArray array];
  for (NSDictionary *action in actions) {
    if (![action isKindOfClass:NSDictionary.class] || action.count != 2) return nil;
    NSString *key = action[@"id"], *label = action[@"label"];
    if (!validText(key) || key.length > 40 || !boundedText(label, 50) ||
        [key rangeOfString:@"[^a-zA-Z0-9_-]" options:NSRegularExpressionSearch].location != NSNotFound ||
        [ids containsObject:key]) return nil;
    [ids addObject:key];
  }
  return ids;
}

BOOL boundedText(id text, NSUInteger limit) {
  return validText(text) && [text lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] <= limit * 4;
}
NSData *encode(id data) {
  if (![NSJSONSerialization isValidJSONObject:data]) return nil;
  return [NSJSONSerialization dataWithJSONObject:data
      options:NSJSONWritingWithoutEscapingSlashes | NSJSONWritingSortedKeys error:nil];
}
NSString *json(id data) {
  return [[NSString alloc] initWithData:encode(data) encoding:NSUTF8StringEncoding];
}

// The game can use punctuation and non-ASCII action IDs. Keep these IDs in
// native records and pass only opaque decimal indexes to Rig's grammar.
NSArray *candidates(NSArray *actions) {
  NSMutableArray *options = [NSMutableArray array];
  NSUInteger expanded = 0;
  for (NSDictionary *action in actions) {
    NSArray *lines = action[@"lineIds"] ?: @[NSNull.null];
    for (id line in lines) {
      NSMutableDictionary *option = [@{@"actionId":action[@"id"], @"label":action[@"label"]} mutableCopy];
      if (line != NSNull.null) option[@"lineId"] = line;
      expanded += [json(option) lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] / 4;
      if (expanded > 4096) return nil;  // Android local prompt expansion limit.
      [options addObject:option];
    }
  }
  return options;
}

BOOL legalChoice(NSDictionary *input, NSDictionary *choice) {
  NSString *mode = input[@"expression"] ?: @"action";
  for (NSDictionary *action in input[@"actions"]) {
    if (![choice[@"actionId"] isEqual:action[@"id"]]) continue;
    if ([mode isEqual:@"lines"]) return choice.count == 2 && choice[@"lineId"] &&
        [action[@"lineIds"] containsObject:choice[@"lineId"]];
    if ([mode isEqual:@"free"]) return choice.count == 2 && boundedText(choice[@"reply"], 200);
    return choice.count == 1;
  }
  return NO;
}

// Only use the hash-checked local model. Never send paths, credentials or
// free-form model configuration across the Lynx interface.
BOOL verifiedModel(NSURL *file, const phub::catalog::Pin& pin) {
  NSDictionary *values = [file resourceValuesForKeys:@[NSURLFileSizeKey, NSURLIsRegularFileKey,
    NSURLIsSymbolicLinkKey] error:nil];
  if (![values[NSURLIsRegularFileKey] boolValue] || [values[NSURLIsSymbolicLinkKey] boolValue] ||
      [values[NSURLFileSizeKey] unsignedLongLongValue] != static_cast<uint64_t>(pin.bytes)) return NO;
  NSData *data = [NSData dataWithContentsOfURL:file options:NSDataReadingMappedIfSafe error:nil];
  if (data.length != static_cast<uint64_t>(pin.bytes)) return NO;
  unsigned char bytes[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, bytes);
  NSMutableString *digest = [NSMutableString string];
  for (unsigned char b : bytes) [digest appendFormat:@"%02x", b];
  return pin.digest == digest.UTF8String;
}
NSURL *gameModel(NSString *key, NSURL *installed, NSURL *bundled) {
  auto lookup = [&](const phub::catalog::Pins& pins) -> NSURL * {
    for (const auto& pin : pins) {
      if (pin.title.empty() || pin.id != key.UTF8String) continue;
      NSString *name = [[NSString stringWithUTF8String:pin.name.c_str()] stringByAppendingString:@".gguf"];
      for (NSURL *root in @[installed, bundled]) {
        NSURL *url = [root URLByAppendingPathComponent:name];
        if (verifiedModel(url, pin)) return url;
      }
    }
    return nil;
  };
  if (!installed || !bundled || !key.length) return nil;
  const auto builtin = phub::catalog::Builtin();
  for (const auto& item : builtin) if (item.id == key.UTF8String) return lookup(builtin);
  if (![key hasPrefix:@"phub-v"]) return nil;
  try {
    return lookup(phub::catalog::Companions(readPrivateFile(
        [installed URLByAppendingPathComponent:@"companion-v1"], 32768)));
  } catch (...) { return nil; }
}
// Keep the signed libraries resident while Rust may hold a model. No paths
// or symbol names supplied by a game are used for loading a library.
struct GameRuntime {
  decltype(&phub_game_run) run = nullptr;
  const void *llama = nullptr;
  explicit GameRuntime(NSURL *contents) {
#if TARGET_OS_IOS
    (void)contents;
    void *rig = RTLD_DEFAULT, *api = RTLD_DEFAULT;
#else
    auto load = [&](NSString *name) {
      NSURL *url = [contents URLByAppendingPathComponent:name];
      return dlopen(url.fileSystemRepresentation, RTLD_LOCAL | RTLD_NOW | RTLD_FIRST);
    };
    void *rig = load(@"Frameworks/libPHubRig.dylib");
    void *api = load(@"Frameworks/libPHubLlama.dylib");
#endif
    if (rig) run = reinterpret_cast<decltype(run)>(dlsym(rig, "phub_game_run"));
    if (api) {
      auto table = reinterpret_cast<const void *(*)()>(dlsym(api, "phub_llama_v2"));
      if (table) llama = table();
    }
  }
  NSDictionary *perform(NSDictionary *request, NSProgress *token = nil,
                        NSString *(^provider)(NSString *,NSString *) = nil) const {
    NSData *payload = encode(request);
    if (!run || !payload.length || payload.length > RigLimit || token.cancelled) return nil;
    auto handle = [&](NSDictionary *event) -> NSDictionary * {
      if ([event[@"op"] isEqual:@"cancelled"]) return @{@"cancelled":@(token.cancelled)};
      if (token.cancelled || !provider || ![event[@"op"] isEqual:@"model"] ||
          !validText(event[@"input"]) || !validText(event[@"system"])) return nil;
      NSString *text = provider(event[@"system"],event[@"input"]);
      return validText(text) && !token.cancelled ? @{@"text":text} : nil;
    };
    auto callback = [](void *ctx, const uint8_t *bytes, size_t count, uint8_t *out, size_t capacity) -> ptrdiff_t {
      @autoreleasepool {
        if (count > RigLimit) return -1;
        NSString *wire = [[NSString alloc] initWithBytes:bytes length:count encoding:NSUTF8StringEncoding];
        NSDictionary *reply = (*static_cast<decltype(handle) *>(ctx))(object(wire,RigLimit));
        NSData *data = reply ? encode(reply) : nil;
        if (!data.length || data.length > capacity) return -1;
        memcpy(out,data.bytes,data.length);
        return data.length;
      }
    };
    NSMutableData *output = [NSMutableData dataWithLength:32768];
    auto n = run((const uint8_t *)payload.bytes,payload.length,
                 [request[@"engine"] isEqual:@"local"] ? llama : nullptr,
                 &handle,callback,(uint8_t *)output.mutableBytes,output.length);
    if (n <= 0 || (size_t)n > output.length) return nil;
    return object([[NSString alloc] initWithBytes:output.bytes length:n encoding:NSUTF8StringEncoding],output.length);
  }
};
const GameRuntime &runtime(NSURL *contents) {
  static const GameRuntime instance(contents);
  return instance;
}
}

@implementation PHGameAgent {
  NSURL *_contents;
  BOOL (^_foreground)(void);
  PHGameConsent _consent;
  PHGameAnswer _pending;
  NSProgress *_inference;
  phub::GameState _session;
  NSNumber *_ticket;
  NSString *_handle;
  NSURL *_lexiconFolder, *_accessFile;
  NSString *_permit;
  NSString *_companionApp, *_companionRole, *_requestID;
  void (^_deliverCompanion)(NSString *);
  NSDictionary *_companionStyle;
  AVSpeechSynthesizer *_speaker;
  phub::GameFeedback _feedback;
  BOOL _listening, _eventPending;
  NSUInteger _remaining, _generation;
  NSTimeInterval _expires;
  BOOL _closed;
}
- (instancetype)initWithContents:(NSURL *)contents foreground:(BOOL (^)(void))foreground
                         consent:(PHGameConsent)consent {
  if ((self = [super init])) {
    _contents = contents;
    _permit = @"default";
    _foreground = [foreground copy];
    _consent = [consent copy];
  }
  return self;
}
// The signed parent also compares this generation when starting a remote
// request. An off/on cycle cannot revive a stale consent or model result.
- (NSString *)readPermit {
  if (!_accessFile) return @"default"; // Independent table session.
  NSError *error = nil;
  NSString *value = [NSString stringWithContentsOfURL:_accessFile encoding:NSUTF8StringEncoding error:&error];
  if ([error.domain isEqual:NSCocoaErrorDomain] && error.code == NSFileReadNoSuchFileError) return @"default";
  return value.length == 36 && [[[NSUUID alloc] initWithUUIDString:value].UUIDString isEqual:value] ? value : nil;
}
- (BOOL)companionAllowed { return _permit != nil; }
- (void)refreshCompanionAccess {
  if (!_accessFile) return;
  NSString *next = [self readPermit];
  if (next == _permit || [next isEqual:_permit]) return;
  _permit = next;
  [self revoke];
}
- (void)bindCompanionOwner:(NSString *)owner {
  if (_accessFile || _closed) return;
  if (owner.length != 64 || [owner rangeOfString:@"[^a-f0-9]" options:NSRegularExpressionSearch].location != NSNotFound) {
    _permit = nil;
    return;
  }
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                    inDomains:NSUserDomainMask].firstObject;
  _accessFile = [root URLByAppendingPathComponent:[NSString stringWithFormat:@"PHub/Chat-v1/%@/companion-access-v1",owner]];
  [self refreshCompanionAccess];
}
// _generation fences OS callbacks (including pending consent dialogs).
// Only the Rust ticket can authorize delivery of the resulting turn.
- (NSString *)beginTurn:(NSString *)task ttl:(NSInteger)ttl {
  BOOL feedback = [task isEqual:@"companion"];
  BOOL active = !_closed && _foreground() && self.companionAllowed && (!feedback || _listening);
  // A consent dialog can hold the page before inference has a ticket.
  BOOL busy = _ticket != nil || (feedback && _pending != nil);
  NSDictionary *step = _session.step(runtime(_contents).run,@"begin",
      @{@"nowMs":nowMs(), @"active":@(active), @"task":task, @"ttlMs":@(ttl), @"busy":@(busy)});
  if (![step[@"status"] isEqual:@"accepted"]) return step[@"status"] ?: @"unavailable";
  if (![step[@"ticket"] isKindOfClass:NSNumber.class]) return @"unavailable";
  _ticket = step[@"ticket"];
  return nil;
}
- (BOOL)completeTurn {
  if (!_ticket) return NO;
  BOOL active = !_closed && _foreground() && [_permit isEqual:[self readPermit]] && (!_eventPending || _listening) &&
      (!_handle || NSProcessInfo.processInfo.systemUptime < _expires);
  NSDictionary *step = _session.step(runtime(_contents).run,@"finish",
      @{@"nowMs":nowMs(), @"ticket":_ticket, @"active":@(active)});
  _ticket = nil;
  return [step[@"status"] isEqual:@"accepted"];
}
- (void)finish:(NSDictionary *)result {
  if (_ticket) {
    if ([result[@"ok"] boolValue]) {
      if (![self completeTurn]) result = failure(@"cancelled");
    } else {
      _session.step(runtime(_contents).run,@"cancel");
      _ticket = nil;
    }
  }
  PHGameAnswer reply = _pending;
  if (_requestID && self.sendCompanion) {
    NSData *cancel = [NSJSONSerialization dataWithJSONObject:@{@"cancel":_requestID} options:0 error:nil];
    self.sendCompanion([cancel base64EncodedStringWithOptions:0]);
  }
  _requestID = nil;
  _deliverCompanion = nil;
  _eventPending = NO;
  _pending = nil;
  _generation++;
  [_inference cancel];
  _inference = nil;
  if (reply) reply(result);
}
- (void)revoke {
  _listening = NO;
  _companionStyle = nil;
  [_speaker stopSpeakingAtBoundary:AVSpeechBoundaryImmediate];
  _feedback.Reset();
  _handle = nil;
  _remaining = 0;
  [self finish:failure(@"cancelled")];
}
- (void)setCompanionEngine:(NSString *)engine {
  if (![_companionEngine isEqual:engine] && (_listening || _pending || _handle)) [self revoke];
  _companionEngine = [engine copy];
}
- (void)setWeightID:(NSString *)weightID {
  if (![_weightID isEqual:weightID] && (_listening || _pending || _handle)) [self revoke];
  _weightID = [weightID copy];
}
- (void)close { _closed = YES; [self revoke]; }
- (BOOL)current:(NSUInteger)generation {
  if (_closed || generation != _generation || !_pending) return NO;
  if (_accessFile && ![_permit isEqual:[self readPermit]]) { [self refreshCompanionAccess]; return NO; }
  if (!_foreground() || (_handle && NSProcessInfo.processInfo.systemUptime >= _expires)) {
    [self revoke]; return NO;
  }
  return YES;
}
// Rust calls the provider synchronously on its worker. Bridge only the
// generated prompt to the existing scoped, cancellable account transport.
- (NSString *)remote:(NSString *)system input:(NSString *)input engine:(NSString *)engine
          generation:(NSUInteger)generation token:(NSProgress *)token {
  dispatch_semaphore_t ready = dispatch_semaphore_create(0);
  __block NSString *answer = nil;
  dispatch_async(dispatch_get_main_queue(), ^{
    if (![self current:generation] || !self.sendCompanion || token.cancelled ||
        ![self.companionEngine isEqual:engine]) {
      dispatch_semaphore_signal(ready);
      return;
    }
    self->_requestID = NSUUID.UUID.UUIDString;
    self->_deliverCompanion = ^(NSString *text) {
      answer = text;
      dispatch_semaphore_signal(ready);
    };
    NSDictionary *frame = @{@"id":self->_requestID, @"engine":engine, @"role":self->_companionRole, @"permit":self->_permit,
                            @"persona":system, @"prompt":input};
    NSString *encoded = [encode(frame) base64EncodedStringWithOptions:0];
    if (!encoded.length || encoded.length > 16384) {
      self->_requestID = nil;
      self->_deliverCompanion = nil;
      dispatch_semaphore_signal(ready);
      return;
    }
    self.sendCompanion(encoded);
  });
  while (!token.cancelled) {
    if (!dispatch_semaphore_wait(ready,dispatch_time(DISPATCH_TIME_NOW,100*NSEC_PER_MSEC))) return answer;
  }
  return nil;
}
- (void)turn:(NSString *)event context:(NSDictionary *)context actions:(NSArray *)actions
     persona:(NSDictionary *)role engine:(NSString *)engine limit:(NSUInteger)limit
  generation:(NSUInteger)generation decoded:(void (^)(NSString *))decoded {
  BOOL local = [engine isEqual:@"local"];
  const auto &api = runtime(_contents);
  if (!api.run || (local && !api.llama)) return [self finish:failure(@"unavailable")];
  NSProgress *token = [NSProgress progressWithTotalUnitCount:1];
  _inference = token;
  NSMutableDictionary *request = [@{@"op":@"turn",@"task":actions ? @"decision" : @"companion",
    @"event":event,@"engine":engine,@"limit":@(limit)} mutableCopy];
  for (NSString *key in @[@"name",@"persona",@"override",@"description"]) request[key] = role[key];
  if (actions) request[@"actions"] = actions;
  if (context) request[@"context"] = context;
  NSString *background = self.searchBackground;
  if (background.length && background.length <= 320)
    request[@"context"] = [@{@"game":context ?: @{}, @"background":background} copy];
  NSURL *bundled = _contents;
#if !TARGET_OS_IOS
  bundled = [_contents URLByAppendingPathComponent:@"Resources"];
#endif
  NSURL *support = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                      inDomains:NSUserDomainMask].firstObject;
  NSURL *installed = [support URLByAppendingPathComponent:@"PHub/Models"];
  NSString *key = [self.weightID copy] ?: @"qwen";
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0), ^{
    if (token.cancelled) return;
    NSString *(^provider)(NSString *,NSString *) = nil;
    if (local) {
      NSURL *model = gameModel(key,installed,bundled);
      if (!model) {
        dispatch_async(dispatch_get_main_queue(), ^{
          if ([self current:generation]) [self finish:failure(@"model_missing")];
        });
        return;
      }
      request[@"path"] = model.path;
      request[@"profile"] = [key isEqual:@"miniCPM"] ? @"mini" :
        [model.lastPathComponent hasPrefix:@"phub-qwen35-08b-v"] ? @"companion" : @"qwen";
    } else {
      provider = ^NSString *(NSString *system, NSString *input) {
        return [self remote:system input:input engine:engine generation:generation token:token];
      };
    }
    NSDictionary *response = runtime(self->_contents).perform(request,token,provider);
    dispatch_async(dispatch_get_main_queue(), ^{
      if (![self current:generation] || token.cancelled) return;
      self->_inference = nil;
      NSString *result = actions ? response[@"actionId"] : response[@"text"];
      BOOL legal = !actions;
      for (NSDictionary *option in actions) if ([option[@"id"] isEqual:result]) legal = YES;
      if (!legal || !boundedText(result,limit) || response[@"error"])
        return [self finish:failure(@"invalid_reply")];
      decoded(result);
    });
  });
}
- (void)timeout:(NSUInteger)generation {
  __weak PHGameAgent *weak = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 60LL * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    PHGameAgent *strong = weak;
    if (strong && [strong current:generation]) [strong finish:failure(@"timeout")];
  });
}
+ (BOOL)validSeatInput:(NSDictionary *)input {
  if (![input isKindOfClass:NSDictionary.class] || !input[@"observation"] ||
      (input[@"scene"] && !boundedText(input[@"scene"], 2000)) ||
      input.count != 2u + (input[@"scene"] != nil) + (input[@"expression"] != nil)) return NO;
  NSString *mode = input[@"expression"] ?: @"action";
  if (![@[@"action",@"lines",@"free"] containsObject:mode]) return NO;
  NSArray *actions = input[@"actions"];
  if (![actions isKindOfClass:NSArray.class] || !actions.count || actions.count > 12) return NO;
  NSData *data = encode(@{@"observation":input[@"observation"], @"actions":actions});
  if (!data.length || data.length > 16384) return NO;
  NSMutableSet *ids = [NSMutableSet set];
  for (NSDictionary *action in actions) {
    if (![action isKindOfClass:NSDictionary.class] || !validText(action[@"id"]) ||
        !validText(action[@"label"]) || [ids containsObject:action[@"id"]]) return NO;
    [ids addObject:action[@"id"]];
    if (![mode isEqual:@"lines"]) {
      if (action.count != 2) return NO;
      continue;
    }
    NSArray *lines = action[@"lineIds"];
    if (action.count != 3 || ![lines isKindOfClass:NSArray.class] || !lines.count ||
        [NSSet setWithArray:lines].count != lines.count) return NO;
    for (id line in lines) if (!validText(line)) return NO;
  }
  return YES;
}

- (void)choose:(NSArray *)options frame:(NSDictionary *)frame input:(NSDictionary *)input
       persona:(NSDictionary *)persona generation:(NSUInteger)generation {
  if (options.count > 128) return [self finish:failure(@"invalid_actions")];
  NSMutableArray *choices = [NSMutableArray array];
  for (NSDictionary *option in options) {
    NSString *label = option[@"label"];
    if (option[@"lineId"]) label = [label stringByAppendingFormat:@" · %@",option[@"lineId"]];
    [choices addObject:@{@"id":@(choices.count + 1).stringValue, @"label":label}];
  }
  [self turn:@"请选择当前席位的操作" context:frame actions:choices persona:persona engine:@"local"
       limit:64 generation:generation decoded:^(NSString *result) {
    NSUInteger index = [choices indexOfObjectPassingTest:^BOOL(NSDictionary *item, NSUInteger, BOOL *) {
      return [item[@"id"] isEqual:result];
    }];
    if (index == NSNotFound) return [self finish:failure(@"invalid_action")];
    NSMutableDictionary *choice = [options[index] mutableCopy];
    [choice removeObjectForKey:@"label"];
    void (^commit)(void) = ^{
      if (!legalChoice(input, choice)) { [self finish:failure(@"invalid_action")]; return; }
      [self finish:@{@"ok":@YES, @"choice":[choice copy]}];
    };
    if (![input[@"expression"] isEqual:@"free"]) { commit(); return; }
    NSMutableDictionary *speech = [frame mutableCopy];
    speech[@"action"] = options[index];
    [self turn:@"为当前席位的已选动作说一句简短的台词，不要透露私密信息。" context:speech
        actions:nil persona:persona engine:@"local" limit:200 generation:generation decoded:^(NSString *line) {
      choice[@"reply"] = [line stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
      commit();
    }];
  }];
}

- (void)decideSeat:(NSString *)seatId input:(NSDictionary *)seatInput
           persona:(NSDictionary *)persona reply:(PHGameAnswer)reply {
  NSAssert(NSThread.isMainThread, @"game agent queue");
  if (_closed) return reply(failure(@"closed"));
  if (!_foreground()) return reply(failure(@"background"));
  if (_pending || _handle) return reply(failure(@"busy"));
  if (!boundedText(seatId, 2000) || !boundedText(persona[@"name"], 120) ||
      ![PHGameAgent validSeatInput:seatInput]) return reply(failure(@"invalid_value"));
  // Snapshot before leaving the caller. Do not retain mutable game objects
  // or any other seat's history, private facts, grants or previous results.
  NSDictionary *input = [NSJSONSerialization JSONObjectWithData:encode(seatInput) options:0 error:nil];
  NSArray *options = candidates(input[@"actions"]);
  if (!options.count) return reply(failure(@"inference_failed"));
  NSMutableDictionary *frame = [@{@"seatId":[seatId copy], @"observation":input[@"observation"]} mutableCopy];
  if (input[@"scene"]) frame[@"scene"] = input[@"scene"];
  NSString *denied = [self beginTurn:@"decision" ttl:60000];
  if (denied) return reply(failure(denied));
  _pending = [reply copy];
  NSUInteger generation = ++_generation;
  [self timeout:generation];
  [self choose:options frame:frame input:input persona:[persona copy] generation:generation];
}

- (void)configureCompanion:(NSString *)owner appID:(NSString *)appID {
  if (![PHProfile(appID)[@"companion"] boolValue]) return;
  [self configureGodot:owner appID:appID];
}
- (void)configureGodot:(NSString *)owner appID:(NSString *)appID {
  if (_companionApp || !validText(appID) || owner.length != 64 ||
      [owner rangeOfString:@"[^a-f0-9]" options:NSRegularExpressionSearch].location != NSNotFound) return;
  [self bindCompanionOwner:owner];
  _companionApp = [appID copy];
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                    inDomains:NSUserDomainMask].firstObject;
  _lexiconFolder = [root URLByAppendingPathComponent:[@"PHub/Lexicons/" stringByAppendingString:owner]];
}
- (NSString *)companionName { return _companionStyle[@"name"] ?: @"小皮"; }
- (void)selectCompanion {
  _companionRole = @"phub.builtin.xiaopi";
  _companionStyle = @{@"name":@"小皮", @"persona":@"活泼、体贴。"};
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                    inDomains:NSUserDomainMask].firstObject;
  NSDictionary *prefs = phub::game::preferences(root,_lexiconFolder.lastPathComponent);
  if (!_companionApp || ![prefs[@"companionRoles"] isKindOfClass:NSDictionary.class]) return;
  NSString *selected = prefs[@"companionRoles"][_companionApp];
  if (!validText(selected)) return;
  for (NSDictionary *role in prefs[@"roles"]) {
    if (![role isKindOfClass:NSDictionary.class] || ![role[@"id"] isEqual:selected] ||
        !validText(role[@"name"]) || ![role[@"persona"] isKindOfClass:NSString.class]) continue;
    _companionRole = selected;
    _companionStyle = phub::game::roleFields(role);
    return;
  }
}
- (void)say:(NSString *)line {
  if (!_listening || !_foreground() || !validText(line)) return;
  if (line.length > 80) line = [line substringWithRange:[line rangeOfComposedCharacterSequencesForRange:NSMakeRange(0,80)]];
  if (!_speaker) _speaker = [AVSpeechSynthesizer new];
  [_speaker stopSpeakingAtBoundary:AVSpeechBoundaryImmediate];
  AVSpeechUtterance *speech = [AVSpeechUtterance speechUtteranceWithString:line];
  speech.voice = [AVSpeechSynthesisVoice voiceWithLanguage:@"zh-CN"];
  [_speaker speakUtterance:speech];
  _feedback.Remember(line.UTF8String);
}
- (NSString *)companionDisclosure {
  if ([self.companionEngine isEqual:@"cloud"]) return @"本局事件和角色设定将发送到 PHub 云端。";
  if ([self.companionEngine isEqual:@"custom"]) return @"本局事件和角色设定将发送到自定义 API。";
  return @"仅使用本机模型。";
}
- (void)receiveCompanion:(NSString *)frame {
  if (!_requestID || frame.length > 4096) return;
  NSData *bytes = [[NSData alloc] initWithBase64EncodedString:frame options:0];
  NSDictionary *row = bytes ? [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil] : nil;
  if (![row isKindOfClass:NSDictionary.class] || ![_requestID isEqual:row[@"id"]]) return;
  _requestID = nil;
  void (^deliver)(NSString *) = _deliverCompanion;
  _deliverCompanion = nil;
  if (validText(row[@"text"])) deliver(row[@"text"]);
  else [self finish:failure(@"inference_failed")];
}
- (NSString *)submitEvent:(NSString *)event context:(NSDictionary *)context {
  if (_closed || !_foreground()) return @"closed";
  [self refreshCompanionAccess];
  if (!_listening) return @"inactive";
  __block NSString *status = @"inactive";
  [self feedback:event context:context reply:^(NSDictionary *result) {
    NSString *code = result[@"error"][@"code"];
    if ([result[@"active"] boolValue]) status = @"accepted";
    else if ([@[@"busy",@"rate_limited"] containsObject:code]) status = code;
  }];
  return status;
}
- (void)feedback:(NSString *)raw context:(NSDictionary *)context reply:(PHGameAnswer)reply {
  if (!_listening) return reply(failure(@"inactive"));
  if (raw.length > 1800 || !validText(raw)) return reply(failure(@"invalid_event"));
  NSDictionary *packet = context ? nil : object(raw,7200);
  NSString *prompt = raw;
  NSInteger ttl = 20000;
  if ([packet[@"protocol"] isEqual:@"game.feedback.v1"]) {
    if (![packet[@"ttlMs"] isKindOfClass:NSNumber.class] ||
        CFGetTypeID((__bridge CFTypeRef)packet[@"ttlMs"]) == CFBooleanGetTypeID() ||
        CFNumberIsFloatType((__bridge CFNumberRef)packet[@"ttlMs"])) return reply(failure(@"invalid_event"));
    ttl = [packet[@"ttlMs"] integerValue];
    prompt = packet[@"prompt"];
  }
  if (!validText(prompt) || ttl < 1000 || ttl > 30000)
    return reply(failure(@"invalid_event"));
  NSString *denied = [self beginTurn:@"companion" ttl:ttl];
  if (denied) return reply(failure(denied));
  NSString *headline = PHGameHeadline(prompt);
  // Acknowledge only admission. Dictionary entries and inference never reach JS.
  _pending = ^(NSDictionary *) {};
  _eventPending = YES;
  NSUInteger generation = ++_generation;
  reply(@{@"ok":@YES,@"active":@YES});
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW,ttl*NSEC_PER_MSEC),dispatch_get_main_queue(),^{
    if (self->_generation == generation) [self finish:failure(@"timeout")];
  });
  NSURL *folder = _lexiconFolder;
#if TARGET_OS_IOS
  NSString *assets = @"Frameworks/App.framework/flutter_assets";
#else
  NSString *assets = @"Frameworks/App.framework/Resources/flutter_assets";
#endif
  NSURL *lex = [[_contents URLByAppendingPathComponent:assets]
      URLByAppendingPathComponent:@"android/app/src/main/assets/companion.lex"];
  auto dictionary = _feedback;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),^{
    std::string answer;
    if (readPrivateFile([folder URLByAppendingPathComponent:@"enabled"]) == std::string(1,1))
      answer = dictionary.Reply(headline.UTF8String,readPrivateFile([folder URLByAppendingPathComponent:@"custom.csv"]),readPrivateFile(lex));
    NSString *line = [NSString stringWithUTF8String:answer.c_str()];
    dispatch_async(dispatch_get_main_queue(),^{
      if (![self current:generation]) return;
      void (^deliver)(NSString *) = ^(NSString *text) {
        if (![self current:generation]) return;
        if ([self completeTurn]) [self say:text];
        [self finish:@{}];
      };
      if (line.length) deliver(line);
      else {
        [self turn:prompt context:context actions:nil persona:self->_companionStyle
             engine:self.companionEngine ?: @"local" limit:80 generation:generation decoded:deliver];
      }
    });
  });
}
// Only a one-off move may reuse the role authorized for this page.
// Advice and separately granted seat actions retain their own identity.
- (NSDictionary *)personaForOperation:(NSString *)operation {
  if (_listening && [operation isEqual:@"act"] && _companionStyle) return _companionStyle;
  return @{@"name":@"小皮", @"persona":@""};
}
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args reply:(PHGameAnswer)reply {
  NSAssert(NSThread.isMainThread, @"game agent queue");
  if (_closed) return reply(failure(@"closed"));
  BOOL play = [method isEqual:@"agentPlay"];
  if ((!play && ![method isEqual:@"agentCompanion"]) || args.count != (play ? 1 : 2))
    return reply(failure(@"invalid_value"));
  NSString *op = play ? @"play" : args.firstObject, *raw = args.lastObject;
  [self refreshCompanionAccess];
  if ([@[@"status",@"restore",@"invalidate",@"suspend",@"stop"] containsObject:op]) {
    if ([op isEqual:@"invalidate"] && _listening) {
      [_speaker stopSpeakingAtBoundary:AVSpeechBoundaryImmediate];
      if (_eventPending) [self finish:failure(@"cancelled")];
    } else if ([op isEqual:@"stop"] || [op isEqual:@"suspend"] || [op isEqual:@"invalidate"]) [self revoke];
    return reply(@{@"ok":@YES, @"active":@(_listening && _foreground())});
  }
  if ([op isEqual:@"releaseSeat"]) {
    if ([_handle isEqual:raw]) [self revoke];
    return reply(@{@"ok":@YES});
  }
  if (!self.companionAllowed) return reply(failure(@"inactive"));
  if (!_foreground()) return reply(failure(@"background"));
  if (_lexiconFolder && [op isEqual:@"start"] && _listening) {
    [self revoke];
    return reply(@{@"ok":@YES,@"active":@NO});
  }
  if (_lexiconFolder && [op isEqual:@"event"]) return [self feedback:raw context:nil reply:reply];
  if (_pending) return reply(failure(@"busy"));
  if (_lexiconFolder && [op isEqual:@"start"]) {
    [self selectCompanion];
    _pending = [reply copy];
    NSUInteger token = ++_generation;
    [self timeout:token];
    _consent(op,^(BOOL allow) {
      if (![self current:token]) return;
      if (!allow) return [self finish:failure(@"consent_required")];
      self->_listening = YES;
      self->_handle = nil;
      [self finish:@{@"ok":@YES,@"active":@YES}];
    });
    return;
  }
  if (_handle && (!_remaining || NSProcessInfo.processInfo.systemUptime >= _expires)) [self revoke];
  BOOL seat = [op isEqual:@"seatAction"], grant = [op isEqual:@"authorizeSeat"];
  if (!seat && _handle) return reply(failure(@"busy"));
  NSString *prompt = raw;
  NSArray *actions = nil;
  if (grant) {
    if (![PHProfile(_companionApp)[@"delegateSeat"] isEqual:raw]) return reply(failure(@"invalid_value"));
  } else if (seat || [op isEqual:@"act"]) {
    NSDictionary *packet = object(raw, seat ? 17000 : 16384);
    if (seat) {
      if (![_handle isEqual:packet[@"handle"]] || packet.count != 2) return reply(failure(@"inactive"));
      packet = packet[@"decision"];
      if (![packet isKindOfClass:NSDictionary.class]) return reply(failure(@"invalid_actions"));
    }
    actions = actionIDs(packet);
    if (!actions) return reply(failure(@"invalid_actions"));
    if (encode(packet).length > 16384) return reply(failure(@"invalid_actions"));
    actions = packet[@"actions"];
    prompt = packet[@"observation"];
  } else if (play) {
    if (!validText(raw) || [raw lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] > 8000)
      return reply(failure(@"invalid_scenario"));
  } else return reply(failure(@"unavailable"));
  if (!runtime(_contents).run || !runtime(_contents).llama) return reply(failure(@"unavailable"));
  _pending = [reply copy];
  NSUInteger generation = ++_generation;
  void (^answer)(BOOL) = ^(BOOL allowed) {
    if (![self current:generation]) return;
    if (!allowed) { [self finish:failure(@"consent_required")]; return; }
    if (grant) {
      self->_handle = NSUUID.UUID.UUIDString;
      self->_expires = NSProcessInfo.processInfo.systemUptime + 180;
      self->_remaining = 5;
      [self finish:@{@"ok":@YES, @"handle":self->_handle, @"limit":@5}];
      return;
    }
    if (self->_ticket) return;
    NSString *denied = [self beginTurn:@"decision" ttl:60000];
    if (denied) return [self finish:failure(denied)];
    if (seat) self->_remaining--;
    [self turn:prompt context:nil actions:actions persona:[self personaForOperation:op] engine:@"local"
         limit:actions ? 64 : 200 generation:generation decoded:^(NSString *result) {
      [self finish:@{@"ok":@YES, (actions ? @"actionId" : @"reply"):result}];
    }];
  };
  [self timeout:generation];
  if (seat) answer(YES); else _consent(op, answer);
}
@end
