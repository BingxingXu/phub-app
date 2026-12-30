#import "PHDirect.h"
#import <Security/Security.h>
#import <CommonCrypto/CommonDigest.h>
#include <netdb.h>
#import "PHPinnedTransfer.h"
#import "PHProxy.h"

// Explicitly off in normal builds until independent platform acceptance.
#ifndef PHUB_APPLE_DIRECT_PREVIEW
#define PHUB_APPLE_DIRECT_PREVIEW 0
#endif

static BOOL text(id x) { return [x isKindOfClass:NSString.class] && [x length] > 0; }
static id parse(NSString *raw) {
  if (!text(raw) || raw.length > 1024*1024) return nil;
  return [NSJSONSerialization JSONObjectWithData:[raw dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
}
static NSDictionary *error(NSString *code) {
  return @{@"ok":@NO, @"error":@{@"code":code, @"message":@"此操作不可用或未获授权"}};
}
static NSArray<NSString *> *routeAddresses(NSString *host, BOOL proxy) {
  addrinfo hints = {}, *answers = nullptr;
  hints.ai_socktype = SOCK_STREAM;
  if (getaddrinfo(host.UTF8String, "443", &hints, &answers)) return nil;
  NSMutableArray *addresses = [NSMutableArray array];
  for (auto p=answers; p; p=p->ai_next) {
    char ip[NI_MAXHOST];
    if ((!proxy && !PHPublicAddress(p->ai_addr)) || getnameinfo(p->ai_addr, p->ai_addrlen, ip,
          sizeof(ip), nullptr, 0, NI_NUMERICHOST)) {
      [addresses removeAllObjects];
      break;
    }
    if (addresses.count < 16) [addresses addObject:p->ai_family == AF_INET6
        ? [NSString stringWithFormat:@"[%s]",ip] : @(ip)];
  }
  freeaddrinfo(answers);
  return addresses;
}

// The opaque session handle is deliberately absent from the persistent key.
static NSDictionary *keychainItem(NSArray *parts) {
  NSData *value = [NSJSONSerialization dataWithJSONObject:parts options:0 error:nil];
  uint8_t hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(value.bytes, (CC_LONG)value.length, hash);
  NSString *scope = [[NSData dataWithBytes:hash length:sizeof hash] base64EncodedStringWithOptions:0];
  return @{(__bridge id)kSecClass:(__bridge id)kSecClassGenericPassword,
           (__bridge id)kSecAttrService:@"com.mydeepdesign.phub.network.v1",
           (__bridge id)kSecAttrAccount:scope, (__bridge id)kSecUseDataProtectionKeychain:@YES};
}

@interface PHGrant : NSObject
@property(nonatomic, copy) NSArray *origins;
@property(nonatomic, strong) NSMutableArray<NSHTTPCookie *> *cookies;
@property(nonatomic, copy) NSDictionary *item;
- (BOOL)restore;
- (BOOL)save;
- (BOOL)erase;
@end
@implementation PHGrant
- (BOOL)restore {
  _cookies = [NSMutableArray array];
  if (!_item) return YES;
  NSMutableDictionary *query = [_item mutableCopy];
  query[(__bridge id)kSecReturnData] = @YES;
  CFTypeRef result = nullptr;
  OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &result);
  if (status == errSecItemNotFound) return YES;
  if (status != errSecSuccess || !result) return NO;
  NSData *data = CFBridgingRelease(result);
  NSArray *rows = [NSPropertyListSerialization propertyListWithData:data options:0 format:nil error:nil];
  if (![rows isKindOfClass:NSArray.class] || rows.count > 48) return NO;
  for (NSDictionary *row in rows) {
    NSHTTPCookie *cookie = [NSHTTPCookie cookieWithProperties:row];
    if (cookie.expiresDate.timeIntervalSinceNow > 0) [_cookies addObject:cookie];
  }
  return YES;
}
- (BOOL)save {
  if (!_item) return YES;
  NSMutableArray *rows = [NSMutableArray array];
  for (NSHTTPCookie *cookie in _cookies) {
    if (cookie.isSessionOnly || cookie.expiresDate.timeIntervalSinceNow <= 0) continue;
    // Only cookie attributes required to reconstruct matching, never the origin URL or request.
    NSMutableDictionary *p = [@{NSHTTPCookieName:cookie.name, NSHTTPCookieValue:cookie.value,
        NSHTTPCookieDomain:cookie.domain, NSHTTPCookiePath:cookie.path,
        NSHTTPCookieExpires:cookie.expiresDate} mutableCopy];
    if (cookie.isSecure) p[NSHTTPCookieSecure] = @"TRUE";
    [rows addObject:p];
  }
  NSData *data = [NSPropertyListSerialization dataWithPropertyList:rows
      format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil];
  if (!data) return NO;
  NSDictionary *changes = @{(__bridge id)kSecValueData:data};
  OSStatus status = SecItemUpdate((__bridge CFDictionaryRef)_item, (__bridge CFDictionaryRef)changes);
  if (status == errSecItemNotFound) {
    NSMutableDictionary *entry = [_item mutableCopy];
    [entry addEntriesFromDictionary:changes];
    entry[(__bridge id)kSecAttrAccessible] = (__bridge id)kSecAttrAccessibleWhenUnlockedThisDeviceOnly;
    status = SecItemAdd((__bridge CFDictionaryRef)entry, nullptr);
  }
  return status == errSecSuccess;
}
- (BOOL)erase {
  [_cookies removeAllObjects];
  if (!_item) return YES;
  OSStatus status = SecItemDelete((__bridge CFDictionaryRef)_item);
  return status == errSecSuccess || status == errSecItemNotFound;
}
@end

// Each hop has its own ephemeral task. Never let URLSession replay a request
// across origins, cache a signed response, or use the process cookie jar.
@interface PHTransfer : NSObject<NSURLSessionDataDelegate>
@property(nonatomic, strong) NSURLSession *session;
@property(nonatomic, strong) NSMutableData *data;
@property(nonatomic) NSUInteger limit;
@property(nonatomic, copy) PHBytes finish;
@property(nonatomic, copy) dispatch_block_t abortTransfer;
- (void)start:(NSURLRequest *)request addresses:(NSArray *)addresses route:(NSString *)route;
- (void)cancel;
@end
@implementation PHTransfer
- (void)start:(NSURLRequest *)request addresses:(NSArray *)addresses route:(NSString *)route {
#if PHUB_MAC_PINNED_HTTP
  _abortTransfer = PHPinnedFetch(request, addresses, route, _limit, ^(NSData *data, NSHTTPURLResponse *response) {
    PHBytes done = self->_finish;
    self->_finish = nil;
    self->_abortTransfer = nil;
    if (done) done(data,response);
  });
#else
  auto config = NSURLSessionConfiguration.ephemeralSessionConfiguration;
  config.connectionProxyDictionary = PHSessionProxy(route);
  config.HTTPCookieStorage = nil;
  config.HTTPShouldSetCookies = NO;
  config.URLCredentialStorage = nil;
  config.URLCache = nil;
  config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
  _data = [NSMutableData data];
  _session = [NSURLSession sessionWithConfiguration:config delegate:self delegateQueue:NSOperationQueue.mainQueue];
  [[_session dataTaskWithRequest:request] resume];
#endif
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task willPerformHTTPRedirection:
    (NSHTTPURLResponse *)response newRequest:(NSURLRequest *)redirect
    completionHandler:(void (^)(NSURLRequest *))handler { handler(nil); }
- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)task didReceiveData:(NSData *)data {
  if (data.length > _limit - _data.length) { [task cancel]; _data = nil; return; }
  [_data appendData:data];
}
- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)failure {
  PHBytes done = _finish;
  _finish = nil;
  [session finishTasksAndInvalidate];
  _session = nil;
  if (done) done(failure ? nil : _data, failure ? nil : (NSHTTPURLResponse *)task.response);
}
- (void)cancel {
  if (_abortTransfer) { _abortTransfer(); _abortTransfer = nil; }
  [_session invalidateAndCancel];
  PHBytes done = _finish;
  _finish = nil;
  if (done) done(nil, nil);
}
@end

