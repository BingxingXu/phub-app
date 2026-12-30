#import "PHGameAgent.h"
#import "PHGameHeadline.h"
#import "../apple/PHReviewedApps.h"
#import <AVFoundation/AVFoundation.h>
#include "GameFeedback.h"
#include "../voice/weight_pins.h"
#import "PHGameFiles.h"
#include <sys/stat.h>
#import <TargetConditionals.h>
#if TARGET_OS_IOS
#import "../../ios/Runner/PHRig.h"
#endif
#import <CommonCrypto/CommonDigest.h>
#include <fcntl.h>
#include <signal.h>
#include <unistd.h>

namespace {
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
    if (!validText(key) || key.length > 40 || !validText(label) || label.length > 50 ||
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
#if !TARGET_OS_IOS
NSString *readResult(NSFileHandle *output) {
  NSMutableData *wire = [NSMutableData data];
  for (;;) {
    NSData *piece = output.availableData;
    if (!piece.length) break;
    if (wire.length + piece.length > 256 * 1024) return nil;
    [wire appendData:piece];
  }
  NSString *raw = [[NSString alloc] initWithData:wire encoding:NSUTF8StringEncoding];
  NSMutableString *stream = [NSMutableString string];
  NSString *result = nil;
  for (NSString *line in [raw componentsSeparatedByString:@"\n"]) {
    if (!line.length) continue;
    NSDictionary *event = object(line, 65536);
    if (result || ![event[@"text"] isKindOfClass:NSString.class]) return nil;
    if ([event[@"op"] isEqual:@"delta"]) [stream appendString:event[@"text"]];
    else if ([event[@"op"] isEqual:@"done"]) result = event[@"text"];
    else return nil;
  }
  return [result isEqual:stream] && validText(result) && result.length <= 4096 ? result : nil;
}
#endif
}

@implementation PHGameAgent {
  NSURL *_contents;
  BOOL (^_foreground)(void);
  PHGameConsent _consent;
  PHGameAnswer _pending;
#if TARGET_OS_IOS
  NSProgress *_inference;
#else
  NSTask *_task;
#endif
  NSString *_handle;
  NSURL *_lexiconFolder;
  NSString *_companionApp, *_companionRole, *_requestID;
  void (^_deliverCompanion)(NSString *);
  NSString *_companionName, *_companionStyle;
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
    _foreground = [foreground copy];
    _consent = [consent copy];
  }
  return self;
}
- (void)finish:(NSDictionary *)result {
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
#if TARGET_OS_IOS
  [_inference cancel];
  _inference = nil;
#else
  if (_task.running) [_task terminate];
  _task = nil;
#endif
  if (reply) reply(result);
}
- (void)revoke {
  _listening = NO;
  _companionStyle = nil;
  _companionName = nil;
  [_speaker stopSpeakingAtBoundary:AVSpeechBoundaryImmediate];
  _feedback.Reset();
  _handle = nil;
  _remaining = 0;
  [self finish:failure(@"cancelled")];
}
- (void)setCompanionEngine:(NSString *)engine {
  if (_companionApp && ![_companionEngine isEqual:engine] && (_listening || _pending)) [self revoke];
  _companionEngine = [engine copy];
}
- (void)setWeightID:(NSString *)weightID {
  if (_companionApp && ![_weightID isEqual:weightID] && (_listening || _pending)) [self revoke];
  _weightID = [weightID copy];
}
- (void)close { _closed = YES; [self revoke]; }
- (BOOL)current:(NSUInteger)generation {
  if (_closed || generation != _generation || !_pending) return NO;
  if (!_foreground() || (_handle && NSProcessInfo.processInfo.systemUptime >= _expires)) {
    [self revoke]; return NO;
  }
  return YES;
}
- (void)infer:(NSString *)prompt actions:(NSArray *)actions persona:(NSString *)role
   generation:(NSUInteger)generation decoded:(void (^)(NSString *))decoded {
  NSString *background = self.searchBackground;
  if (background.length && background.length <= 320 && prompt.length + background.length < 2000)
    prompt = [NSString stringWithFormat:@"%@\n%@", background, prompt];
#if TARGET_OS_IOS
  if (!PHHasVision()) return [self finish:failure(@"model_missing")];
  NSURL *bundled = _contents;
  NSProgress *token = [NSProgress progressWithTotalUnitCount:1];
  _inference = token;
#else
  NSURL *helper = [_contents URLByAppendingPathComponent:@"Helpers/PHubRig"];
  NSURL *bundled = [_contents URLByAppendingPathComponent:@"Resources"];
#endif
  NSURL *support = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                      inDomains:NSUserDomainMask].firstObject;
  NSURL *installed = [support URLByAppendingPathComponent:@"PHub/Models"];
  NSString *key = self.weightID ?: @"qwen";
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    NSURL *model = gameModel(key, installed, bundled);
#if TARGET_OS_IOS
    if (token.cancelled) return;
    NSString *result = model ? PHRunGame(model.path, role, prompt, actions, ^BOOL { return token.cancelled; }) : nil;
    dispatch_async(dispatch_get_main_queue(), ^{
      if (![self current:generation] || token.cancelled) return;
      self->_inference = nil;
      if (!model) return [self finish:failure(@"model_missing")];
      if (!validText(result) || result.length > 4096 || (actions && ![actions containsObject:result]))
        return [self finish:failure(@"invalid_reply")];
      decoded(result);
    });
