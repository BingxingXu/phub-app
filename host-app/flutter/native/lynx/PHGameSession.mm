#import "../apple/PHReviewedApps.h"
#import "PHGameSession.h"
#import "PHGameFiles.h"
#import <CommonCrypto/CommonDigest.h>
#include <cmath>
#include <dirent.h>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
constexpr NSUInteger MaxArchive = 1024 * 1024;
NSString *uuid() { return NSUUID.UUID.UUIDString; }
long long now() { return (long long)(NSDate.date.timeIntervalSince1970 * 1000); }
BOOL object(id x) { return [x isKindOfClass:NSDictionary.class]; }
BOOL array(id x) { return [x isKindOfClass:NSArray.class]; }
BOOL text(id x) {
  return [x isKindOfClass:NSString.class] &&
    [x stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length;
}
BOOL integer(id x, long long min = 0, long long max = INT_MAX) {
  if (![x isKindOfClass:NSNumber.class] || CFGetTypeID((__bridge CFTypeRef)x) == CFBooleanGetTypeID()) return NO;
  double d = [x doubleValue];
  return d >= min && d <= max && std::floor(d) == d;
}
BOOL unique(id a) {
  if (!array(a) || ![a count]) return NO;
  for (id v in a) if (!text(v)) return NO;
  return [NSSet setWithArray:a].count == [a count];
}
NSData *encode(id o) {
  return [NSJSONSerialization dataWithJSONObject:o
      options:NSJSONWritingSortedKeys|NSJSONWritingWithoutEscapingSlashes error:nil];
}
NSMutableDictionary *decode(NSData *data) {
  if (!data.length || data.length > MaxArchive) return nil;
  id o = [NSJSONSerialization JSONObjectWithData:data options:NSJSONReadingMutableContainers error:nil];
  return object(o) ? o : nil;
}
NSString *digest(id obj) {
  NSData *data = encode(obj);
  if (!data.length) return nil;
  uint8_t bytes[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes,(CC_LONG)data.length,bytes);
  NSMutableString *hex = [NSMutableString string];
  for (uint8_t b : bytes) [hex appendFormat:@"%02x",b];
  return hex;
}
NSDictionary *failure(NSString *code) {
  return @{@"ok":@NO,@"error":@{@"code":code,@"message":@"本次对局操作未完成"}};
}
NSDictionary *seats(NSDictionary *spec) {
  if (!object(spec) || spec.count != 6 || !integer(spec[@"protocolVersion"],1,1) ||
      !text(spec[@"rulesVersion"]) || !integer(spec[@"seed"],-9007199254740991LL,9007199254740991LL) ||
      !array(spec[@"seats"]) || !unique(spec[@"expressions"])) return nil;
  NSDictionary *budget = spec[@"budget"];
  if (!object(budget) || budget.count != 2 || !integer(budget[@"ttlMs"],1) ||
      !integer(budget[@"maxRequests"],1)) return nil;
  for (id e in spec[@"expressions"]) if (![@[@"action",@"free",@"lines"] containsObject:e]) return nil;
  NSMutableDictionary *map = [NSMutableDictionary dictionary];
  int humans = 0, agents = 0;
  for (NSDictionary *s in spec[@"seats"]) {
    if (!object(s) || s.count != 2 || !text(s[@"seatId"]) || map[s[@"seatId"]]) return nil;
    if ([s[@"controller"] isEqual:@"human"]) ++humans;
    else if ([s[@"controller"] isEqual:@"agent"]) ++agents;
    else return nil;
    map[s[@"seatId"]] = s[@"controller"];
  }
  return humans <= 1 && agents >= 1 && agents <= 4 ? map : nil;
}
BOOL inputValid(NSDictionary *input, NSArray *expressions) {
  if (!object(input) || input.count != (input[@"expression"] ? 3u : 2u) || !input[@"observation"] ||
      ![expressions containsObject:input[@"expression"] ?: @"action"]) return NO;
  NSArray *actions = input[@"actions"];
  if (!array(actions) || !actions.count || actions.count > 12) return NO;
  BOOL lines = [input[@"expression"] isEqual:@"lines"];
  NSMutableSet *ids = [NSMutableSet set];
  for (NSDictionary *a in actions) {
    if (!object(a) || !text(a[@"id"]) || !text(a[@"label"]) || [ids containsObject:a[@"id"]] ||
        (lines ? a.count != 3 || !unique(a[@"lineIds"]) : a.count != 2)) return NO;
    [ids addObject:a[@"id"]];
  }
  NSUInteger size = encode(@{@"observation":input[@"observation"],@"actions":actions}).length;
  return size && size <= 16384;
}
BOOL choiceShape(NSDictionary *c) {
  if (!object(c) || !text(c[@"actionId"])) return NO;
  if (c.count == 1) return YES;
  if (c.count != 2) return NO;
  if (text(c[@"lineId"])) return YES;
  return text(c[@"reply"]) && [c[@"reply"] lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] <= 800;
}
BOOL choiceValid(NSDictionary *input, NSDictionary *c) {
  if (!choiceShape(c)) return NO;
  for (NSDictionary *a in input[@"actions"]) {
    if (![a[@"id"] isEqual:c[@"actionId"]]) continue;
    if ([input[@"expression"] isEqual:@"lines"]) return c[@"lineId"] && [a[@"lineIds"] containsObject:c[@"lineId"]];
    if ([input[@"expression"] isEqual:@"free"]) return c[@"reply"] != nil;
    return c.count == 1;
  }
  return NO;
}
NSDictionary *progress(NSDictionary *p) {
  return @{@"received":@([p[@"choices"] count]),@"total":@([p[@"actors"] count])};
}
NSDictionary *view(NSDictionary *s) {
  NSMutableDictionary *out = [@{@"handle":s[@"handle"],@"spec":s[@"spec"],@"records":s[@"records"],
      @"revision":@([s[@"records"] count])} mutableCopy];
  NSDictionary *p = s[@"pending"];
  if (p) {
    out[@"pending"] = progress(p);
    NSString *only = [p[@"actors"] firstObject];
    if ([p[@"actors"] count] == 1 && [seats(s[@"spec"])[only] isEqual:@"human"] && p[@"choices"][only])
      out[@"sealedHumanChoice"] = p[@"choices"][only];
  }
  return @{@"ok":@YES,@"session":out};
}
// Never run a dialog or inference while holding a file lock. Saves compare
// the last observed image under the lock, so a resumed window wins over a
// late callback without exposing any other seat's pending choices.
using phub::game::File;
using phub::game::folder;
using phub::game::readFile;
int directory(NSURL *root, NSString *owner, NSString *app, BOOL create = YES) {
  if (create && ![NSFileManager.defaultManager createDirectoryAtURL:root withIntermediateDirectories:YES
                                                attributes:nil error:nil]) return -1;
  File base(open(root.fileSystemRepresentation,O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_DIRECTORY));
  File top(folder(base.fd,"PHub-Game-v1",create));
  File account(folder(top.fd,owner.UTF8String,create));
  return folder(account.fd,app.UTF8String,create);
}
// Read the same atomic account image the editor commits. Never copy role
// settings into the page, pending choices, state view or public event log.
NSDictionary *seatRoles(NSURL *root, NSString *owner, NSString *app, NSDictionary *controllers) {
  NSDictionary *prefs = phub::game::preferences(root,owner);
  NSMutableDictionary *out = [NSMutableDictionary dictionary];
  for (NSDictionary *role in prefs[@"roles"]) {
    if (!object(role)) continue;
    if (!object(role[@"seatBindings"]) || !object(role[@"seatBindings"][app])) continue;
    NSDictionary *binding = role[@"seatBindings"][app];
    NSString *seat = binding[@"seat"], *version = binding[@"version"];
    if (!text(seat) || ![controllers[seat] isEqual:@"agent"] ||
        !text(version) || ![[NSUUID alloc] initWithUUIDString:version] || !text(role[@"name"]) ||
        ![role[@"persona"] isKindOfClass:NSString.class]) continue;
    out[seat] = @{@"version":version,@"name":role[@"name"],@"persona":role[@"persona"]};
  }
  return out;
}
NSString *latest(int dir, NSString *release, NSString *previous) {
  int copy = dup(dir);
  if (copy < 0) return nil;
  DIR *stream = fdopendir(copy);
  if (!stream) { close(copy); return nil; }
  NSString *name = @"";
  timespec last = {};
  BOOL compatible = NO;
  while (dirent *entry = readdir(stream)) {
    NSString *s = [NSString stringWithUTF8String:entry->d_name];
    if (![s.pathExtension isEqual:@"active"] ||
        ![[NSUUID alloc] initWithUUIDString:s.stringByDeletingPathExtension]) continue;
    struct stat st;
    if (fstatat(dir,entry->d_name,&st,AT_SYMLINK_NOFOLLOW) || !S_ISREG(st.st_mode)) {
      name = nil; break;
    }
    timespec t = st.st_mtimespec;
    // Prefer the newest compatible image on implicit resume. Keep one
    // incompatible candidate so version_mismatch remains distinct from closed.
    BOOL newer = !name.length || t.tv_sec > last.tv_sec ||
        (t.tv_sec == last.tv_sec && t.tv_nsec > last.tv_nsec);
    if (compatible && !newer) continue;
    @autoreleasepool {
      id saved = decode(readFile(dir,s))[@"release"];
      BOOL accepts = [saved isEqual:release] || [saved isEqual:previous];
      if (accepts == compatible ? !newer : !accepts) continue;
      compatible = accepts;
      name = s; last = t;
    }
  }
  closedir(stream);
  return name;
}
BOOL writeFile(int dir, NSString *name, NSData *data) {
  if (!data.length || data.length > MaxArchive) return NO;
  const char *tmp = "pending.tmp";
  if (unlinkat(dir,tmp,0) && errno != ENOENT) return NO;
  File f(openat(dir,tmp,O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600));
  if (f.fd < 0) return NO;
  for (NSUInteger pos=0; pos<data.length;) {
    ssize_t n = write(f.fd,(const char *)data.bytes+pos,data.length-pos);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) { unlinkat(dir,tmp,0); return NO; }
    pos += n;
  }
  if (fsync(f.fd) || renameat(dir,tmp,dir,name.UTF8String)) {
    unlinkat(dir,tmp,0); return NO;
  }
  return YES;
}
} // namespace

