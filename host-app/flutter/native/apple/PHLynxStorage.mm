#import "PHReviewedApps.h"
#import "PHLynxStorage.h"
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
// Android HostCapabilityModule counts UTF-16 code units of "kv:" + key,
// but UTF-8 bytes for the unencoded value. Disk serialization is independent.
constexpr NSUInteger MaxKeys = 256, MaxKey = 128, MaxValue = 64 * 1024, MaxTotal = 256 * 1024;
constexpr NSUInteger MaxArchive = 1024 * 1024;
constexpr const char *FileName = "entries.plist", *Pending = "pending.plist";

NSDictionary *error(NSString *code) {
  // None of these strings contain access paths, keys, values or identifiers.
  return @{@"ok":@NO, @"error":@{@"code":code, @"message":@"本地存储操作未完成"}};
}

BOOL validKey(id key) {
  if (![key isKindOfClass:NSString.class] || ![key length] || [key length] > MaxKey) return NO;
  if (![key canBeConvertedToEncoding:NSUTF8StringEncoding]) return NO;
  for (NSUInteger i=0; i<[key length]; i++) {
    unichar unit = [key characterAtIndex:i];
    if (unit < 0x20 || unit == 0x7f) return NO;
  }
  return YES;
}

NSUInteger sizeOf(NSDictionary<NSString *, NSString *> *entries) {
  NSUInteger size = 0;
  for (NSString *key in entries) {
    size += 3 + key.length + [entries[key] lengthOfBytesUsingEncoding:NSUTF8StringEncoding];
  }
  return size;
}

// Address-only storage policy. Login credentials, session cookies and
// signed playback URLs must never be stored in the connection record.
BOOL address(id value) {
  if (![value isKindOfClass:NSString.class]) return NO;
  NSURLComponents *url = [NSURLComponents componentsWithString:value];
  return [@[@"http", @"https"] containsObject:url.scheme.lowercaseString] &&
      url.host.length && !url.user && !url.password && !url.query && !url.fragment;
}

BOOL allowedValue(NSString *appID, NSString *key, NSString *value) {
  NSDictionary *policy = PHProfile(appID)[@"record"];
  if (![key isEqual:policy[@"key"]]) return YES;
  NSData *bytes = [value dataUsingEncoding:NSUTF8StringEncoding];
  NSDictionary *connection = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
  if (![connection isKindOfClass:NSDictionary.class]) return NO;
  // Decoding JSON collapses duplicate keys, but the SDK persists the original
  // string. Count fields in this flat record to reject hidden duplicate URLs.
  NSUInteger fields = 0;
  bool quoted = false;
  for (NSUInteger i=0; i<value.length; ++i) {
    unichar c = [value characterAtIndex:i];
    if (quoted && c == '\\') ++i;
    else if (c == '"') quoted = !quoted;
    else if (!quoted && c == ':') ++fields;
  }
  if (fields != connection.count) return NO;
  NSArray *required = policy[@"required"], *optional = policy[@"optional"];
  for (NSString *field in required) {
    if (!address(connection[field])) return NO;
  }
  for (NSString *field in connection) {
    if ([required containsObject:field]) continue;
    id item = connection[field];
    if (![optional containsObject:field] || (![item isEqual:@""] && !address(item))) return NO;
  }
  return required.count > 0;
}

// Keep lock, archive and atomic replacement relative to pinned, non-symlink
// directory descriptors. Separate helpers for the same app share this lock.
class FD {
 public:
  int value;
  explicit FD(int fd) : value(fd) {}
  ~FD() { if (value >= 0) ::close(value); }
  FD(const FD &) = delete;
  FD &operator=(const FD &) = delete;
};

int child(int parent, const char *name) {
  if (parent < 0 || (mkdirat(parent,name,0700) && errno != EEXIST)) return -1;
  return openat(parent,name,O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
}

bool streamBytes(int fd, void *data, NSUInteger size, bool writing) {
  auto p = static_cast<uint8_t *>(data);
  while (size > 0) {
    ssize_t n = writing ? write(fd,p,size) : read(fd,p,size);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    size -= n;
    p += n;
  }
  return true;
}

NSMutableDictionary *load(int dir, NSString *appID) {
  FD file(openat(dir,FileName,O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK));
  if (file.value < 0) return errno == ENOENT ? [NSMutableDictionary new] : nil;
  struct stat info;
  if (fstat(file.value,&info) || !S_ISREG(info.st_mode) || info.st_nlink != 1 ||
      info.st_size <= 0 || (uint64_t)info.st_size > MaxArchive) return nil;
  NSMutableData *data = [NSMutableData dataWithLength:(NSUInteger)info.st_size];
  if (!streamBytes(file.value,data.mutableBytes,data.length,false)) return nil;
  NSPropertyListFormat format;
  NSDictionary *entries = [NSPropertyListSerialization propertyListWithData:data
      options:NSPropertyListImmutable format:&format error:nil];
  if (![entries isKindOfClass:NSDictionary.class] || format != NSPropertyListBinaryFormat_v1_0 ||
      entries.count > MaxKeys) return nil;
  for (id key in entries) {
    NSString *value = entries[key];
    if (!validKey(key) || ![value isKindOfClass:NSString.class] ||
        ![value canBeConvertedToEncoding:NSUTF8StringEncoding] ||
        [value lengthOfBytesUsingEncoding:NSUTF8StringEncoding] > MaxValue ||
        !allowedValue(appID,key,value)) return nil;
  }
  return sizeOf(entries) <= MaxTotal ? entries.mutableCopy : nil;
}

bool commit(int dir, NSDictionary *entries) {
  NSData *data = [NSPropertyListSerialization dataWithPropertyList:entries
      format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil];
  if (!data.length || data.length > MaxArchive) return false;
  FD file(openat(dir,Pending,O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,0600));
  if (file.value < 0) return false;
  if (!streamBytes(file.value,const_cast<void *>(data.bytes),data.length,true) ||
      fsync(file.value) || renameat(dir,Pending,dir,FileName)) {
    unlinkat(dir,Pending,0);
    return false;
  }
  return true;
}

NSComparisonResult compareKeys(NSString *left, NSString *right) {
  for (NSUInteger i=0; i<MIN(left.length,right.length); ++i) {
    unichar a = [left characterAtIndex:i], b = [right characterAtIndex:i];
    if (a != b) return a < b ? NSOrderedAscending : NSOrderedDescending;
  }
  if (left.length == right.length) return NSOrderedSame;
  return left.length < right.length ? NSOrderedAscending : NSOrderedDescending;
}
} // namespace

