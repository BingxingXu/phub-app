#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN
API_AVAILABLE(ios(15.0))
@interface PHOrbitController : UIViewController
- (nullable instancetype)initWithEngine:(NSURL *)engine package:(NSURL *)package;
@property(nonatomic,copy,nullable) void (^onFirstFrame)(void);
@property(nonatomic,copy,nullable) void (^onFailure)(void);
@property(nonatomic,copy,nullable) BOOL (^onProgress)(NSString *frame);
- (void)closeGame;
@end
NS_ASSUME_NONNULL_END