#else
    dispatch_async(dispatch_get_main_queue(), ^{
      if (![self current:generation]) return;
      if (!model) { [self finish:failure(@"model_missing")]; return; }
      NSMutableDictionary *request = [@{@"file":model.path, @"prompt":prompt,
        @"persona":role, @"context":@[]} mutableCopy];
      if (actions) request[@"actions"] = actions;
      NSMutableData *input = [[NSJSONSerialization dataWithJSONObject:request options:0 error:nil] mutableCopy];
      [input appendBytes:"\n" length:1];
      NSTask *task = [NSTask new];
      task.executableURL = helper;
      task.environment = @{};
      NSPipe *send = [NSPipe pipe], *receive = [NSPipe pipe];
      fcntl(send.fileHandleForWriting.fileDescriptor, F_SETNOSIGPIPE, 1);
      task.standardInput = send;
      task.standardOutput = receive;
      task.standardError = NSFileHandle.fileHandleWithNullDevice;
      if (![task launchAndReturnError:nil]) { [self finish:failure(@"unavailable")]; return; }
      self->_task = task;
      dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSString *result = nil;
        @try {
          [send.fileHandleForWriting writeData:input];
          [send.fileHandleForWriting closeFile];
          result = readResult(receive.fileHandleForReading);
        } @catch (NSException *e) { result = nil; }
        if (!result && task.running) [task terminate];
        [task waitUntilExit];
        dispatch_async(dispatch_get_main_queue(), ^{
          if (![self current:generation]) return;
          if (task.terminationStatus || !result || (actions && ![actions containsObject:result])) {
            [self finish:failure(@"invalid_reply")]; return;
          }
          self->_task = nil;
          decoded(result);
        });
      });
    });