static BOOL validReferer(NSString *value, NSSet *hosts) {
  if ([value containsString:@" "] || [value containsString:@"\\"]) return NO;
  NSURL *ref = [NSURL URLWithString:value];
  return PHOrigin(ref) && [hosts containsObject:ref.host.lowercaseString] && !ref.query;
}

// Range requests have their own policy. API header additions do not apply
// to video, audio or downloads, even under the same origin grant.
static BOOL validMediaHeaders(NSDictionary *headers, NSSet *hosts) {
  if (![headers isKindOfClass:NSDictionary.class] || headers.count > 8) return NO;
  for (NSString *key in headers) {
    NSString *value = headers[key];
    if (!text(value) || value.length > 1024 || ![value canBeConvertedToEncoding:NSASCIIStringEncoding] ||
        [value rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location != NSNotFound) return NO;
    if ([key isEqual:@"Referer"]) {
      if (!validReferer(value,hosts)) return NO;
    } else if (![key isEqual:@"User-Agent"]) return NO;
  }
  return YES;
}

static BOOL validRequestHeaders(NSDictionary *headers, NSSet *hosts) {
  if (![headers isKindOfClass:NSDictionary.class] || headers.count > 24) return NO;
  static NSSet *allowed;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    allowed = [NSSet setWithArray:@[
      @"accept", @"accept-language", @"user-agent", @"x-requested-with", @"referer", @"content-type",
      @"x-khronos", @"x-helios", @"x-medusa", @"x-ss-stub", @"x-ss-req-ticket", @"x-gorgon",
      @"x-argus", @"x-ladon", @"x-xs-from-web", @"x-ss-dp", @"x-tt-request-tag", @"x-tt-store-region",
      @"x-tt-store-region-src", @"x-vc-bdturing-sdk-version", @"lc", @"sdk-version", @"x-reading-request",
      @"content-encoding"
    ]];
  });
  NSMutableSet *seen = [NSMutableSet set];
  NSUInteger bytes = 0;
  for (NSString *key in headers) {
    if (!text(key) || ![key canBeConvertedToEncoding:NSASCIIStringEncoding]) return NO;
    NSString *name = key.lowercaseString;
    if (![allowed containsObject:name] || [seen containsObject:name]) return NO;
    [seen addObject:name];
    NSString *value = headers[key];
    if (![value isKindOfClass:NSString.class] || value.length > 4096) return NO;
    bytes += key.length + value.length;
    if (bytes > 16384) return NO;
    for (NSUInteger i = 0; i < value.length; ++i) {
      unichar c = [value characterAtIndex:i];
      if (c < 32 || c > 126) return NO;
    }
    if ([name isEqual:@"referer"] && !validReferer(value,hosts)) return NO;
  }
  return YES;
}

