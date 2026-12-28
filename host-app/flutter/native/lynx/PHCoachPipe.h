#import <Foundation/Foundation.h>

typedef void (^PHCoachReply)(NSDictionary *result);
typedef void (^PHCoachConsent)(void (^answer)(BOOL));
typedef BOOL (^PHCoachSession)(NSString *handle, NSNumber *expectedRevision);

/// One verified helper window. All calls, including block completions, run on
/// the main queue. validSession checks the live game handle and, when non-nil,
/// the expected revision. emit delivers a single string, not a JSON envelope.
@interface PHCoachPipe : NSObject
- (instancetype)init NS_UNAVAILABLE;
- (instancetype)initWithForeground:(BOOL (^)(void))foreground
                      validSession:(PHCoachSession)validSession
                           consent:(PHCoachConsent)consent
                              send:(void (^)(NSString *base64))send
                              emit:(void (^)(NSString *event, NSString *value))emit;
- (void)invoke:(NSString *)operation request:(NSString *)rawJSON reply:(PHCoachReply)reply;
- (void)receive:(NSString *)base64;
/// Cancel on loss of foreground, account, session or native permission.
- (void)revoke;
- (void)close;
@end
