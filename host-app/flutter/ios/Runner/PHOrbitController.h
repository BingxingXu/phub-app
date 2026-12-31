#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN
API_AVAILABLE(ios(15.0))
@interface PHOrbitController : UIViewController
- (nullable instancetype)initWithEngine:(NSURL *)engine package:(NSURL *)package;
@property(nonatomic,copy,nullable) void (^onFirstFrame)(void);
@property(nonatomic,copy,nullable) void (^onFailure)(void);
@property(nonatomic,copy,nullable) BOOL (^onProgress)(NSString *frame);
@property(nonatomic,copy,nullable) void (^onRig)(NSString *raw, void (^answer)(NSString *));
@property(nonatomic,copy,nullable) void (^onRigClose)(void);
@property(nonatomic,copy,nullable) void (^onCompanion)(NSString *frame);
- (void)configureOwner:(NSString *)owner appID:(NSString *)appID;
- (void)receiveEngine:(NSString *)engine weight:(NSString *)weight;
- (void)receiveCompanion:(NSString *)frame;
- (void)refreshCompanionAccess;
- (void)showGameControls;
- (void)closeGame;
@end
NS_ASSUME_NONNULL_END