#endif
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
       persona:(NSString *)persona generation:(NSUInteger)generation {
  // A single action may expose multiple lines. For larger sets select a
  // group, then refine within that group, never dropping a legal candidate.
  const NSUInteger width = (options.count + 11) / 12;
  NSMutableArray *numbers = [NSMutableArray array];
  NSMutableArray *choices = [NSMutableArray array];
  for (NSUInteger i = 0; i < options.count; i += width) {
    NSString *number = @(numbers.count + 1).stringValue;
    [numbers addObject:number];
    [choices addObject:@{@"index":number, @"options":[options subarrayWithRange:
        NSMakeRange(i, MIN(width, options.count - i))]}];
  }
  NSMutableDictionary *request = [frame mutableCopy];
  request[@"choices"] = choices;
  NSString *role = [persona stringByAppendingString:
      @"\n只扮演当前席位。根据自己的观察和目标选择最合适的候选组，只输出该组的 index 数字。"];
  [self infer:json(request) actions:numbers persona:role generation:generation decoded:^(NSString *result) {
    NSUInteger index = [numbers indexOfObject:result];
    if (index == NSNotFound) { [self finish:failure(@"invalid_action")]; return; }
    NSArray *group = choices[index][@"options"];
    if (group.count > 1) {
      [self choose:group frame:frame input:input persona:persona generation:generation];
      return;
    }
    NSMutableDictionary *choice = [group.firstObject mutableCopy];
    [choice removeObjectForKey:@"label"];
    void (^commit)(void) = ^{
      if (!legalChoice(input, choice)) { [self finish:failure(@"invalid_action")]; return; }
      [self finish:@{@"ok":@YES, @"choice":[choice copy]}];
    };
    if (![input[@"expression"] isEqual:@"free"]) { commit(); return; }
    NSMutableDictionary *speech = [frame mutableCopy];
    speech[@"action"] = group.firstObject;
    [self infer:json(speech) actions:nil persona:[persona stringByAppendingString:
        @"\n为当前席位的已选动作说一句简短的台词。不要透露私密信息。只输出台词，最多200个字符。"]
        generation:generation decoded:^(NSString *line) {
      choice[@"reply"] = [line stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
      commit();
    }];
  }];
}

- (void)decideSeat:(NSString *)seatId input:(NSDictionary *)seatInput
           persona:(NSString *)persona reply:(PHGameAnswer)reply {
  NSAssert(NSThread.isMainThread, @"game agent queue");
  if (_closed) return reply(failure(@"closed"));
  if (!_foreground()) return reply(failure(@"background"));
  if (_pending || _handle) return reply(failure(@"busy"));
  if (!boundedText(seatId, 2000) || !boundedText(persona, 2000) ||
      ![PHGameAgent validSeatInput:seatInput]) return reply(failure(@"invalid_value"));
  // Snapshot before leaving the caller. Do not retain mutable game objects
  // or any other seat's history, private facts, grants or previous results.
  NSDictionary *input = [NSJSONSerialization JSONObjectWithData:encode(seatInput) options:0 error:nil];
  NSArray *options = candidates(input[@"actions"]);
  if (!options.count) return reply(failure(@"inference_failed"));
  NSMutableDictionary *frame = [@{@"seatId":[seatId copy], @"observation":input[@"observation"]} mutableCopy];
  if (input[@"scene"]) frame[@"scene"] = input[@"scene"];
  _pending = [reply copy];
  NSUInteger generation = ++_generation;
  [self timeout:generation];
  [self choose:options frame:frame input:input persona:[persona copy] generation:generation];
}

- (void)configureCompanion:(NSString *)owner appID:(NSString *)appID {
  if (![PHProfile(appID)[@"companion"] boolValue]) return;
  _companionApp = [appID copy];
  if (owner.length != 64 || [owner rangeOfString:@"[^a-f0-9]" options:NSRegularExpressionSearch].location != NSNotFound) return;
  NSURL *root = [NSFileManager.defaultManager URLsForDirectory:NSApplicationSupportDirectory
                                                    inDomains:NSUserDomainMask].firstObject;
  _lexiconFolder = [root URLByAppendingPathComponent:[@"PHub/Lexicons/" stringByAppendingString:owner]];
}
- (NSString *)companionName { return _companionName ?: @"小皮"; }
- (void)selectCompanion {
  _companionRole = @"phub.builtin.xiaopi";
  _companionName = @"小皮";
  _companionStyle = @"你是小皮，活泼、体贴。";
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
    _companionName = [[role[@"name"] componentsSeparatedByCharactersInSet:NSCharacterSet.controlCharacterSet]
                      componentsJoinedByString:@" "];
    NSString *style = role[@"persona"];
    if (style.length>480) style = [style substringWithRange:
        [style rangeOfComposedCharacterSequencesForRange:NSMakeRange(0,480)]];
    _companionStyle = [NSString stringWithFormat:@"你是%@。%@",_companionName,style];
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
- (void)feedback:(NSString *)raw reply:(PHGameAnswer)reply {
  if (!_listening) return reply(failure(@"inactive"));
  if (raw.length > 1800 || !validText(raw)) return reply(failure(@"invalid_event"));
  NSDictionary *packet = object(raw,7200);
  NSString *prompt = raw;
  NSInteger ttl = 20000;
  if ([packet[@"protocol"] isEqual:@"game.feedback.v1"]) {
    if (![packet[@"ttlMs"] isKindOfClass:NSNumber.class]) return reply(failure(@"invalid_event"));
    ttl = [packet[@"ttlMs"] integerValue];
    prompt = packet[@"prompt"];
  }
  if (!validText(prompt) || ttl < 1000 || ttl > 30000)
    return reply(failure(@"invalid_event"));
  NSString *headline = PHGameHeadline(prompt);
  // Acknowledge only admission. Dictionary entries and inference never reach JS.
  _pending = ^(NSDictionary *) {};
  _eventPending = YES;
  NSUInteger generation = ++_generation;
  NSTimeInterval deadline = NSProcessInfo.processInfo.systemUptime + ttl/1000.0;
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
        if (NSProcessInfo.processInfo.systemUptime < deadline) [self say:text];
        [self finish:@{}];
      };
      if (line.length) deliver(line);
      else {
        NSString *persona = [self->_companionStyle stringByAppendingString:@"。只回一句简短的中文陪伴，不报数据，不指挥。"];
        if (!self.companionEngine || [self.companionEngine isEqual:@"local"]) {
          return [self infer:prompt actions:nil persona:persona generation:generation decoded:deliver];
        }
        if (!self.sendCompanion) return [self finish:failure(@"unavailable")];
        NSString *background = self.searchBackground ?: @"";
        NSString *event = background.length && background.length <= 320 && background.length + prompt.length < 2000
          ? [NSString stringWithFormat:@"%@\n%@",background,prompt] : prompt;
        self->_requestID = NSUUID.UUID.UUIDString;
        self->_deliverCompanion = [deliver copy];
        NSDictionary *packet = @{@"id":self->_requestID, @"engine":self.companionEngine, @"role":self->_companionRole,
                                 @"persona":persona, @"prompt":event};
        NSData *data = [NSJSONSerialization dataWithJSONObject:packet options:0 error:nil];
        self.sendCompanion([data base64EncodedStringWithOptions:0]);
      }
    });
  });
}
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args reply:(PHGameAnswer)reply {
  NSAssert(NSThread.isMainThread, @"game agent queue");
  if (_closed) return reply(failure(@"closed"));
  BOOL play = [method isEqual:@"agentPlay"];
  if ((!play && ![method isEqual:@"agentCompanion"]) || args.count != (play ? 1 : 2))
    return reply(failure(@"invalid_value"));
  NSString *op = play ? @"play" : args.firstObject, *raw = args.lastObject;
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
  if (!_foreground()) return reply(failure(@"background"));
  if (_lexiconFolder && [op isEqual:@"start"] && _listening) {
    [self revoke];
    return reply(@{@"ok":@YES,@"active":@NO});
  }
  if (_pending) return reply(failure(@"busy"));
  if (_lexiconFolder && [op isEqual:@"event"]) return [self feedback:raw reply:reply];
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
    NSData *encoded = [NSJSONSerialization dataWithJSONObject:packet options:0 error:nil];
    if (encoded.length > 16384) return reply(failure(@"invalid_actions"));
    prompt = [[NSString alloc] initWithData:encoded encoding:NSUTF8StringEncoding];
  } else if (play) {
    if (!validText(raw) || [raw lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] > 8000)
      return reply(failure(@"invalid_scenario"));
  } else return reply(failure(@"unavailable"));
#if TARGET_OS_IOS
  if (!PHHasVision()) return reply(failure(@"unavailable"));
#else
  if (![NSFileManager.defaultManager isExecutableFileAtPath:[_contents URLByAppendingPathComponent:@"Helpers/PHubRig"].path])
    return reply(failure(@"unavailable"));
#endif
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
    if (seat) self->_remaining--;
    NSString *role = actions ? @"你是小皮。根据棋局和候选操作只回复一个可用的操作 id。"
                             : @"你是小皮。根据当前游戏提供的信息，给出一句简短的中文建议。";
    [self infer:prompt actions:actions persona:role generation:generation decoded:^(NSString *result) {
      [self finish:@{@"ok":@YES, (actions ? @"actionId" : @"reply"):result}];
    }];
  };
  [self timeout:generation];
  if (seat) answer(YES); else _consent(op, answer);
}
@end