@implementation PHDirect {
  NSArray *_identity;
  NSSet *_hosts, *_suffixes;
  NSArray *_mediaDomains;
  NSDictionary *_groups;
  PHConsent _consent;
  NSString *_permissionHandle;
  NSMutableDictionary<NSString *,PHGrant *> *_grants;
  NSMutableDictionary<NSString *,PHTransfer *> *_pending;
  NSMutableDictionary<NSString *,NSDictionary *> *_resources;
  NSUInteger _generation;
  BOOL _closed, _memoryOnly;
  NSMutableSet *_deniedImages;
  NSMutableDictionary<NSString *,NSMutableArray *> *_imageRequests;
  BOOL _imagePrompt;
}

- (instancetype)initWithOwner:(NSString *)owner appID:(NSString *)appID preview:(BOOL)preview
                     manifest:(NSDictionary *)manifest hosts:(NSSet *)hosts consent:(PHConsent)consent {
  if (!(self = [super init])) return nil;
  _identity = @[owner,appID,@(preview)];
  _consent = [consent copy];
  _hosts = [hosts copy];
  _resources = [NSMutableDictionary dictionary];
  _pending = [NSMutableDictionary dictionary];
  _deniedImages = [NSMutableSet set];
  _imageRequests = [NSMutableDictionary dictionary];
  _grants = [NSMutableDictionary dictionary];
  NSString *file = [NSBundle.mainBundle pathForResource:@"public_suffix" ofType:@"txt"];
  NSString *rules = file ? [NSString stringWithContentsOfFile:file encoding:NSUTF8StringEncoding error:nil] : nil;
  _suffixes = [NSSet setWithArray:[rules componentsSeparatedByString:@"\n"] ?: @[]];
  NSMutableDictionary *groups = [NSMutableDictionary dictionary];
  NSArray *media = manifest[@"mediaDomains"] ?: @[];
  if (![media isKindOfClass:NSArray.class] || media.count > 64) return self;
  for (id entry in media) {
    if (!text(entry)) return self;
    NSString *domain = [entry hasPrefix:@"*."] ? [entry substringFromIndex:2] : entry;
    if (!PHSite(domain.lowercaseString,_suffixes)) return self;
  }
  _mediaDomains = [media copy];
  NSArray *declared = manifest[@"networkGroups"] ?: @[];
  if (![declared isKindOfClass:NSArray.class] || declared.count > 16) return self;
  for (NSDictionary *row in declared) {
    if (![row isKindOfClass:NSDictionary.class]) return self;
    NSString *name = row[@"id"];
    NSArray *origins = row[@"origins"];
    if (!text(name) || name.length > 64 || groups[name] || ![origins isKindOfClass:NSArray.class] ||
        origins.count < 1 || origins.count > 16) return self;
    if ([name rangeOfString:@"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$" options:NSRegularExpressionSearch].location == NSNotFound ||
        row.count != 2) return self;
    NSMutableSet *canonical = [NSMutableSet set];
    NSString *site = nil;
    for (NSString *origin in origins) {
      NSURL *url = text(origin) ? [NSURL URLWithString:origin] : nil;
      NSString *next = PHSite(url.host, _suffixes);
      if (!PHOrigin(url) || url.query || (url.path.length && ![url.path isEqual:@"/"]) ||
          ![_hosts containsObject:url.host.lowercaseString] || [canonical containsObject:PHOrigin(url)] ||
          !next || (site && ![site isEqual:next])) return self;
      [canonical addObject:PHOrigin(url)];
      site = next;
    }
    groups[name] = [canonical.allObjects sortedArrayUsingSelector:@selector(compare:)];
  }
  _groups = groups;
  [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(revoked:) name:@"PHGroupRevoked" object:nil];
  return self;
}

