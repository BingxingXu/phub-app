#import <Foundation/Foundation.h>

typedef void (^PHGameAnswer)(NSDictionary *result);
typedef void (^PHGameConsent)(NSString *operation, void (^answer)(BOOL));
/// One Lynx game window. All public methods and callbacks run on the main queue.
@interface PHGameAgent : NSObject
- (instancetype)initWithContents:(NSURL *)contents
                      foreground:(BOOL (^)(void))foreground
                         consent:(PHGameConsent)consent;
/// Set only by the approved companion page. Never accept an owner from JS.
@property(nonatomic,readonly) NSString *companionName;
/// Only the signed parent supplies this optional, untrusted public background.
@property(nonatomic,copy) NSString *searchBackground;
/// A native catalog ID from the host. Unavailable to page scripts.
@property(nonatomic,copy) NSString *weightID;
/// Event feedback may use the parent chat provider. Seat decisions remain local.
@property(nonatomic,copy) NSString *companionEngine;
@property(nonatomic,copy) void (^sendCompanion)(NSString *frame);
@property(nonatomic,readonly) NSString *companionDisclosure;
- (void)receiveCompanion:(NSString *)frame;
- (void)configureCompanion:(NSString *)owner appID:(NSString *)appID;
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)arguments reply:(PHGameAnswer)reply;
/// The session owner authorizes each seat and charges its budget before
/// calling this method. Pass only this seat's observation and native persona.
/// Process seats serially. Revocation cancels the outstanding reply once.
+ (BOOL)validSeatInput:(NSDictionary *)input;
- (void)decideSeat:(NSString *)seatId input:(NSDictionary *)seatInput
           persona:(NSString *)persona reply:(PHGameAnswer)reply;
- (void)revoke;
- (void)close;
@end
