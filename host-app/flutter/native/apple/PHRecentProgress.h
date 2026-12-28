#import <Foundation/Foundation.h>
#include "../shared/recent_progress.h"

static inline bool PHValidRecentProgress(NSString *frame) {
  if (![frame isKindOfClass:NSString.class] || frame.length > 22) return false;
  const char *ascii = frame.UTF8String;
  phub::RecentProgress progress;
  return ascii && [frame lengthOfBytesUsingEncoding:NSUTF8StringEncoding] == frame.length &&
      phub::RecentProgress::Read({ascii,frame.length}, progress);
}