- (NSString *)downloadOwner { return self.available && _mediaDomains.count ? _identity[0] : nil; }
- (BOOL)available {
  return PHUB_APPLE_DIRECT_PREVIEW && _groups && !_closed && _consent && _suffixes.count && (_hosts.count || _mediaDomains.count) &&
         text(_identity[0]) && text(_identity[1]);
}
- (void)reset {
  ++_generation;
  NSArray *tasks = _pending.allValues;
  [_pending removeAllObjects];
  _permissionHandle = nil;
  [_grants removeAllObjects];
  [_resources removeAllObjects];
  for (PHTransfer *task in tasks) [task cancel];
  [[NSNotificationCenter defaultCenter] postNotificationName:@"PHDirectInvalidated" object:self];
}
- (void)revoked:(NSNotification *)notice {
  if ([notice.object isEqual:_identity]) [self reset];
}
- (void)revoke {
  for (NSString *group in _groups) {
    if (_memoryOnly) break;
    NSDictionary *item = keychainItem([_identity arrayByAddingObjectsFromArray:@[group,_groups[group]]]);
    SecItemDelete((__bridge CFDictionaryRef)item);
  }
  [NSNotificationCenter.defaultCenter postNotificationName:@"PHGroupRevoked" object:_identity];
}
- (NSDictionary *)temporaryPermissions {
  if (!self.available || !_memoryOnly || !_grants.count) return @{};
  NSMutableSet *origins = [NSMutableSet set];
  for (PHGrant *grant in _grants.allValues) [origins addObjectsFromArray:grant.origins];
  if (!_permissionHandle) _permissionHandle = NSUUID.UUID.UUIDString;
  return @{@"grantId":_permissionHandle, @"origins":[origins.allObjects sortedArrayUsingSelector:@selector(compare:)]};
}
- (BOOL)revokeTemporaryPermissions:(NSString *)handle {
  if (!_memoryOnly || !self.available || ![_permissionHandle isEqual:handle]) return NO;
  [self reset];
  return YES;
}
- (void)restrictToMemory { _memoryOnly = YES; }
- (void)close { _closed = YES; [self reset]; _consent = nil; }

- (BOOL)allows:(NSURL *)url grant:(PHGrant *)grant {
  NSString *origin = PHOrigin(url);
  return self.available && origin &&
      [grant.origins containsObject:origin];
}
- (void)send:(NSMutableURLRequest *)request token:(NSString *)token requestID:(NSString *)requestID
       limit:(NSUInteger)limit redirects:(int)hops media:(BOOL)media reply:(PHBytes)reply {
  PHGrant *grant = _grants[token];
  NSURL *url = request.URL;
  if (![self allows:url grant:grant] || _pending[requestID] || _pending.count >= 12 || hops > 4) {
    reply(nil,nil); return;
  }
  PHTransfer *task = [PHTransfer new];
  task.limit = limit;
  _pending[requestID] = task;
  task.finish = ^(NSData *data, NSHTTPURLResponse *response) {
    [self->_pending removeObjectForKey:requestID];
    if (!data || self->_grants[token] != grant) { reply(nil,nil); return; }
    NSInteger status = response.statusCode;
    if (status >= 300 && status < 400) {
      NSString *location = [response valueForHTTPHeaderField:@"Location"];
      NSURL *next = text(location) ? [NSURL URLWithString:location relativeToURL:url].absoluteURL : nil;
      // POST bodies and credentials must never travel via automatic redirects.
      if (!request.HTTPShouldHandleCookies || ![request.HTTPMethod isEqual:@"GET"] || ![self allows:next grant:grant] ||
          (media && ![self mediaAllowed:next])) { reply(nil,nil); return; }
      if (![PHOrigin(url) isEqual:PHOrigin(next)]) {
        // A group grant allows the hop, not sharing origin-specific headers.
        // Keep only the original portable fields. Cookies are rebuilt below.
        NSArray *portable = @[@"accept",@"accept-language",@"user-agent",@"referer",@"content-type"];
        for (NSString *key in request.allHTTPHeaderFields.allKeys)
          if (![portable containsObject:key.lowercaseString]) [request setValue:nil forHTTPHeaderField:key];
      }
      request.URL = next;
      [self send:request token:token requestID:requestID limit:limit redirects:hops+1 media:media reply:reply];
      return;
    }
    reply(data,response);
  };
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
    NSString *route = PHProxyForURL(url);
    BOOL viaProxy = ![route isEqual:@"direct"];
    NSString *peer = viaProxy ? [NSURL URLWithString:route].host : url.host;
    NSArray *addresses = peer.length ? routeAddresses(peer,viaProxy) : nil;
    dispatch_async(dispatch_get_main_queue(), ^{
      if (self->_pending[requestID] != task) return;
      if (!addresses.count || self->_grants[token] != grant) { [task cancel]; return; }
      [request setValue:nil forHTTPHeaderField:@"Cookie"];
      if (!media && request.HTTPShouldHandleCookies) {
        NSMutableArray *matches = [NSMutableArray array];
        for (NSHTTPCookie *cookie in grant.cookies)
          if (PHCookieMatches(cookie,url,self->_suffixes)) [matches addObject:cookie];
        [matches sortUsingComparator:^NSComparisonResult(NSHTTPCookie *a, NSHTTPCookie *b) {
          return [@(b.path.length) compare:@(a.path.length)];
        }];
        NSString *header = [NSHTTPCookie requestHeaderFieldsWithCookies:matches][@"Cookie"];
        if (header) [request setValue:header forHTTPHeaderField:@"Cookie"];
      }
      [task start:request addresses:addresses route:route];
    });
  });
}

