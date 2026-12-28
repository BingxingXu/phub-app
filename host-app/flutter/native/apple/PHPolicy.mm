#import "PHDirect.h"
#include <arpa/inet.h>

NSString *PHOrigin(NSURL *url) {
  NSString *host = url.host.lowercaseString;
  if (![url.scheme.lowercaseString isEqual:@"https"] || !host.length || host.length > 253 ||
      url.user || url.password || url.fragment || (url.port && url.port.integerValue != 443) ||
      [url.absoluteString containsString:@"\\"] || url.absoluteString.length > 8192) return nil;
  NSArray *labels = [host componentsSeparatedByString:@"."];
  if (labels.count < 2) return nil;
  for (NSString *label in labels) {
    if (label.length < 1 || label.length > 63 || [label hasPrefix:@"-"] || [label hasSuffix:@"-"] ||
        [label rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:
          @"abcdefghijklmnopqrstuvwxyz0123456789-"].invertedSet].location != NSNotFound) return nil;
  }
  if ([labels.lastObject rangeOfCharacterFromSet:NSCharacterSet.letterCharacterSet].location == NSNotFound)
    return nil;
  return [@"https://" stringByAppendingString:host];
}

// PSL includes both ICANN and private suffixes. Unknown TLDs fail closed.
NSString *PHSite(NSString *host, NSSet<NSString *> *rules) {
  if (!host.length) return nil;
  NSArray *labels = [host componentsSeparatedByString:@"."];
  if (![rules containsObject:labels.lastObject] &&
      ![rules containsObject:[@"*." stringByAppendingString:labels.lastObject]]) return nil;
  for (NSUInteger i=0; i<labels.count; i++) {
    NSString *candidate = [[labels subarrayWithRange:NSMakeRange(i, labels.count-i)] componentsJoinedByString:@"."];
    if ([rules containsObject:[@"!" stringByAppendingString:candidate]]) return candidate;
    if ([rules containsObject:candidate] || (i+1<labels.count && [rules containsObject:
          [@"*." stringByAppendingString:[candidate substringFromIndex:[labels[i] length]+1]]])) {
      if (i == 0) return nil;
      return [NSString stringWithFormat:@"%@.%@", labels[i-1], candidate];
    }
  }
  return nil;
}

BOOL PHPublicAddress(const struct sockaddr *address) {
  if (address->sa_family == AF_INET) {
    uint32_t ip = ntohl(((const struct sockaddr_in *)address)->sin_addr.s_addr);
    uint32_t a = ip >> 24, b = (ip >> 16) & 255, c = (ip >> 8) & 255;
    if (a == 0 || a == 10 || a == 127 || a >= 224 ||
        (a == 100 && b >= 64 && b <= 127) || (a == 169 && b == 254) ||
        (a == 172 && b >= 16 && b <= 31) || (a == 192 && (b == 168 || (b == 0 &&
        (c == 0 || c == 2)) || (b == 88 && c == 99))) || (a == 198 &&
        (b == 18 || b == 19 || (b == 51 && c == 100))) || (a == 203 && b == 0 && c == 113)) return NO;
    return YES;
  }
  if (address->sa_family != AF_INET6) return NO;
  const uint8_t *b = ((const struct sockaddr_in6 *)address)->sin6_addr.s6_addr;
  // Global unicast only. Exclude translation, tunnels, documentation and special assignments.
  return (b[0] & 0xe0) == 0x20 && !(b[0] == 0x20 && (b[1] == 2 ||
      (b[1] == 1 && (b[2] < 2 || (b[2] == 13 && b[3] == 184))))) &&
      !(b[0] == 0x3f && b[1] == 0xff);
}

BOOL PHCookieMatches(NSHTTPCookie *cookie, NSURL *url, NSSet<NSString *> *rules) {
  if (!PHOrigin(url) || (cookie.expiresDate && cookie.expiresDate.timeIntervalSinceNow <= 0)) return NO;
  NSString *host = url.host.lowercaseString, *domain = cookie.domain.lowercaseString;
  if ([domain hasPrefix:@"."]) {
    NSString *root = [domain substringFromIndex:1];
    if (![PHSite(root, rules) isEqual:PHSite(host, rules)] ||
        (![host hasSuffix:domain] && ![host isEqual:root])) return NO;
  } else if (![host isEqual:domain]) return NO;
  NSString *path = [NSURLComponents componentsWithURL:url resolvingAgainstBaseURL:NO].percentEncodedPath;
  if (!path.length) path = @"/";
  return [path isEqual:cookie.path] || ([path hasPrefix:cookie.path] &&
    ([cookie.path hasSuffix:@"/"] || [path characterAtIndex:cookie.path.length] == '/'));
}