namespace {
BOOL validSave(NSDictionary *s) {
  NSDictionary *map = seats(s[@"spec"]);
  if (!map || !text(s[@"release"]) || !text(s[@"handle"]) || !array(s[@"records"]) ||
      !integer(s[@"limit"],1) || !integer(s[@"used"],0,[s[@"limit"] longLongValue]) ||
      !integer(s[@"until"],1,9007199254740991LL)) return NO;
  NSMutableSet *turns = [NSMutableSet set];
  for (NSDictionary *r in s[@"records"]) {
    if (!object(r) || r.count != 5 || !text(r[@"turnId"]) || [turns containsObject:r[@"turnId"]] ||
        !text(r[@"proposalId"]) || !integer(r[@"revision"],1) ||
        [r[@"revision"] unsignedIntegerValue] != turns.count + 1 || !array(r[@"publicEvents"]) ||
        !object(r[@"choices"]) || ![r[@"choices"] count]) return NO;
    for (NSString *a in r[@"choices"]) if (!map[a] || !choiceShape(r[@"choices"][a])) return NO;
    [turns addObject:r[@"turnId"]];
  }
  NSDictionary *p = s[@"pending"];
  if (!p) return YES;
  if (!object(p) || !text(p[@"turnId"]) || [turns containsObject:p[@"turnId"]] ||
      !text(p[@"digest"]) || !unique(p[@"actors"]) || !object(p[@"choices"]) || !array(p[@"corrected"])) return NO;
  for (NSString *a in p[@"actors"]) if (!map[a]) return NO;
  for (NSString *a in p[@"choices"])
    if (![p[@"actors"] containsObject:a] || !choiceShape(p[@"choices"][a])) return NO;
  return [p[@"actors"] count] == [p[@"choices"] count] ? text(p[@"proposalId"]) : !p[@"proposalId"];
}
NSDictionary *receipt(NSUInteger revision, NSArray *events) {
  return @{@"ok":@YES,@"receipt":@{@"revision":@(revision),@"publicEvents":events}};
}
}

