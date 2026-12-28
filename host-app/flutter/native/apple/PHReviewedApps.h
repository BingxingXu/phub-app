#pragma once
#import <Foundation/Foundation.h>
#import <CommonCrypto/CommonDigest.h>

// Native admission policy for embedded releases. A downloaded manifest or JS
// caller cannot extend these privileges. Sites and groups live in app.json.
static inline NSDictionary *PHProfile(NSString *identifier) {
  static NSDictionary *profiles;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    profiles =
#include "../distribution/generated/profiles.inc"
    ;
  });
  return identifier ? profiles[identifier] : nil;
}

static inline BOOL PHMatchesDigest(NSData *data, NSString *expected) {
  if (!data.length || data.length > 4*1024*1024 || !expected) return NO;
  unsigned char hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, hash);
  NSMutableString *hex = [NSMutableString string];
  for (auto byte : hash) [hex appendFormat:@"%02x",byte];
  return [hex isEqual:expected];
}

static inline NSDictionary *PHReviewedManifest(NSString *root, NSString *identifier) {
  NSDictionary *profile = PHProfile(identifier);
  if (!profile) return nil;
  NSString *folder = [root stringByAppendingPathComponent:identifier];
  NSData *data = [NSData dataWithContentsOfFile:[folder stringByAppendingPathComponent:@"app.json"]];
  if (!PHMatchesDigest(data,profile[@"manifest"])) return nil;
  id manifest = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  return [manifest isKindOfClass:NSDictionary.class] ? manifest : nil;
}