// A grouped response may echo a cookie in a field with a harmless name.
// The only exception is a typed user ID matching an identity cookie. Strings,
// URLs and values shared with a non-identity cookie are never exempt.
static BOOL reflects(NSString *value, NSArray<NSHTTPCookie *> *cookies, BOOL identity) {
  if (!value.length) return NO;
  for (NSHTTPCookie *cookie in cookies) {
    NSString *secret = cookie.value;
    if (secret.length < 8) continue;
    if (identity && [secret isEqual:value] && secret.length <= 16 &&
        [secret characterAtIndex:0] >= '1' && [secret characterAtIndex:0] <= '9' &&
        [cookie.name.lowercaseString rangeOfString:@"^[a-z0-9_.-]*user_?id$"
          options:NSRegularExpressionSearch].location != NSNotFound) continue;
    if ([value containsString:secret]) return YES;
  }
  return NO;
}

static BOOL sensitive(id value, NSArray<NSHTTPCookie *> *cookies, NSString *field) {
  if ([value isKindOfClass:NSDictionary.class]) {
    for (NSString *key in value) {
      NSString *canonical = [[key.lowercaseString componentsSeparatedByCharactersInSet:
          [NSCharacterSet alphanumericCharacterSet].invertedSet] componentsJoinedByString:@""];
      for (NSString *part in @[@"token", @"authorization", @"cookie", @"password", @"secret", @"sessionid", @"sessdata", @"credential"])
        if ([canonical containsString:part]) return YES;
      if (reflects(key,cookies,NO) || sensitive(value[key],cookies,key)) return YES;
    }
  } else if ([value isKindOfClass:NSArray.class]) {
    for (id child in value) if (sensitive(child,cookies,nil)) return YES;
  } else if ([value isKindOfClass:NSString.class]) {
    NSString *decoded = [(NSString *)value stringByRemovingPercentEncoding] ?: value;
    if (reflects(value,cookies,NO) || reflects(decoded,cookies,NO)) return YES;
    if ([decoded rangeOfString:@"(cookie|token|access[_-]?key|session|password|auth|secret|sessdata|csrf)[a-z_0-9-]*=|bearer +"
        options:NSRegularExpressionSearch | NSCaseInsensitiveSearch].location != NSNotFound) return YES;
  } else if ([value isKindOfClass:NSNumber.class] &&
             CFGetTypeID((__bridge CFTypeRef)value) != CFBooleanGetTypeID()) {
    BOOL identity = field && [@[@"mid",@"uid",@"userId",@"user_id"] containsObject:field] &&
        CFNumberIsFloatType((__bridge CFNumberRef)value) == false;
    return reflects([value stringValue],cookies,identity);
  }
  return NO;
}

static BOOL numericCode(id value) {
  if (![value isKindOfClass:NSNumber.class] ||
      CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID()) return NO;
  double code = [value doubleValue];
  return code == trunc(code) && fabs(code) <= 9007199254740991.0;
}

NSString *PHResponseText(NSData *data, BOOL statusOnly, BOOL grouped) {
  return PHCheckedResponse(data,statusOnly,grouped,@[]);
}

