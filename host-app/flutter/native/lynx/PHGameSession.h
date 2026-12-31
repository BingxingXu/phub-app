#import <Foundation/Foundation.h>

typedef void (^PHSessionReply)(NSDictionary *result);
// summary = {spec, used, limit, expired, extraRequests}. A renewal or extra
// requests must be explained before the user consents to resumeSession.
typedef void (^PHSessionConsent)(NSString *operation, NSDictionary *summary, void (^answer)(BOOL));
// The callback sees only one seat. Return {ok:true, choice:{...}} or {ok:false,
// error:{code:...}}. Human ballots must come from the native user interface.
typedef void (^PHSessionChoose)(NSString *seatID, BOOL human, NSDictionary *seatInput, PHSessionReply answer);

/// One verified page. All methods and callbacks run on the main queue.
/// The host binds the model and persona to the verified release and seat.
@interface PHGameSession : NSObject
// Only populated synchronously while dispatching a model seat to the native runner.
@property(nonatomic, readonly) NSDictionary *seatStyle;
+ (NSDictionary *)personaForSeat:(NSString *)seat input:(NSDictionary *)input;
+ (NSArray<NSString *> *)actionLabels:(NSDictionary *)input;
+ (NSString *)consentMessage:(NSDictionary *)summary;
- (instancetype)init NS_UNAVAILABLE;
- (instancetype)initWithRoot:(NSURL *)root
                       appID:(NSString *)appID
                       owner:(NSString *)owner
                     release:(NSString *)releaseID
                  foreground:(BOOL (^)(void))foreground
                     consent:(PHSessionConsent)consent
                      choose:(PHSessionChoose)choose
                    progress:(void (^)(NSDictionary *event))progress;
/// Native runner only. Bind the first resume to an exact account-local image.
- (BOOL)selectResume:(NSString *)selection;
- (void)invoke:(NSString *)operation request:(NSString *)rawJSON reply:(PHSessionReply)reply;
/// Pass nil for revision to check just the active foreground grant.
- (BOOL)validHandle:(NSString *)handle revision:(NSNumber *)revision;
- (void)revoke;
- (void)close;
@end
