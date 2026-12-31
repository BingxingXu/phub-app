#import <Cocoa/Cocoa.h>
#import "PHGameAgent.h"

/// Owned by one helper. Scope and app ID come from the signed host.
@interface PHMacPage : NSObject
@property(nonatomic,copy) void (^emit)(NSString *name, NSString *value);
@property(nonatomic,copy) void (^sendStudio)(NSString *frame);
@property(nonatomic,copy) void (^sendProgress)(NSString *frame);
@property(nonatomic,copy) void (^sendCoach)(NSString *frame);
@property(nonatomic,copy) void (^sendRig)(NSString *frame);
- (void)receiveRig:(NSString *)frame;
- (void)resumeSelection:(NSString *)selection;
- (void)receiveWeight:(NSString *)key;
- (void)receiveBackground:(NSString *)text;
@property(nonatomic,copy) void (^sendCompanion)(NSString *frame);
- (void)refreshCompanionAccess;
- (void)receiveCompanionEngine:(NSString *)engine;
- (void)receiveCompanion:(NSString *)frame;
- (void)receiveCoach:(NSString *)frame;
- (NSURL *)hostContents;
- (instancetype)initWithWindow:(NSWindow *)window appID:(NSString *)appID owner:(NSString *)owner release:(NSString *)releaseID;
- (instancetype)initWithWindow:(NSWindow *)window appID:(NSString *)appID owner:(NSString *)owner release:(NSString *)releaseID manifest:(NSDictionary *)manifest;
- (void)invoke:(NSString *)method arguments:(NSArray *)args reply:(PHGameAnswer)reply;
- (void)foreground:(BOOL)visible;
- (void)revoke;
- (void)close;
@end
