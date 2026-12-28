#pragma once
#import <Foundation/Foundation.h>

// GameCommentary appends one public event after its instructions. Older
// single-line packets omit the actor, or use a plain first sentence.
static inline NSString *PHGameHeadline(NSString *prompt) {
  NSCharacterSet *spaces = NSCharacterSet.whitespaceAndNewlineCharacterSet;
  NSString *raw = [prompt stringByTrimmingCharactersInSet:spaces];
  BOOL instructions = ![raw hasPrefix:@"{"] && [raw containsString:@"\n"];
  if (instructions) raw = [[[raw componentsSeparatedByString:@"\n"] lastObject] stringByTrimmingCharactersInSet:spaces];
  NSString *text;
  if ([raw hasPrefix:@"{"]) {
    NSData *data = [raw dataUsingEncoding:NSUTF8StringEncoding];
    if (!data.length || data.length > 7200) return @"";
    NSDictionary *packet = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    if (![packet isKindOfClass:NSDictionary.class] ||
        ((instructions || packet[@"操作方"]) && ![packet[@"操作方"] isEqual:@"玩家"])) return @"";
    text = packet[@"headline"] ?: packet[@"事件"];
    if (text && ![text isKindOfClass:NSString.class]) return @"";
    if (![text stringByTrimmingCharactersInSet:spaces].length) text = packet[@"本次事件"];
  } else {
    if (instructions) return @"";
    text = [raw componentsSeparatedByString:@"。"].firstObject;
  }
  if (![text isKindOfClass:NSString.class] || ![text stringByTrimmingCharactersInSet:spaces].length ||
      text.length > 64 || [text rangeOfString:@"\0"].location != NSNotFound) return @"";
  return text;
}
