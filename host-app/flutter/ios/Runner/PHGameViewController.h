#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN
@interface PHGameViewController : UIViewController
- (nullable instancetype)initWithAppID:(NSString *)appID NS_SWIFT_NAME(init(appID:));
// A suspended game remains owned by the native task list.
@property(nonatomic) BOOL managedByRuntime;
@property(nonatomic, copy, nullable) void (^onFirstFrame)(void);
@property(nonatomic, copy, nullable) BOOL (^onProgress)(NSString *frame);
- (void)closeGame;
@property(nonatomic, copy, nullable) void (^onExit)(NSString *_Nullable error);
@end
NS_ASSUME_NONNULL_END
