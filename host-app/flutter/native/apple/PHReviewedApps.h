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

// Local and market installations have separate, host-derived identities. They
// cannot opt into a built-in profile by copying its name or manifest.
static inline NSString *PHInstalledID(NSData *data) {
  if (data.length < 12 || data.length > (128u << 20)) return nil;
  unsigned char hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes,(CC_LONG)data.length,hash);
  NSMutableString *identifier = [NSMutableString stringWithString:@"local-"];
  for (auto byte : hash) [identifier appendFormat:@"%02x",byte];
  return identifier;
}

static inline BOOL PHInstalledName(NSString *appID) {
  BOOL market = [appID hasPrefix:@"market-"];
  return (market || [appID hasPrefix:@"local-"]) && appID.length == (market ? 71 : 70) &&
    [[appID substringFromIndex:(market ? 7 : 6)] rangeOfCharacterFromSet:
      [NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"].invertedSet].location == NSNotFound;
}

static inline NSDictionary *PHInstalledManifest(NSString *json) {
  if (![json isKindOfClass:NSString.class]) return nil;
  NSData *data = [json dataUsingEncoding:NSUTF8StringEncoding];
  if (!data.length || data.length > 262144) return nil;
  id doc = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  if (![doc isKindOfClass:NSDictionary.class]) return nil;
  NSArray *hosts = doc[@"networkHosts"] ?: @[];
  if (![hosts isKindOfClass:NSArray.class] || hosts.count > 64) return nil;
  for (id host in hosts) {
    if (![host isKindOfClass:NSString.class] || ![host length] || [host length] > 253 ||
        [host rangeOfCharacterFromSet:[NSCharacterSet characterSetWithCharactersInString:
          @"abcdefghijklmnopqrstuvwxyz0123456789.-"].invertedSet].location != NSNotFound) return nil;
  }
  return doc;
}