NSString *PHCheckedResponse(NSData *data, BOOL statusOnly, BOOL grouped, NSArray<NSHTTPCookie *> *cookies) {
  if (!data) return nil;
  if (statusOnly || grouped) {
    id obj = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    if (statusOnly) {
      if (![obj isKindOfClass:NSDictionary.class] || !numericCode(obj[@"code"])) return nil;
      NSMutableDictionary *safe = [@{@"code":obj[@"code"]} mutableCopy];
      id nested = obj[@"data"];
      if ([nested isKindOfClass:NSDictionary.class] && numericCode(nested[@"code"]))
        safe[@"data"] = @{@"code": nested[@"code"]};
      data = [NSJSONSerialization dataWithJSONObject:safe options:0 error:nil];
    } else {
      if (!obj || sensitive(obj,cookies,nil)) return nil;
      // Serialize the checked tree so duplicate JSON keys cannot smuggle an
      // unchecked value to clients whose decoders handle duplicates differently.
      data = [NSJSONSerialization dataWithJSONObject:obj options:0 error:nil];
    }
  }
  return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

BOOL PHValidProjection(NSArray *fields, NSString *resourceField) {
  if (![fields isKindOfClass:NSArray.class] || !fields.count || fields.count > 16 ||
      (resourceField && (![resourceField isKindOfClass:NSString.class] || ![fields containsObject:resourceField]))) return NO;
  for (NSString *path in fields) {
    if (![path isKindOfClass:NSString.class] || path.length > 293 ||
        [path rangeOfString:@"^[a-zA-Z][a-zA-Z0-9_]{0,47}(?:[.][a-zA-Z][a-zA-Z0-9_]{0,47}){0,5}\\z"
                    options:NSRegularExpressionSearch].location == NSNotFound) return NO;
    // A parent selection must never expose an unredacted resource descendant.
    if ([resourceField hasPrefix:[path stringByAppendingString:@"."]]) return NO;
  }
  return YES;
}

static NSDictionary *project(id source, NSArray *paths, NSString *resource,
                              NSArray *cookies, NSString *(^bind)(NSURL *)) {
  if (![source isKindOfClass:NSDictionary.class]) return nil;
  NSMutableDictionary *result = [NSMutableDictionary dictionary];
  NSMutableDictionary<NSString *,NSMutableArray *> *children = [NSMutableDictionary dictionary];
  for (NSString *path in paths) {
    NSString *key = [path componentsSeparatedByString:@"."].firstObject;
    id value = source[key];
    if (!value) continue;
    if ([key isEqual:resource]) {
      if (![value isKindOfClass:NSString.class] || ![value length] || [value length] > 4096 ||
          [value rangeOfString:@"[\\x00-\\x20\\\\]" options:NSRegularExpressionSearch].location != NSNotFound) continue;
      NSString *decoded = [value stringByRemovingPercentEncoding];
      if (!decoded || reflects(value,cookies,NO) || reflects(decoded,cookies,NO)) return nil;
      NSURL *url = [NSURL URLWithString:[value hasPrefix:@"//"] ? [@"https:" stringByAppendingString:value] : value];
      NSString *origin = PHOrigin(url);
      NSString *ref = origin ? bind(url) : nil;
      if (ref) result[key] = @{@"origin":[origin stringByAppendingString:@"/"],@"ref":ref};
    } else if ([key isEqual:path]) result[key] = value;
    else {
      if (!children[key]) children[key] = [NSMutableArray array];
      [children[key] addObject:[path substringFromIndex:key.length+1]];
    }
  }
  for (NSString *key in children) {
    id value = source[key];
    if (result[key] || value == NSNull.null) continue;
    NSString *nested = [resource hasPrefix:[key stringByAppendingString:@"."]] ?
        [resource substringFromIndex:key.length+1] : nil;
    if ([value isKindOfClass:NSArray.class]) {
      if ([value count] > 256) return nil;
      NSMutableArray *rows = [NSMutableArray array];
      for (id row in value) {
        NSDictionary *item = project(row,children[key],nested,cookies,bind);
        if (!item) return nil;
        [rows addObject:item];
      }
      result[key] = rows;
    } else {
      NSDictionary *item = project(value,children[key],nested,cookies,bind);
      if (!item) return nil;
      result[key] = item;
    }
  }
  return result;
}

NSString *PHProjectResponse(NSData *data, NSArray *fields, NSString *resourceField,
                            NSArray<NSHTTPCookie *> *cookies, NSString *(^bind)(NSURL *)) {
  if (!data || (resourceField && !bind) || !PHValidProjection(fields,resourceField)) return nil;
  id source = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  NSDictionary *output = project(source,fields,resourceField,cookies,bind);
  return output ? PHCheckedResponse([NSJSONSerialization dataWithJSONObject:output options:0 error:nil],
                                    NO,YES,cookies) : nil;
}
