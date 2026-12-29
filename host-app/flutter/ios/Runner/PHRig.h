#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN
FOUNDATION_EXPORT BOOL PHHasRig(void);
/// Invoke from a worker. Model callbacks never cross the UI channel.
FOUNDATION_EXPORT NSString *_Nullable PHRunHosted(NSString *prompt, NSData *_Nullable image, NSString *_Nullable (^model)(NSString *));
FOUNDATION_EXPORT NSString *_Nullable PHRunLocal(NSString *prompt, NSString *_Nullable (^model)(NSString *));
FOUNDATION_EXPORT NSString *_Nullable PHRunScore(NSString *_Nullable file, NSString *_Nonnull command,
    NSString *_Nullable (^model)(NSString *, NSString *),
    NSDictionary<NSString *, NSNumber *> *_Nullable (^read)(void), BOOL (^cancelled)(void));
FOUNDATION_EXPORT NSString *_Nullable PHRunGame(NSString *file, NSString *persona, NSString *prompt,
    NSArray<NSString *> *_Nullable actions, BOOL (^cancelled)(void));
FOUNDATION_EXPORT BOOL PHHasVision(void);
FOUNDATION_EXPORT NSDictionary<NSString *, NSNumber *> *_Nullable PHBenchmark(
    NSString *file, BOOL (^cancelled)(void));
FOUNDATION_EXPORT NSString *_Nullable PHQwen(NSString *file, NSString *_Nullable projector, NSData *_Nullable image,
                                            NSString *persona, NSArray<NSDictionary<NSString *, NSString *> *> *history,
                                            NSString *prompt, BOOL (^cancelled)(void));
NS_ASSUME_NONNULL_END
