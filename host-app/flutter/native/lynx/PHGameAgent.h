#import <Foundation/Foundation.h>

typedef void (^PHGameAnswer)(NSDictionary *result);
typedef void (^PHGameConsent)(NSString *operation, void (^answer)(BOOL));
/// One signed game window. All public methods and callbacks run on the main queue.
@interface PHGameAgent : NSObject
- (instancetype)initWithContents:(NSURL *)contents
                      foreground:(BOOL (^)(void))foreground
                         consent:(PHGameConsent)consent;
/// This account setting permits requests only. A page must still obtain consent.
@property(nonatomic,readonly) BOOL companionAllowed;
- (void)bindCompanionOwner:(NSString *)owner;
- (void)refreshCompanionAccess;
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
/// For the host driving an already verified Godot pack, never page scripts.
- (void)configureGodot:(NSString *)owner appID:(NSString *)appID;
- (NSString *)submitEvent:(NSString *)event context:(NSDictionary *)context;
- (void)configureCompanion:(NSString *)owner appID:(NSString *)appID;
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)arguments reply:(PHGameAnswer)reply;
/// The session owner authorizes each seat and charges its budget before
/// calling this method. Pass only this seat's observation and native persona.
/// Process seats serially. Revocation cancels the outstanding reply once.
+ (BOOL)validSeatInput:(NSDictionary *)input;
- (void)decideSeat:(NSString *)seatId input:(NSDictionary *)seatInput
           persona:(NSDictionary *)persona reply:(PHGameAnswer)reply;
- (void)revoke;
- (void)close;
@end
