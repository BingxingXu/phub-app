#import "../Runner/PHRig.h"
// Host-side adapter test. The library is real, the model reply is deterministic.
int main() {
  @autoreleasepool {
    if (!PHHasRig()) return 1;
    NSString *reply = PHRunLocal(@"测试输入", ^NSString *(NSString *body) {
      return [body isEqualToString:@"测试输入"] ? @"测试输出" : nil;
    });
    if (![reply isEqualToString:@"测试输出"]) return 2;
    if (PHBenchmark(@"/unused.gguf", ^BOOL { return YES; }) != nil) return 21;
    __block int reads = 0;
    NSDictionary<NSString *, NSNumber *> *(^read)(void) = ^{
      ++reads;
      return @{@"score": @27, @"revision": @3};
    };
    BOOL (^active)(void) = ^BOOL { return NO; };
    __block NSString *result = @"27";
    NSString *(^choose)(NSString *, NSString *) = ^NSString *(NSString *, NSString *prompt) {
      return [prompt isEqual:@"/score"] ? @"{\"name\":\"score_get\",\"arguments\":{}}" : result;
    };
    if (![PHRunScore(nil, @"/score", choose, read, active) isEqual:@"27"] || reads != 1) return 4;
    result = @"28";
    if (PHRunScore(nil, @"/score", choose, read, active) || reads != 2) return 5;
    if (PHRunScore(nil, @"/score", choose, read, ^BOOL { return YES; }) || reads != 2) return 6;
    if (PHRunScore(nil, @"/score", ^NSString *(NSString *, NSString *) {
      return @"{\"name\":\"none\",\"arguments\":{}}";
    }, read, active) || reads != 2) return 7;
    return PHRunLocal(@"cancel", ^NSString *(NSString *) { return nil; }) == nil ? 0 : 3;
  }
}
