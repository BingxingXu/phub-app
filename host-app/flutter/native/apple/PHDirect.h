#import <Foundation/Foundation.h>
#import <AVFoundation/AVFoundation.h>

// Both the capability response and the player use the same build gate.
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY && \
    __has_include("../../../plugins/phub_media/native/clear_key.hpp") && \
    __has_include(<libavformat/avformat.h>) && __has_include(<libavcodec/avcodec.h>) && __has_include(<libavutil/avutil.h>)
#define PH_MEDIA_HAS_CLEAR_KEY 1
#elif defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
#error "Missing ClearKey adapter or FFmpeg headers"
#else
#define PH_MEDIA_HAS_CLEAR_KEY 0
#endif

// Construct on the native UI queue, one instance per verified application page.
// The caller supplies the signed allowlist and account identity; JS cannot set these.
typedef void (^PHConsent)(NSArray<NSString *> *origins, BOOL persist, void (^answer)(BOOL));
typedef void (^PHResponse)(NSDictionary *envelope);
typedef void (^PHBytes)(NSData *bytes, NSHTTPURLResponse *response);

@interface PHDirect : NSObject
- (instancetype)initWithOwner:(NSString *)owner appID:(NSString *)appID preview:(BOOL)preview
                     manifest:(NSDictionary *)manifest hosts:(NSSet<NSString *> *)hosts
                      consent:(PHConsent)consent;
@property(nonatomic, readonly) BOOL available;
@property(nonatomic, readonly) NSString *downloadOwner;
+ (NSDictionary *)capabilitiesWithGroups:(BOOL)groups memoryOnly:(BOOL)memoryOnly;
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args reply:(PHResponse)reply;
// Anonymous, same-origin, bounded image transport for native renderers.
- (void)readImage:(NSString *)address reply:(PHBytes)reply;
- (void)restrictToMemory;
// A native-only handle covers all temporary grants for this live preview page.
- (NSDictionary *)temporaryPermissions;
- (BOOL)revokeTemporaryPermissions:(NSString *)handle;
- (void)revoke;
- (void)close;
- (void)authorizeSources:(NSArray *)sources primary:(NSString *)primary answer:(void (^)(BOOL))answer;
- (void)authorizeSources:(NSArray *)sources primary:(NSString *)primary
                  active:(BOOL (^)(void))active answer:(void (^)(BOOL))answer;
- (BOOL)validateSources:(NSArray *)sources primary:(NSString *)primary;
- (dispatch_block_t)readHLS:(NSString *)address limit:(NSUInteger)limit offset:(int64_t)offset reply:(PHBytes)reply;
- (dispatch_block_t)readSource:(NSDictionary *)source from:(long long)start to:(long long)end reply:(PHBytes)reply;
@end

@interface PHDirectPlayer : NSObject
- (instancetype)initWithContext:(PHDirect *)context;
@property(nonatomic, readonly) AVPlayer *player;
@property(nonatomic) BOOL hlsHint;
@property(nonatomic, copy) void (^onFailure)(void);
@property(nonatomic, copy) void (^onEnded)(NSDictionary *detail);
@property(nonatomic, copy) void (^onDanmaku)(AVPlayerItem *item, NSArray<NSDictionary *> *rows);
- (void)updateDanmaku:(NSString *)raw;
@property(nonatomic, copy) void (^onTimeUpdate)(double current, double duration);
@property(nonatomic, copy) void (^onQualityEvent)(NSString *event, NSDictionary *detail);
@property(nonatomic, copy) void (^onQualityMenu)(NSArray<NSDictionary *> *options, NSString *current);
- (void)updateQualityMenu:(NSString *)raw;
- (void)quality:(NSString *)request reply:(PHResponse)reply;
- (void)selectQuality:(NSString *)identifier reply:(PHResponse)reply;
- (void)load:(NSString *)primary sources:(NSString *)json;
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks;
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks playbackID:(NSString *)playbackID;
- (void)load:(NSString *)primary sources:(NSString *)json tracks:(NSString *)tracks playbackID:(NSString *)playbackID
     cencKey:(NSString *)key cencKid:(NSString *)kid;
- (void)rejectSource;
- (void)seek:(CMTime)position;
- (void)play;
- (void)pause;
- (void)stop;
- (void)close;
@end

@interface PHDirectPlayer (Downloads)
+ (NSDictionary *)page:(PHDirect *)context operation:(NSString *)op json:(NSString *)raw;
+ (void)onTool:(void (^)(NSString *))emit context:(PHDirect *)context;
+ (NSDictionary *)downloads:(PHDirect *)context action:(NSString *)action key:(NSString *)key;
@end

// Pure policy helpers shared by both Apple backends and command-line tests.
NSString *PHOrigin(NSURL *url);
NSString *PHSite(NSString *host, NSSet<NSString *> *suffixes);
BOOL PHPublicAddress(const struct sockaddr *address);
BOOL PHCookieMatches(NSHTTPCookie *cookie, NSURL *url, NSSet<NSString *> *suffixes);
NSString *PHResponseText(NSData *data, BOOL statusOnly, BOOL grouped);
NSString *PHCheckedResponse(NSData *data, BOOL statusOnly, BOOL grouped, NSArray<NSHTTPCookie *> *cookies);
BOOL PHValidProjection(NSArray *fields, NSString *resourceField);
NSString *PHProjectResponse(NSData *data, NSArray *fields, NSString *resourceField,
                            NSArray<NSHTTPCookie *> *cookies, NSString *(^bind)(NSURL *));