@implementation PHLynxStorage {
  NSURL *_root;
  NSString *_appID, *_owner;
  BOOL _closed, _foreground;
}

- (instancetype)initWithRoot:(NSURL *)root appID:(NSString *)appID owner:(NSString *)owner {
  if ((self = [super init])) {
    _foreground = YES;
    if ([root isKindOfClass:NSURL.class] && root.isFileURL &&
        [appID isKindOfClass:NSString.class] && (PHInstalledName(appID) || [PHProfile(appID)[@"storage"] boolValue]) &&
        [owner isKindOfClass:NSString.class] && owner.length == 64) {
      NSCharacterSet *allowed = [NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"];
      if ([owner rangeOfCharacterFromSet:allowed.invertedSet].location == NSNotFound) {
        _root = [root copy];
        _appID = [appID copy];
        _owner = [owner copy];
      }
    }
  }
  return self;
}

- (void)setForeground:(BOOL)foreground {
  @synchronized (self) { if (!_closed) _foreground = foreground; }
}

- (void)close {
  @synchronized (self) { _closed = YES; }
}

- (NSDictionary *)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args {
  @synchronized (self) {
    if (_closed) return error(@"closed");
    if (!_root) return error(@"not_declared");
    if (!_foreground) return error(@"consent_required");
    if (![method isKindOfClass:NSString.class] || ![args isKindOfClass:NSArray.class]) return error(@"invalid_argument");
    BOOL get = [method isEqual:@"storageGet"], set = [method isEqual:@"storageSet"];
    BOOL remove = [method isEqual:@"storageRemove"], clear = [method isEqual:@"storageClear"];
    BOOL info = [method isEqual:@"storageInfo"];
    if (!get && !set && !remove && !info && !clear) return error(@"unavailable");
    NSString *key = args.firstObject;
    if ((get || set || remove) && !validKey(key)) return error(@"invalid_key");
    if (set && (args.count < 2 || ![args[1] isKindOfClass:NSString.class])) return error(@"invalid_value");
    if (args.count != (set ? 2u : (remove || get) ? 1u : 0u)) return error(@"invalid_argument");
    if (set) {
      if (![args[1] canBeConvertedToEncoding:NSUTF8StringEncoding]) return error(@"invalid_value");
      if ([args[1] lengthOfBytesUsingEncoding:NSUTF8StringEncoding] > MaxValue) return error(@"value_too_large");
      if (!allowedValue(_appID,key,args[1])) return error(@"invalid_value");
    }

    if (![NSFileManager.defaultManager createDirectoryAtURL:_root withIntermediateDirectories:YES
                                          attributes:nil error:nil]) return error(@"storage_error");
    FD root(open(_root.fileSystemRepresentation,O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC));
    FD store(child(root.value,"PHub-Lynx-v1"));
    FD owner(child(store.value,_owner.UTF8String));
    FD app(child(owner.value,_appID.UTF8String));
    if (app.value < 0 || flock(app.value,LOCK_EX)) return error(@"storage_error");
    // A process crash before rename can leave one uncommitted snapshot.
    // Only the holder of this directory's exclusive lock may remove it.
    if (unlinkat(app.value,Pending,0) && errno != ENOENT) return error(@"storage_error");
    if (clear) {
      if (unlinkat(app.value,FileName,0) && errno != ENOENT) return error(@"storage_error");
      return @{@"ok":@YES};
    }
    NSMutableDictionary *entries = load(app.value,_appID);
    if (!entries) return error(@"storage_error");
    if (info) {
      NSArray *keys = [entries.allKeys sortedArrayUsingComparator:^NSComparisonResult(NSString *a, NSString *b) {
        return compareKeys(a,b);
      }];
      return @{@"ok":@YES, @"keys":keys, @"currentSize":@((sizeOf(entries)+1023)/1024), @"limitSize":@(MaxTotal/1024)};
    }
    if (get) return @{@"ok":@YES, @"key":key, @"value":entries[key] ?: NSNull.null};
    BOOL exists = entries[key] != nil;
    if (remove) [entries removeObjectForKey:key];
    else entries[key] = args[1];
    if (entries.count > MaxKeys || sizeOf(entries) > MaxTotal) return error(@"storage_full");
    if ((set || exists) && !commit(app.value,entries)) return error(@"storage_error");
    if (remove) return @{@"ok":@YES, @"key":key, @"removed":@(exists)};
    return @{@"ok":@YES, @"key":key};
  }
}
@end
