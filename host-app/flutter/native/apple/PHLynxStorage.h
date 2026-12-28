#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN
/// Native-only. Construct after checking the signed package and the host's
/// storage grant. Pass Application Support, never a path supplied by JS.
/// Calls are synchronous and serialized on disk. Run on the Lynx worker.
@interface PHLynxStorage : NSObject
- (instancetype)init NS_UNAVAILABLE;
- (instancetype)initWithRoot:(NSURL *)root appID:(NSString *)appID owner:(NSString *)owner;
- (NSDictionary *)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args;
/// Pause access while hidden. Closing permanently invalidates this instance.
- (void)setForeground:(BOOL)foreground;
- (void)close;
@end
NS_ASSUME_NONNULL_END