// Collect simultaneous requests into one explicit origin list. An image
// grant never authorizes API requests or joins the account cookie group.
- (void)promptImages {
  if (_imagePrompt || !_imageRequests.count) return;
  _imagePrompt = YES;
  NSUInteger generation = _generation;
  dispatch_async(dispatch_get_main_queue(), ^{
    NSArray *origins = [self->_imageRequests.allKeys sortedArrayUsingSelector:@selector(compare:)];
    void (^finish)(BOOL) = ^(BOOL accepted) {
      BOOL ok = accepted && self.available && self->_generation == generation;
      for (NSString *origin in origins) {
        if (ok) {
          PHGrant *grant = [PHGrant new];
          grant.origins = @[origin];
          self->_permissionHandle = nil;
          self->_grants[[@"image:" stringByAppendingString:origin]] = grant;
        } else [self->_deniedImages addObject:origin];
        NSArray *jobs = self->_imageRequests[origin];
        [self->_imageRequests removeObjectForKey:origin];
        for (void (^job)(BOOL) in jobs) job(ok);
      }
      self->_imagePrompt = NO;
      [self promptImages];
    };
    if (!self.available || self->_generation != generation) finish(NO);
    else self->_consent(origins,NO,finish);
  });
}

- (void)readImage:(NSString *)address reply:(PHBytes)reply {
  NSURL *url = [NSURL URLWithString:address];
  NSString *origin = PHOrigin(url);
  if (!self.available || !origin || ![_hosts containsObject:url.host.lowercaseString] ||
      [_deniedImages containsObject:origin]) { reply(nil,nil); return; }
  NSString *token = [@"image:" stringByAppendingString:origin];
  if (!_grants[token]) {
    if (!_imageRequests[origin]) _imageRequests[origin] = [NSMutableArray array];
    if (_imageRequests[origin].count >= 32) { reply(nil,nil); return; }
    [_imageRequests[origin] addObject:[^(BOOL ok) {
      if (ok) [self readImage:address reply:reply];
      else reply(nil,nil);
    } copy]];
    [self promptImages];
    return;
  }
  NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
  request.timeoutInterval = 12;
  [self send:request token:token requestID:NSUUID.UUID.UUIDString limit:1024*1024
      redirects:0 media:NO reply:reply];
}

+ (NSDictionary *)capabilitiesWithGroups:(BOOL)groups memoryOnly:(BOOL)memoryOnly {
  if (!PHUB_APPLE_DIRECT_PREVIEW) return @{};
  NSMutableDictionary *features = [@{@"mediaHeaders":@1,@"backupSources":@1,@"splitTracks":@1} mutableCopy];
#if PH_MEDIA_HAS_CLEAR_KEY
  features[@"clearKey"] = @1;
  features[@"clearKeyQuality"] = @1;
#endif
  if (groups) {
    features[@"networkGroups"] = @1;
    if (!memoryOnly) features[@"securePersistence"] = @1;
  }
  return features;
}

- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args reply:(PHResponse)reply {
  NSAssert(NSThread.isMainThread, @"native bridge queue");
  if (!self.available) { reply(error(@"unavailable")); return; }
  if ([method isEqual:@"getNetworkSupport"] || [method isEqual:@"getVideoSupport"]) {
    NSDictionary *features = [PHDirect capabilitiesWithGroups:_groups.count>0 memoryOnly:_memoryOnly];
    NSMutableDictionary *support = [@{@"ok":@YES,@"controlsVersion":@1,@"capabilities":features} mutableCopy];
    if ([method isEqual:@"getVideoSupport"]) support[@"qualityVersion"] = @1;
    reply(support);
    return;
  }
  NSString *first = args.firstObject;
  if (!text(first)) { reply(error(@"invalid_value")); return; }
  if ([method isEqual:@"cancelRequest"]) { [_pending[first] cancel]; reply(@{@"ok":@YES}); return; }
  if ([method isEqual:@"clearNetworkSession"]) {
    PHGrant *grant = _grants[first];
    if (!grant) { reply(error(@"closed")); return; }
    BOOL erased = [grant erase];
    [_grants removeObjectForKey:first];
    [NSNotificationCenter.defaultCenter postNotificationName:@"PHGroupRevoked" object:_identity];
    reply(erased ? @{@"ok":@YES} : error(@"unavailable"));
    return;
  }
  NSURL *url = [NSURL URLWithString:first];
  NSString *origin = PHOrigin(url);
  if (!origin || ![_hosts containsObject:url.host.lowercaseString]) { reply(error(@"host_not_allowed")); return; }
  NSDictionary *options = args.count > 1 ? parse(args[1]) : @{};
  if (![options isKindOfClass:NSDictionary.class]) { reply(error(@"invalid_value")); return; }
  BOOL grouped = [method isEqual:@"createNetworkSession"];
  if (grouped || [method isEqual:@"authorizeService"]) {
    NSString *group = options[@"group"];
    NSArray *origins = grouped ? (text(group) ? _groups[group] : nil) : @[origin];
    if (![origins containsObject:origin]) { reply(error(@"not_declared")); return; }
    if (grouped && ((![[NSSet setWithArray:options.allKeys] isSubsetOfSet:[NSSet setWithArray:@[@"group",@"persist"]]]) ||
        (options[@"persist"] && CFGetTypeID((__bridge CFTypeRef)options[@"persist"]) != CFBooleanGetTypeID()))) {
      reply(error(@"invalid_value")); return;
    }
    BOOL persist = grouped && [options[@"persist"] isEqual:@YES];
    if (persist && _memoryOnly) { reply(error(@"unavailable")); return; }
    if (_grants.count >= 64) { reply(error(@"quota_exceeded")); return; }
    NSUInteger generation = _generation;
    _consent(origins,persist,^(BOOL accepted) {
      if (!accepted || generation != self->_generation || !self.available) {
        reply(error(@"consent_required")); return;
      }
      PHGrant *grant = [PHGrant new];
      grant.origins = origins;
      if (persist) grant.item = keychainItem([self->_identity arrayByAddingObjectsFromArray:@[group,origins]]);
      if (![grant restore]) { reply(error(@"unavailable")); return; }
      NSString *token = grouped ? [@"ng:" stringByAppendingString:NSUUID.UUID.UUIDString] : origin;
      self->_permissionHandle = nil;
      self->_grants[token] = grant;
      reply(grouped ? @{@"ok":@YES,@"sessionId":token} : @{@"ok":@YES,@"origin":origin});
    });
    return;
  }
  if (![method isEqual:@"request"] && ![method isEqual:@"requestWithOptions"]) {
    reply(error(@"unavailable")); return;
  }
  NSString *token = options[@"sessionId"] ?: origin;
  NSString *verb = options[@"method"] ?: @"GET";
  NSString *type = options[@"responseType"] ?: @"text";
  NSDictionary *headers = options[@"headers"] ?: @{};
  NSString *body = options[@"body"], *rid = options[@"requestId"] ?: NSUUID.UUID.UUIDString;
  if (!text(token) || (![token hasPrefix:@"ng:"] && ![token isEqual:origin]) || !text(rid) || rid.length > 100 || ![@[@"GET",@"POST"] containsObject:verb] ||
      ![@[@"text",@"status",@"base64"] containsObject:type] || !validRequestHeaders(headers,_hosts) ||
      (body && (![verb isEqual:@"POST"] || !text(body)))) { reply(error(@"invalid_value")); return; }
  BOOL binary = [type isEqual:@"base64"];
  NSArray *fields = options[@"responseFields"];
  NSString *field = options[@"resourceField"], *ref = options[@"resourceRef"];
  BOOL get = [verb isEqual:@"GET"];
  if ((binary && (options[@"sessionId"] || !get)) ||
      ((fields || field) && (![token hasPrefix:@"ng:"] || ![type isEqual:@"text"] ||
        !PHValidProjection(fields,field) || (field && !get))) ||
      (ref && (!text(ref) || ref.length != 36 || [ref rangeOfString:@"[^a-f0-9-]" options:NSRegularExpressionSearch].location != NSNotFound ||
               !get || options[@"sessionId"] || ![type isEqual:@"text"]))) {
    reply(error(@"invalid_value")); return;
  }
  if (ref) {
    NSDictionary *entry = _resources[ref];
    [_resources removeObjectForKey:ref];
    NSURL *target = entry[@"url"];
    NSString *group = entry[@"group"];
    if (!target || ![first isEqual:[PHOrigin(target) stringByAppendingString:@"/"]] ||
        [entry[@"expires"] doubleValue] <= NSProcessInfo.processInfo.systemUptime ||
        ![self allows:entry[@"source"] grant:_grants[group]]) { reply(error(@"session_revoked")); return; }
    // Ask only for the public origin. Never expose the signed path in the prompt.
    void (^fetch)(void) = ^{
      if (![self allows:entry[@"source"] grant:self->_grants[group]] ||
          [entry[@"expires"] doubleValue] <= NSProcessInfo.processInfo.systemUptime) {
        reply(error(@"session_revoked")); return;
      }
      NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:target];
      request.HTTPShouldHandleCookies = NO;
      request.allHTTPHeaderFields = headers;
      request.timeoutInterval = 20;
      [self send:request token:origin requestID:rid limit:2*1024*1024 redirects:0 media:NO
          reply:^(NSData *bytes, NSHTTPURLResponse *response) {
        if (!bytes || ![self allows:entry[@"source"] grant:self->_grants[group]]) {
          reply(error(@"network_error")); return;
        }
        NSMutableArray *secrets = [self->_grants[group].cookies mutableCopy];
        for (NSURLQueryItem *item in [NSURLComponents componentsWithURL:target resolvingAgainstBaseURL:NO].queryItems) {
          if (item.value.length < 8) continue;
          NSHTTPCookie *secret = [NSHTTPCookie cookieWithProperties:@{NSHTTPCookieName:@"resource",
              NSHTTPCookieValue:item.value, NSHTTPCookieDomain:target.host, NSHTTPCookiePath:@"/"}];
          if (!secret) { reply(error(@"invalid_response")); return; }
          [secrets addObject:secret];
        }
        NSString *safe = PHCheckedResponse(bytes,NO,YES,secrets);
        if (!safe) { reply(error(@"invalid_response")); return; }
        reply(@{@"ok":@YES,@"status":@(response.statusCode),@"body":safe});
      }];
    };
    if (_grants[origin]) fetch();
    else [self invoke:@"authorizeService" arguments:@[first] reply:^(NSDictionary *value) {
      if ([value[@"ok"] boolValue]) fetch(); else reply(value);
    }];
    return;
  }
  PHGrant *grant = _grants[token];
  if (!grant && !options[@"sessionId"]) {
    [self invoke:@"authorizeService" arguments:@[first] reply:^(NSDictionary *value) {
      if (![value[@"ok"] boolValue]) { reply(value); return; }
      [self invoke:method arguments:args reply:reply];
    }];
    return;
  }
  if (![self allows:url grant:grant]) { reply(error(@"consent_required")); return; }
  if ([type isEqual:@"status"] && ![token hasPrefix:@"ng:"]) { reply(error(@"invalid_value")); return; }
  NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
  request.HTTPMethod = verb;
  request.allHTTPHeaderFields = headers;
  request.timeoutInterval = 20;
  request.HTTPBody = [body dataUsingEncoding:NSUTF8StringEncoding];
  if (binary) {
    // Public binary responses never use account cookies or follow redirects.
    request.HTTPShouldHandleCookies = NO;
    [self send:request token:token requestID:rid limit:256*1024 redirects:0 media:NO
        reply:^(NSData *bytes, NSHTTPURLResponse *response) {
      if (!bytes || response.statusCode != 200 || bytes.length > 256*1024) {
        reply(error(@"invalid_response")); return;
      }
      reply(@{@"ok":@YES, @"status":@200, @"encoding":@"base64",
              @"body":[bytes base64EncodedStringWithOptions:0], @"contentType":@"application/octet-stream"});
    }];
    return;
  }
  [self send:request token:token requestID:rid limit:2*1024*1024 redirects:0 media:NO reply:^(NSData *bytes, NSHTTPURLResponse *response) {
    if (!bytes) { reply(error(@"network_error")); return; }
    NSURL *source = response.URL;
    NSArray *received = [NSHTTPCookie cookiesWithResponseHeaderFields:response.allHeaderFields forURL:source];
    if (received.count > 48) { reply(error(@"invalid_response")); return; }
    NSArray *credentials = [grant.cookies arrayByAddingObjectsFromArray:received];
    NSMutableDictionary *bindings = [NSMutableDictionary dictionary];
    NSString *clean = fields ? PHProjectResponse(bytes,fields,field,credentials,^NSString *(NSURL *target) {
      if (![self->_hosts containsObject:target.host.lowercaseString] || bindings.count >= 256) return nil;
      NSString *key = NSUUID.UUID.UUIDString.lowercaseString;
      bindings[key] = @{@"url":target,@"source":source,@"group":token,
                        @"expires":@(NSProcessInfo.processInfo.systemUptime + 60)};
      return key;
    }) : PHCheckedResponse(bytes,[type isEqual:@"status"],[token hasPrefix:@"ng:"],credentials);
    if (!clean) { reply(error(@"invalid_response")); return; }
    for (NSHTTPCookie *cookie in received) {
      NSString *domain = cookie.domain.lowercaseString;
      BOOL matches = [domain hasPrefix:@"."] ?
          ([PHSite([domain substringFromIndex:1],self->_suffixes) isEqual:PHSite(source.host,self->_suffixes)] &&
           ([source.host hasSuffix:domain] || [source.host isEqual:[domain substringFromIndex:1]])) :
          [source.host isEqual:domain];
      if (!matches || cookie.name.length + cookie.value.length > 4096) continue;
      for (NSHTTPCookie *old in [grant.cookies copy])
        if ([old.name isEqual:cookie.name] && [old.domain isEqual:cookie.domain] &&
            [old.path isEqual:cookie.path]) [grant.cookies removeObject:old];
      if (!cookie.expiresDate || cookie.expiresDate.timeIntervalSinceNow > 0) [grant.cookies addObject:cookie];
      if (grant.cookies.count > 48) [grant.cookies removeObjectAtIndex:0];
    }
    if (![grant save]) { reply(error(@"unavailable")); return; }
    while (self->_resources.count + bindings.count > 256)
      [self->_resources removeObjectForKey:self->_resources.allKeys.firstObject];
    [self->_resources addEntriesFromDictionary:bindings];
    if (fields) { reply(@{@"ok":@YES,@"status":@(response.statusCode),@"body":clean}); return; }
    reply(@{@"ok":@YES, @"status":@(response.statusCode), @"body":clean, @"contentType":response.MIMEType ?: @""});
  }];
}

