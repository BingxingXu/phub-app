#pragma once
#import "PHDirect.h"
#include <memory>
#include <atomic>
#define AVMediaType PHFFmpegMediaType
#include "../hls/stream.h"
#undef AVMediaType

static long long PHRangeLength(NSData *data, NSHTTPURLResponse *response, long long start,
                               long long end, long long expected) {
  NSString *header = [response valueForHTTPHeaderField:@"Content-Range"];
  long long first = -1, last = -1, total = 0;
  char trailing = 0;
  NSString *mime = response.MIMEType.lowercaseString;
  if (response.statusCode != 206 || !header || !data.length ||
      [mime containsString:@"mpegurl"] || [mime isEqual:@"application/dash+xml"] ||
      sscanf(header.UTF8String, "bytes %lld-%lld/%lld%c", &first,&last,&total,&trailing) != 3 ||
      (expected && total != expected) || first != start || last < first || last > end ||
      last >= total || last-first+1 != (long long)data.length) return 0;
  return total;
}

// AVFoundation sees only the same opaque MP4 byte reader used by progressive
// playback. PHDirect and grant checks stay on main, parsing and all waits on a
// per-load serial worker. Replacing the item cancels the current transfer.
struct PHHLSReader {
  std::atomic_bool active{true};
  dispatch_queue_t queue=dispatch_queue_create("phub.hls",DISPATCH_QUEUE_SERIAL);
  dispatch_block_t cancel;
  phub::hls::Stream stream;

  explicit PHHLSReader(PHDirect *host):stream([this,host](const std::string& url,size_t limit,int64_t offset) {
    auto signal=dispatch_semaphore_create(0);
    __block NSData *result=nil;
    NSString *address=[NSString stringWithUTF8String:url.c_str()];
    dispatch_sync(dispatch_get_main_queue(), ^{
      if (!active) { dispatch_semaphore_signal(signal); return; }
      cancel=[host readHLS:address limit:limit offset:offset reply:^(NSData *data,NSHTTPURLResponse *response) {
        if (offset<0 ? (response.statusCode==200 && data.length<=limit) :
            (data.length==limit && PHRangeLength(data,response,offset,offset+(int64_t)limit-1,0))) result=data;
        dispatch_semaphore_signal(signal);
      }];
    });
    while (dispatch_semaphore_wait(signal,dispatch_time(DISPATCH_TIME_NOW,100*NSEC_PER_MSEC))) {
      phub::hls::Check(active);
    }
    phub::hls::Check(active && result.length);
    return std::string(static_cast<const char*>(result.bytes),result.length);
  },[this]{ phub::hls::Check(active); }) {}
  void Close() {
    active=false;
    if (cancel) cancel();
    cancel=nil;
  }
};
