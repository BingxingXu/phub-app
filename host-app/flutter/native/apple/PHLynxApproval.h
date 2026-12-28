#pragma once
#import "PHReviewedApps.h"
#import <Security/Security.h>

// The parent pins the entire account-local file it verified. The helper
// independently authenticates its receipt with the key from its own profile.
static inline NSString *PHApprovalHash(NSData *data) {
  if (!data.length || data.length > (4 << 20) + 1024) return nil;
  unsigned char hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, hash);
  NSMutableString *hex = [NSMutableString string];
  for (auto byte : hash) [hex appendFormat:@"%02x",byte];
  return hex;
}

static inline NSData *PHUnpackApprovedScript(NSData *file, NSDictionary *profile) {
  NSString *point = profile[@"updateKey"];
  if (point.length != 130 || !file.length || file.length > (4 << 20) + 1024 ||
      [profile[@"direct"] boolValue] != [profile[@"mediaUpdate"] boolValue]) return nil;
  const auto *raw = (const uint8_t *)file.bytes;
  NSUInteger n = 0;
  while (n < file.length && n < 1024 && raw[n] >= 33 && raw[n] <= 126) ++n;
  if (n >= file.length || n >= 1024 || raw[n] != 10) return nil;
  NSString *text = [[NSString alloc] initWithBytes:raw length:n encoding:NSASCIIStringEncoding];
  NSArray<NSString *> *parts = [text componentsSeparatedByString:@"|"];
  if (parts.count != 10 || ![parts[0] isEqual:([profile[@"web"] boolValue] ? @"phub-web-v1" : @"phub-lynx-v1")] ||
      ![parts[1] isEqual:profile[@"marketId"]] || ![parts[4] isEqual:profile[@"updatePolicy"]] ||
      ![[NSUUID alloc] initWithUUIDString:parts[2]] || ![[NSUUID alloc] initWithUUIDString:parts[3]]) return nil;
  long long start = parts[7].longLongValue, end = parts[8].longLongValue;
  long long now = (long long)NSDate.date.timeIntervalSince1970;
  if (start <= 0 || start > now || end <= now || end-start > 90*86400 ||
      ![parts[7] isEqual:@(start).stringValue] || ![parts[8] isEqual:@(end).stringValue]) return nil;
  NSData *script = [file subdataWithRange:NSMakeRange(n+1,file.length-n-1)];
  if (![parts[6] isEqual:@(script.length).stringValue] || !PHMatchesDigest(script,parts[5])) return nil;
  NSData *signature = [[NSData alloc] initWithBase64EncodedString:parts[9] options:0];
  if (!signature.length || ![[signature base64EncodedStringWithOptions:0] isEqual:parts[9]]) return nil;
  NSMutableData *key = [NSMutableData data];
  for (NSUInteger i = 0; i < point.length; i += 2) {
    NSString *pair = [point substringWithRange:NSMakeRange(i,2)];
    unsigned int value = 0;
    if (![[NSScanner scannerWithString:pair] scanHexInt:&value]) return nil;
    uint8_t byte = value;
    [key appendBytes:&byte length:1];
  }
  NSDictionary *attrs = @{(__bridge id)kSecAttrKeyType:(__bridge id)kSecAttrKeyTypeECSECPrimeRandom,
                          (__bridge id)kSecAttrKeyClass:(__bridge id)kSecAttrKeyClassPublic};
  SecKeyRef pub = SecKeyCreateWithData((__bridge CFDataRef)key,(__bridge CFDictionaryRef)attrs,NULL);
  if (!pub) return nil;
  NSData *body = [file subdataWithRange:NSMakeRange(0,n-parts[9].length-1)];
  BOOL ok = SecKeyVerifySignature(pub,kSecKeyAlgorithmECDSASignatureMessageX962SHA256,
                                  (__bridge CFDataRef)body,(__bridge CFDataRef)signature,NULL);
  CFRelease(pub);
  return ok ? script : nil;
}

static inline NSData *PHApprovedScript(NSData *file, NSDictionary *profile, NSString *expected) {
  if (![PHApprovalHash(file) isEqual:expected]) return nil;
  return PHUnpackApprovedScript(file,profile);
}
