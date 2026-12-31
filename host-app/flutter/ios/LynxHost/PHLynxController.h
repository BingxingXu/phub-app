#import <UIKit/UIKit.h>

// Local imports carry bounded declarations. The native page requests consent.
NS_ASSUME_NONNULL_BEGIN
@interface PHLynxController : UIViewController
@property(nonatomic, copy, nullable) void (^onRig)(NSString *app, NSString *raw, void (^answer)(NSString *));
@property(nonatomic, copy, nullable) void (^onRigClose)(void);
@property(nonatomic, copy, nullable) void (^onStudio)(NSString *request, void (^answer)(BOOL));
@property(nonatomic, copy, nullable) BOOL (^onProgress)(NSString *frame);
@property(nonatomic, copy, nullable) void (^onFirstFrame)(void);
@property(nonatomic, copy, nullable) void (^onCoach)(NSString * _Nonnull frame);
@property(nonatomic, copy, nullable) void (^stopCoach)(void);
@property(nonatomic,readonly,nullable) NSString *coachBackground;
@property(nonatomic, copy, nullable) void (^onCompanion)(NSString *frame);
- (void)refreshCompanionAccess;
- (void)receiveCompanionEngine:(NSString *)engine NS_SWIFT_NAME(receiveCompanionEngine(_:));
- (void)receiveCompanion:(NSString *)frame NS_SWIFT_NAME(receiveCompanion(_:));
- (void)receiveWeight:(NSString * _Nonnull)key NS_SWIFT_NAME(receiveWeight(_:));
- (void)receiveBackground:(NSString * _Nonnull)text NS_SWIFT_NAME(receiveBackground(_:));
- (void)receiveCoach:(NSString *)frame NS_SWIFT_NAME(receiveCoach(_:));
+ (BOOL)hasLynx;
+ (nullable instancetype)localBundle:(NSData *)data declaration:(NSString *)json owner:(NSString *)owner project:(NSString *)project
    NS_SWIFT_NAME(local(bundle:declaration:owner:project:));
+ (BOOL)hasServiceDemo NS_SWIFT_NAME(hasServiceDemo());
+ (PHLynxController * _Nullable)serviceDemoWithBinding:(NSData * _Nullable)binding NS_SWIFT_NAME(serviceDemo(binding:));
+ (NSDictionary * _Nonnull)mediaFeatures NS_SWIFT_NAME(mediaFeatures());
- (nullable instancetype)initWithTemplate:(NSData *)data manifest:(NSDictionary *)manifest
                         account:(NSString *)account appID:(NSString *)appID
                           hosts:(NSSet<NSString *> *)hosts preview:(BOOL)preview;
- (BOOL)selectResume:(NSString *)selection;
- (NSDictionary * _Nonnull)networkGrant NS_SWIFT_NAME(networkGrant());
- (BOOL)revokeNetwork:(NSString * _Nonnull)handle NS_SWIFT_NAME(revokeNetwork(_:));
- (NSDictionary * _Nullable)videoAction:(NSString * _Nonnull)action key:(NSString * _Nonnull)key
    NS_SWIFT_NAME(videoAction(_:key:));
- (void)pauseAgent;
- (void)revoke;
@end
NS_ASSUME_NONNULL_END
