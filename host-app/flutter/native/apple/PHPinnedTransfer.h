#import "PHDirect.h"

// Main queue in/out. The returned block aborts the transfer without doing I/O
// on the UI thread. The original TLS hostname is preserved.
dispatch_block_t PHPinnedFetch(NSURLRequest *request, NSArray<NSString *> *addresses, NSString *route,
                               NSUInteger limit, PHBytes completion);