// Media grants never authorize normal requests. A wildcard declaration can
// narrow to a displayed concrete origin, never to an entire CDN in the grant.
- (BOOL)mediaAllowed:(NSURL *)url {
  NSString *host = url.host.lowercaseString;
  if (!PHOrigin(url) || [url.pathExtension.lowercaseString isEqual:@"mpd"]) return NO;
  for (NSString *raw in _mediaDomains) {
    NSString *rule = raw.lowercaseString;
    if ([rule isEqual:host] || ([rule hasPrefix:@"*."] && [host hasSuffix:[rule substringFromIndex:1]]))
      return YES;
  }
  return NO;
}
- (NSArray *)ungranted:(NSArray *)sources primary:(NSString *)primary {
  if (!self.available || ![sources isKindOfClass:NSArray.class] || !sources.count || sources.count > 4) return nil;
  NSMutableOrderedSet *origins = [NSMutableOrderedSet orderedSet];
  for (NSDictionary *source in sources) {
    if (![source isKindOfClass:NSDictionary.class] || !text(source[@"src"]) || [source[@"src"] length] > 4096 ||
        [source[@"src"] rangeOfCharacterFromSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].location != NSNotFound ||
        ![[NSSet setWithArray:source.allKeys] isSubsetOfSet:[NSSet setWithArray:@[@"src",@"sessionId",@"headers"]]] ||
        !validMediaHeaders(source[@"headers"] ?: @{}, _hosts)) return nil;
    NSURL *url = [NSURL URLWithString:source[@"src"]];
    NSString *origin = PHOrigin(url), *token = source[@"sessionId"];
    if (![self mediaAllowed:url]) return nil;
    if (token && (!text(token) || ![token hasPrefix:@"ng:"] || ![self allows:url grant:_grants[token]])) return nil;
    if (!_grants[[@"media:" stringByAppendingString:origin]]) [origins addObject:origin];
  }
  return [sources.firstObject[@"src"] isEqual:primary] ? origins.array : nil;
}
- (BOOL)validateSources:(NSArray *)sources primary:(NSString *)primary {
  NSArray *needed = [self ungranted:sources primary:primary];
  return needed && !needed.count;
}
- (void)authorizeSources:(NSArray *)sources primary:(NSString *)primary answer:(void (^)(BOOL))answer {
  [self authorizeSources:sources primary:primary active:^BOOL { return YES; } answer:answer];
}
- (void)authorizeSources:(NSArray *)sources primary:(NSString *)primary
                  active:(BOOL (^)(void))active answer:(void (^)(BOOL))answer {
  NSArray *needed = [self ungranted:sources primary:primary];
  if (!needed || !needed.count) { answer(needed != nil); return; }
  NSUInteger generation = _generation;
  _consent(needed,NO,^(BOOL allow) {
    if (!allow || !active() || !self.available || self->_generation != generation) { answer(NO); return; }
    for (NSString *origin in needed) {
      PHGrant *grant = [PHGrant new];
      grant.origins = @[origin];
      self->_permissionHandle = nil;
      self->_grants[[@"media:" stringByAppendingString:origin]] = grant;
    }
    answer([self validateSources:sources primary:primary]);
  });
}
- (dispatch_block_t)readHLS:(NSString *)address limit:(NSUInteger)limit offset:(int64_t)offset reply:(PHBytes)reply {
  if (!address.length || !limit || limit>(24u<<20) || offset < -1 || offset>(1LL<<40)-(int64_t)limit ||
      ![self validateSources:@[@{@"src":address}] primary:address]) { reply(nil,nil); return nil; }
  NSURL *url=[NSURL URLWithString:address];
  NSMutableURLRequest *request=[NSMutableURLRequest requestWithURL:url];
  request.HTTPShouldHandleCookies=NO;
  request.timeoutInterval=12;
  if (offset>=0) [request setValue:[NSString stringWithFormat:@"bytes=%lld-%lld",offset,offset+(int64_t)limit-1]
      forHTTPHeaderField:@"Range"];
  [request setValue:@"identity" forHTTPHeaderField:@"Accept-Encoding"];
  NSString *rid=NSUUID.UUID.UUIDString;
  [self send:request token:[@"media:" stringByAppendingString:PHOrigin(url)] requestID:rid
       limit:limit redirects:0 media:YES reply:reply];
  __weak PHDirect *weak=self;
  return ^{
    PHDirect *host=weak;
    if (host) [host->_pending[rid] cancel];
  };
}
- (dispatch_block_t)readSource:(NSDictionary *)source from:(long long)start to:(long long)end reply:(PHBytes)reply {
  if (start < 0 || end < start || end - start >= 512*1024 ||
      ![source isKindOfClass:NSDictionary.class] || ![self validateSources:@[source] primary:source[@"src"]]) {
    reply(nil,nil); return nil;
  }
  NSURL *url = [NSURL URLWithString:source[@"src"]];
  NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:url];
  req.timeoutInterval = 20;
  req.allHTTPHeaderFields = source[@"headers"] ?: @{};
  [req setValue:[NSString stringWithFormat:@"bytes=%lld-%lld",start,end] forHTTPHeaderField:@"Range"];
  [req setValue:@"identity" forHTTPHeaderField:@"Accept-Encoding"];
  NSString *requestID = NSUUID.UUID.UUIDString;
  [self send:req token:[@"media:" stringByAppendingString:PHOrigin(url)] requestID:requestID
       limit:512*1024 redirects:0 media:YES reply:reply];
  __weak PHDirect *weak = self;
  return ^{
    PHDirect *host = weak;
    if (host) [host->_pending[requestID] cancel];
  };
}
@end