@implementation PHGameSession {
  NSURL *_root;
  NSString *_owner, *_appID, *_releaseID, *_name, *_handle, *_finished, *_paused;
  NSData *_saved;
  NSString *_selection;
  NSDictionary *_turn;
  BOOL (^_foreground)(void);
  PHSessionConsent _consent;
  PHSessionChoose _choose;
  void (^_progress)(NSDictionary *);
  PHSessionReply _pending;
  NSUInteger _generation;
  BOOL _closed;
  NSString *_seatStyle;
}
- (NSString *)seatStyle { return _seatStyle; }
+ (NSString *)personaForSeat:(NSString *)seat input:(NSDictionary *)input {
  NSDictionary *obs = input[@"observation"];
  NSDictionary *person = object(obs) ? obs[@"seat"] : nil;
  if (!object(person) || ![person[@"id"] isEqual:seat]) return nil;
  for (NSString *key in @[@"name",@"role"]) {
    NSString *value = person[key];
    if (!text(value) || value.length > 64 ||
        [value rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound) return nil;
  }
  return [NSString stringWithFormat:@"%@，%@",person[@"name"],person[@"role"]];
}
+ (NSArray<NSString *> *)actionLabels:(NSDictionary *)input {
  NSArray *actions = input[@"actions"];
  if (![input[@"expression"] isEqual:@"action"] || !array(actions) || !actions.count || actions.count > 12) return nil;
  NSMutableArray *labels = [NSMutableArray array];
  for (NSDictionary *action in actions) {
    if (!object(action) || action[@"lineIds"] || !text(action[@"id"])) return nil;
    NSString *label = action[@"label"];
    if (!text(label) || label.length > 80 || [labels containsObject:label] || [label isEqual:@"取消"] ||
        [label rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound) return nil;
    [labels addObject:label];
  }
  return labels;
}
+ (NSString *)consentMessage:(NSDictionary *)summary {
  NSDictionary *spec = summary[@"spec"];
  BOOL play = NO;
  for (NSDictionary *seat in spec[@"seats"]) {
    if ([seat[@"controller"] isEqual:@"human"]) play = YES;
  }
  NSInteger limit = [summary[@"limit"] integerValue] ?: [spec[@"budget"][@"maxRequests"] integerValue];
  NSInteger used = [summary[@"used"] integerValue];
  NSInteger extra = [summary[@"extraRequests"] integerValue];
  NSInteger minutes = [spec[@"budget"][@"ttlMs"] integerValue] / 60000;
  NSString *state = [summary[@"expired"] boolValue] ? @"授权已过期，将重新计时。" : @"";
  NSString *more = extra ? [NSString stringWithFormat:@"本次另授权 %ld 次请求。", (long)extra] : @"";
  NSMutableString *cast = [NSMutableString string];
  NSDictionary *names = summary[@"roleNames"];
  for (NSDictionary *seat in spec[@"seats"]) {
    NSString *key = seat[@"seatId"];
    if (names[key]) {
      NSString *name = [[names[key] componentsSeparatedByCharactersInSet:
          NSCharacterSet.controlCharacterSet] componentsJoinedByString:@" "];
      [cast appendFormat:@"\n%@ 席使用角色设定：%@",key,name];
    }
  }
  return [NSString stringWithFormat:
      @"%@%@\n仅使用本机模型，按当前账号保存对局。授权期限 %ld 分钟，已用 %ld / %ld 次请求。%@%@切到其他应用会停止推理。",
      play ? @"你独立确认自己的操作，模型负责其他席位。" :
             @"模型负责所有席位，你可以旁观。", cast, (long)minutes, (long)used, (long)limit, state, more];
}
- (instancetype)initWithRoot:(NSURL *)root appID:(NSString *)appID owner:(NSString *)owner
                     release:(NSString *)releaseID foreground:(BOOL (^)(void))foreground
                     consent:(PHSessionConsent)consent choose:(PHSessionChoose)choose
                    progress:(void (^)(NSDictionary *))onProgress {
  if ((self = [super init])) {
    if ([root isKindOfClass:NSURL.class] && root.isFileURL && text(appID) && appID.length <= 100 &&
        [appID rangeOfString:@"[^a-z0-9_-]" options:NSRegularExpressionSearch].location == NSNotFound &&
        text(owner) && owner.length == 64 && text(releaseID) &&
        [owner rangeOfString:@"[^a-f0-9]" options:NSRegularExpressionSearch].location == NSNotFound &&
        foreground && consent && choose) {
      _root = root.copy; _owner = owner.copy; _appID = appID.copy; _releaseID = releaseID.copy;
      _foreground = [foreground copy]; _consent = [consent copy]; _choose = [choose copy]; _progress = [onProgress copy];
    }
  }
  return self;
}
- (void)complete:(NSDictionary *)result {
  PHSessionReply callback = _pending;
  _seatStyle = nil;
  _turn = nil;
  _pending = nil;
  ++_generation;
  if (callback) callback(result);
}
- (BOOL)validHandle:(NSString *)handle revision:(NSNumber *)revision {
  if (_closed || !text(handle) || ![_handle isEqual:handle] || !_foreground() || !_saved || !_name) return NO;
  NSDictionary *state = decode(_saved);
  if ([state[@"until"] longLongValue] <= now() ||
      (revision && (!integer(revision) || revision.unsignedIntegerValue != [state[@"records"] count]))) return NO;
  File dir(directory(_root,_owner,_appID,NO));
  return dir.fd >= 0 && [_saved isEqualToData:readFile(dir.fd,_name)];
}
- (void)revoke {
  if (_handle) _paused = _handle;
  _handle = nil; _finished = nil; _saved = nil;
  [self complete:failure(@"cancelled")];
}
- (void)close {
  _closed = YES;
  [self revoke];
  _foreground = nil; _consent = nil; _choose = nil; _progress = nil;
}
- (BOOL)current:(NSUInteger)generation {
  if (_closed || !_pending || generation != _generation) return NO;
  ++_generation; // A duplicated completion must never consume another budget unit.
  if (!_foreground()) { [self revoke]; return NO; }
  return YES;
}

// Compare and replace in one transaction, including reservations before dispatch.
// A saved game holds only fingerprints of private observations, never the inputs.
- (NSString *)save:(NSDictionary *)state name:(NSString *)name expected:(NSData *)before {
  NSData *next = state ? encode(state) : nil;
  File dir(directory(_root,_owner,_appID));
  if (dir.fd < 0 || flock(dir.fd,LOCK_EX|LOCK_NB)) return @"storage_error";
  if (before) {
    if (![before isEqualToData:readFile(dir.fd,name)]) return @"closed";
  } else {
    struct stat st;
    if (!fstatat(dir.fd,name.UTF8String,&st,AT_SYMLINK_NOFOLLOW) || errno != ENOENT) return @"storage_error";
  }
  if (!state) {
    if (unlinkat(dir.fd,name.UTF8String,0)) return @"storage_error";
    _name = nil; _saved = nil;
    return nil;
  }
  // The release owner has explicitly approved this data format for import.
  // Keep a read-only recovery image outside the active/replay namespaces.
  if (before && state[@"release"] && ![decode(before)[@"release"] isEqual:state[@"release"]]) {
    NSString *backup = [name stringByAppendingPathExtension:@"previous"];
    struct stat info;
    if (fstatat(dir.fd,backup.UTF8String,&info,AT_SYMLINK_NOFOLLOW) == 0) {
      if (![readFile(dir.fd,backup) isEqual:before]) return @"storage_error";
    } else if (errno != ENOENT || !writeFile(dir.fd,backup,before)) return @"storage_error";
  }
  if (!writeFile(dir.fd,name,next)) return @"storage_error";
  if (state[@"seal"]) {
    NSString *replay = [name.stringByDeletingPathExtension stringByAppendingPathExtension:@"replay"];
    // The image is already sealed, even if interrupted before reclassifying.
    renameat(dir.fd,name.UTF8String,dir.fd,replay.UTF8String);
    _name = nil;
  } else _name = name;
  _saved = next;
  return nil;
}
- (BOOL)persist:(NSDictionary *)state {
  NSString *error = [self save:state name:_name expected:_saved];
  if (error) [self complete:failure(error)];
  return !error;
}
- (BOOL)selectResume:(NSString *)selection {
  if (!_root || _closed || _pending || _name || _selection || _handle ||
      !PHProfile(_appID)[@"table"] || selection.length != 101) return NO;
  NSString *key = [selection substringToIndex:36];
  if (![[[NSUUID alloc] initWithUUIDString:key].UUIDString isEqual:key] ||
      [selection rangeOfString:@"^[A-F0-9-]{36} [a-f0-9]{64}$" options:NSRegularExpressionSearch].location == NSNotFound)
    return NO;
  _selection = [selection copy];
  return YES;
}

- (void)open:(NSString *)op spec:(NSDictionary *)input {
  BOOL create = [op isEqual:@"createSession"];
  NSMutableDictionary *state;
  NSString *name;
  NSData *before = nil;
  if (create) {
    if (_handle) return [self complete:failure(@"busy")];
    _selection = nil;
    if (!seats(input)) return [self complete:failure(@"invalid_value")];
    name = [uuid() stringByAppendingPathExtension:@"active"];
    state = [@{@"release":_releaseID,@"spec":input,@"records":@[],@"limit":input[@"budget"][@"maxRequests"],
               @"used":@0} mutableCopy];
  } else {
    if (input.count != 1) return [self complete:failure(@"invalid_value")];
    {
      File dir(directory(_root,_owner,_appID));
      if (dir.fd < 0 || flock(dir.fd,LOCK_EX|LOCK_NB)) return [self complete:failure(@"storage_error")];
      NSDictionary *policy = PHProfile(_appID);
      NSString *previous = [_releaseID isEqual:policy[@"bundle"]] ? policy[@"compatibleSave"] : nil;
      name = _selection ? [[_selection substringToIndex:36] stringByAppendingPathExtension:@"active"]
                        : (_name ?: latest(dir.fd,_releaseID,previous));
      if (name.length) before = readFile(dir.fd,name);
    }
    if (name && !name.length) return [self complete:failure(@"closed")];
    if (_selection) {
      if (!before.length) return [self complete:failure(@"closed")];
      NSMutableData *image = [[[_owner stringByAppendingString:name] dataUsingEncoding:NSUTF8StringEncoding] mutableCopy];
      [image appendData:before];
      uint8_t bytes[CC_SHA256_DIGEST_LENGTH];
      CC_SHA256(image.bytes, (CC_LONG)image.length, bytes);
      NSMutableString *version = [NSMutableString string];
      for (uint8_t b : bytes) [version appendFormat:@"%02x", b];
      if (![version isEqual:[_selection substringFromIndex:37]]) return [self complete:failure(@"stale_turn")];
    }
    state = decode(before);
    if (state[@"seal"]) return [self complete:failure(@"closed")];
    if (!validSave(state)) return [self complete:failure(@"storage_error")];
    if (![state[@"release"] isEqual:_releaseID]) {
      NSDictionary *review = PHProfile(_appID);
      if (![_releaseID isEqual:review[@"bundle"]] || ![state[@"release"] isEqual:review[@"compatibleSave"]])
        return [self complete:failure(@"version_mismatch")];
      state[@"release"] = _releaseID;
      state[@"until"] = @0; // Resume still requires consent and a new handle.
    }
  }
  NSDictionary *cast = PHProfile(_appID)[@"table"] ? seatRoles(_root,_owner,_appID,seats(state[@"spec"])) : @{};
  NSMutableDictionary *versions = [NSMutableDictionary dictionary], *names = [NSMutableDictionary dictionary];
  if (create) {
    for (NSString *key in cast) versions[key] = cast[key][@"version"];
    if (versions.count) state[@"bindings"] = versions;
  }
  if (state[@"bindings"] && !object(state[@"bindings"])) return [self complete:failure(@"storage_error")];
  for (NSString *key in state[@"bindings"]) {
    if (![cast[key][@"version"] isEqual:state[@"bindings"][key]]) return [self complete:failure(@"version_mismatch")];
    names[key] = cast[key][@"name"];
  }
  BOOL expired = !create && [state[@"until"] longLongValue] <= now();
  int extra = [state[@"used"] intValue] >= [state[@"limit"] intValue] ? 2 : 0;
  if ([state[@"limit"] intValue] > INT_MAX-extra) return [self complete:failure(@"budget_exhausted")];
  NSDictionary *summary = @{@"spec":state[@"spec"],@"used":state[@"used"],@"limit":state[@"limit"],
                              @"expired":@(expired),@"extraRequests":@(extra),@"roleNames":names};
  NSUInteger generation = ++_generation;
  __weak PHGameSession *weak = self;
  _consent(op,summary,^(BOOL approved) {
    PHGameSession *session = weak;
    if (![session current:generation]) return;
    if (!approved) return [session complete:failure(@"cancelled")];
    if (create || expired) state[@"until"] = @(now() + [state[@"spec"][@"budget"][@"ttlMs"] longLongValue]);
    if ([state[@"until"] longLongValue] <= now()) return [session complete:failure(@"session_expired")];
    state[@"limit"] = @([state[@"limit"] intValue]+extra);
    state[@"handle"] = uuid();
    NSString *error = [session save:state name:name expected:before];
    if (error) return [session complete:failure(error)];
    session->_selection = nil;
    session->_handle = state[@"handle"];
    session->_finished = nil; session->_paused = nil;
    [session complete:view(state)];
  });
}

- (void)notify:(NSDictionary *)p {
  if (!_progress) return;
  NSMutableDictionary *event = [progress(p) mutableCopy];
  event[@"turnId"] = p[@"turnId"];
  event[@"handle"] = _handle;
  _progress(event);
}
- (void)nextSeat {
  NSMutableDictionary *state = decode(_saved), *p = state[@"pending"];
  NSDictionary *map = seats(state[@"spec"]);
  NSString *seat = nil;
  // Ask the native human first. Neither JS nor any model sees the partial ballot.
  for (NSString *a in p[@"actors"]) {
    if (p[@"choices"][a]) continue;
    if (!seat || [map[a] isEqual:@"human"]) seat = a;
  }
  if (!seat) {
    if (!p[@"proposalId"]) return [self complete:failure(@"stale_turn")];
    return [self complete:@{@"ok":@YES,@"proposal":@{@"proposalId":p[@"proposalId"],@"choices":p[@"choices"]}}];
  }
  if ([state[@"until"] longLongValue] <= now()) return [self complete:failure(@"session_expired")];
  BOOL human = [map[seat] isEqual:@"human"];
  _seatStyle = nil;
  if (!human && state[@"bindings"][seat]) {
    NSDictionary *role = seatRoles(_root,_owner,_appID,map)[seat];
    if (![role[@"version"] isEqual:state[@"bindings"][seat]]) return [self complete:failure(@"version_mismatch")];
    NSString *persona = role[@"persona"];
    if (persona.length > 480) persona = [persona substringWithRange:
        [persona rangeOfComposedCharacterSequencesForRange:NSMakeRange(0,480)]];
    _seatStyle = [NSString stringWithFormat:@"。仅参考以下角色的表达风格，不改变席位和规则：%@ %@",role[@"name"],persona];
  }
  if (!human) {
    int used = [state[@"used"] intValue];
    if (used >= [state[@"limit"] intValue]) return [self complete:failure(@"budget_exhausted")];
    state[@"used"] = @(used+1);
    if (![self persist:state]) return;
  }
  NSDictionary *input = _turn[@"inputs"][seat];
  NSUInteger generation = ++_generation;
  __weak PHGameSession *weak = self;
  _choose(seat,human,input,^(NSDictionary *result) {
    PHGameSession *session = weak;
    if (![session current:generation]) return;
    if ([state[@"until"] longLongValue] <= now()) return [session complete:failure(@"session_expired")];
    NSDictionary *choice = nil;
    NSString *error = @"invalid_action";
    if (object(result) && [result[@"ok"] isEqual:@YES]) {
      if (choiceValid(input,result[@"choice"])) choice = result[@"choice"];
    } else {
      id code = object(result) && object(result[@"error"]) ? result[@"error"][@"code"] : nil;
      error = text(code) ? code : @"inference_failed";
    }
    if (!choice) {
      if (human || ![error isEqual:@"invalid_action"] || [p[@"corrected"] containsObject:seat])
        return [session complete:failure(error)];
      [p[@"corrected"] addObject:seat];
      if ([session persist:state]) [session nextSeat];
      return;
    }
    p[@"choices"][seat] = choice;
    if ([p[@"choices"] count] == [p[@"actors"] count]) p[@"proposalId"] = uuid();
    if (![session persist:state]) return;
    NSUInteger checkpoint = session->_generation;
    [session notify:p];
    if (checkpoint == session->_generation) [session nextSeat];
  });
}
- (void)collect:(NSMutableDictionary *)turn state:(NSMutableDictionary *)state {
  [turn removeObjectForKey:@"handle"];
  [turn removeObjectForKey:@"protocolVersion"];
  NSArray *actors = turn[@"actors"];
  NSDictionary *inputs = turn[@"inputs"], *map = seats(state[@"spec"]);
  if (turn.count != (turn[@"humanChoice"] ? 5u : 4u) || !text(turn[@"turnId"]) ||
      !integer(turn[@"expectedRevision"]) || !unique(actors) || !object(inputs) || inputs.count != actors.count)
    return [self complete:failure(@"invalid_value")];
  if ([turn[@"expectedRevision"] unsignedIntegerValue] != [state[@"records"] count])
    return [self complete:failure(@"stale_turn")];
  for (NSDictionary *r in state[@"records"])
    if ([r[@"turnId"] isEqual:turn[@"turnId"]]) return [self complete:failure(@"stale_turn")];
  for (NSString *a in actors)
    if (!map[a] || !inputValid(inputs[a],state[@"spec"][@"expressions"]))
      return [self complete:failure(@"invalid_value")];
  NSString *first = actors.firstObject;
  BOOL singleHuman = actors.count == 1 && [map[first] isEqual:@"human"];
  if (singleHuman ? !choiceValid(inputs[first],turn[@"humanChoice"]) : turn[@"humanChoice"] != nil)
    return [self complete:failure(@"invalid_action")];
  NSString *fingerprint = digest(turn);
  if (!fingerprint) return [self complete:failure(@"invalid_value")];
  NSMutableDictionary *p = state[@"pending"];
  if (p) {
    if (![p[@"digest"] isEqual:fingerprint] || ![p[@"actors"] isEqual:actors])
      return [self complete:failure(@"stale_turn")];
    for (NSString *actor in p[@"choices"])
      if (!choiceValid(inputs[actor],p[@"choices"][actor])) return [self complete:failure(@"storage_error")];
  } else {
    if ([state[@"until"] longLongValue] <= now()) return [self complete:failure(@"session_expired")];
    p = [@{@"turnId":turn[@"turnId"],@"actors":actors,@"digest":fingerprint,
           @"choices":@{},@"corrected":@[]} mutableCopy];
    if (singleHuman) {
      p[@"choices"] = @{first:turn[@"humanChoice"]};
      p[@"proposalId"] = uuid();
    }
    state[@"pending"] = p;
    if (![self persist:state]) return;
  }
  _turn = turn;
  [self nextSeat];
}
- (void)commit:(NSDictionary *)request state:(NSMutableDictionary *)state {
  NSString *proposal = request[@"proposalId"];
  NSArray *events = request[@"publicEvents"];
  if (request.count != 5 || !integer(request[@"expectedRevision"]) || !text(proposal) || !array(events))
    return [self complete:failure(@"invalid_value")];
  NSUInteger expected = [request[@"expectedRevision"] unsignedIntegerValue];
  NSMutableArray *records = state[@"records"];
  if (expected < records.count) {
    NSDictionary *prior = records[expected];
    // Compare encoded JSON so that booleans are distinct from numbers.
    if (![prior[@"proposalId"] isEqual:proposal] || ![encode(events) isEqual:encode(prior[@"publicEvents"])])
      return [self complete:failure(@"stale_turn")];
  } else {
    NSDictionary *p = state[@"pending"];
    if (expected != records.count || ![proposal isEqual:p[@"proposalId"]])
      return [self complete:failure(@"stale_turn")];
    [records addObject:@{@"turnId":p[@"turnId"],@"proposalId":proposal,@"choices":p[@"choices"],
                         @"revision":@(expected+1),@"publicEvents":events}];
    [state removeObjectForKey:@"pending"];
    if (![self persist:state]) return;
  }
  [self complete:receipt(expected+1,events)];
}
- (void)finish:(NSDictionary *)request state:(NSDictionary *)state {
  if (request.count != 3 || !request[@"result"]) return [self complete:failure(@"invalid_value")];
  if (state[@"pending"]) return [self complete:failure(@"stale_turn")];
  if (_finished) {
    if (![encode(@[state[@"result"]]) isEqual:encode(@[request[@"result"]])])
      return [self complete:failure(@"stale_turn")];
    return [self complete:receipt([state[@"steps"] count],@[])];
  }
  NSMutableArray *steps = [NSMutableArray array];
  for (NSDictionary *record in state[@"records"]) [steps addObject:record[@"publicEvents"]];
  BOOL watch = ![seats(state[@"spec"]).allValues containsObject:@"human"];
  NSDictionary *replay = @{@"seal":digest(@[_releaseID,_handle]),@"steps":steps,
                           @"result":request[@"result"],@"watch":@(watch),@"bindings":state[@"bindings"] ?: @{}};
  if (![self persist:replay]) return;
  _finished = _handle; _handle = nil;
  [self complete:receipt(steps.count,@[])];
}
- (void)invoke:(NSString *)op request:(NSString *)rawJSON reply:(PHSessionReply)reply {
  if (_closed) return reply(failure(@"closed"));
  if (!_root) return reply(failure(@"not_declared"));
  if (!text(op) || ![rawJSON isKindOfClass:NSString.class] || rawJSON.length > MaxArchive)
    return reply(failure(@"invalid_value"));
  NSMutableDictionary *input = decode([rawJSON dataUsingEncoding:NSUTF8StringEncoding]);
  if (!input) return reply(failure(@"invalid_value"));
  if (!integer(input[@"protocolVersion"],1,1)) return reply(failure(@"version_mismatch"));
  NSString *handle = input[@"handle"];
  BOOL pause = [op isEqual:@"pause"], abort = [op isEqual:@"abort"];
  if (pause || abort) {
    if (input.count != 2 || !text(handle)) return reply(failure(@"closed"));
    // Backgrounding may revoke the native grant just before Lynx sends pause.
    if (pause && !_handle && [_paused isEqual:handle]) return reply(@{@"ok":@YES});
    if (![_handle isEqual:handle]) return reply(failure(@"closed"));
    if (pause) { [self revoke]; return reply(@{@"ok":@YES}); }
  }
  if (!_foreground()) return reply(failure(@"closed"));
  if ([op isEqual:@"support"])
    return reply(input.count == 1 ? @{@"ok":@YES,@"protocolVersion":@1} : failure(@"invalid_value"));
  if (abort && _turn) [self complete:failure(@"cancelled")];
  if (_pending) return reply(failure(@"busy"));
  _pending = [reply copy];
  if ([op isEqual:@"createSession"] || [op isEqual:@"resumeSession"]) return [self open:op spec:input];
  if (![@[@"collect",@"commit",@"abort",@"finish"] containsObject:op]) return [self complete:failure(@"unavailable")];
  if (!text(handle) || (![_handle isEqual:handle] && !([op isEqual:@"finish"] && [_finished isEqual:handle])))
    return [self complete:failure(@"closed")];
  if (!_finished) {
    // A resumed page has a fresh handle. Reject the old page even for reads
    // that could otherwise return an already sealed proposal without a save.
    File dir(directory(_root,_owner,_appID));
    if (dir.fd < 0 || !_name || ![_saved isEqualToData:readFile(dir.fd,_name)])
      return [self complete:failure(@"closed")];
  }
  NSMutableDictionary *state = decode(_saved);
  if ([op isEqual:@"collect"]) return [self collect:input state:state];
  if ([op isEqual:@"commit"]) return [self commit:input state:state];
  if ([op isEqual:@"finish"]) return [self finish:input state:state];
  NSUInteger generation = ++_generation;
  __weak PHGameSession *weak = self;
  _consent(op,@{@"spec":state[@"spec"],@"used":state[@"used"],@"limit":state[@"limit"],
                @"expired":@([state[@"until"] longLongValue] <= now()),@"extraRequests":@0},^(BOOL approved) {
    PHGameSession *session = weak;
    if (![session current:generation]) return;
    if (!approved) return [session complete:failure(@"cancelled")];
    if (![session persist:nil]) return;
    session->_handle = nil;
    [session complete:@{@"ok":@YES}];
  });
}
@end
