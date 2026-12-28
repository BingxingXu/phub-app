#pragma once
#import <Cocoa/Cocoa.h>
#import <CommonCrypto/CommonDigest.h>
#include "Trusted.h"

static NSString *digest(NSData *data) {
  if (!data || data.length > UINT32_MAX) return nil;
  unsigned char hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(data.bytes, (CC_LONG)data.length, hash);
  NSMutableString *hex = [NSMutableString string];
  for (auto byte : hash) [hex appendFormat:@"%02x", byte];
  return hex;
}

// The index is pinned in the helper. Load once and serve the actual checked
// bytes; no path supplied by the VM ever reaches a filesystem API.
static NSDictionary<NSString *, NSData *> *loadPackage(NSString *name, NSString *pin) {
  NSString *root = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:name];
  NSFileManager *fs = NSFileManager.defaultManager;
  auto invalid = [&](int n) -> NSDictionary * {
    fprintf(stderr, "Invalid %s package at check %d\n", name.UTF8String, n);
    return nil;
  };
  if (![[fs attributesOfItemAtPath:root error:nil].fileType isEqual:NSFileTypeDirectory]) return invalid(__LINE__);
  NSString *path = [root stringByAppendingString:@".index.json"];
  NSDictionary *metadata = [fs attributesOfItemAtPath:path error:nil];
  if (![metadata.fileType isEqual:NSFileTypeRegular] || metadata.fileSize > 65536) return invalid(__LINE__);
  NSData *index = [NSData dataWithContentsOfFile:path];
  if (![digest(index) isEqual:pin]) return invalid(__LINE__);
  NSArray *entries = [NSJSONSerialization JSONObjectWithData:index options:0 error:nil];
  NSMutableSet *files = [NSMutableSet set];
  for (NSString *entry in [fs enumeratorAtPath:root]) {
    NSString *full = [root stringByAppendingPathComponent:entry];
    NSString *type = [fs attributesOfItemAtPath:full error:nil].fileType;
    if ([type isEqual:NSFileTypeDirectory]) continue;
    if (![type isEqual:NSFileTypeRegular]) return invalid(__LINE__);
    [files addObject:entry];
  }
  if (!entries.count || entries.count != files.count) return invalid(__LINE__);
  NSMutableDictionary *bytes = [NSMutableDictionary dictionary];
  for (NSArray *entry in entries) {
    NSString *relative = entry[0];
    if (![files containsObject:relative]) return invalid(__LINE__);
    [files removeObject:relative];
    NSString *file = [root stringByAppendingPathComponent:relative];
    if ([fs attributesOfItemAtPath:file error:nil].fileSize != [entry[1] unsignedLongLongValue]) return invalid(__LINE__);
    NSData *data = [NSData dataWithContentsOfFile:file];
    if (![digest(data) isEqual:entry[2]]) return invalid(__LINE__);
    bytes[relative] = data;
  }
  return [bytes copy];
}
