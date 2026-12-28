#import <Foundation/Foundation.h>
#import <WebKit/WebKit.h>

NS_ASSUME_NONNULL_BEGIN
/// Apple MiniGame v1 session. The caller supplies a fixed application-bundle
/// resource directory and a native, owner+application-scoped storage file.
@interface PHWebSession : NSObject
@property(nonatomic, readonly) WKWebView *view;
- (instancetype)initWithResources:(NSURL *)directory
                          storage:(NSURL *)storageFile
                            event:(void (^)(NSString *line))event;
/// Only an in-memory, externally signed HTML envelope. The SDK stays embedded.
- (BOOL)acceptApprovedDocument:(NSData *)file;
@property(nonatomic, copy, nullable) BOOL (^onProgress)(NSString * _Nonnull frame);
- (void)mount;
- (void)visibility:(BOOL)visible;
- (void)close:(void (^)(void))completion;
@end
NS_ASSUME_NONNULL_END
