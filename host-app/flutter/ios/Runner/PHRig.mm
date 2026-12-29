#import "PHRig.h"
#import "../../native/distribution/generated/Engines.h"
#if PHUB_RIG_IOS
#include "../../../native/rig-runtime/rig.h"
#include <vector>
#include "../../../native/rig-runtime/apple-chat.h"
#include "../../../native/rig-runtime/apple-score.h"

// Synchronous ABI call: the block remains valid until phub_rig_run returns.
using Model = NSString * (^)(NSString *);
struct HostedTurn { Model model; NSString *jpeg; };
static ptrdiff_t exchange(void *opaque, const uint8_t *input, size_t length, uint8_t *output, size_t capacity) {
  @autoreleasepool {
    NSData *data = [NSData dataWithBytes:input length:length];
    NSDictionary *request = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
    if (![request[@"op"] isEqual:@"model"]) return -1;
    NSArray *messages = request[@"body"][@"messages"];
    if (messages.count != 1 || ![messages.firstObject[@"role"] isEqual:@"user"]) return -1;
    auto turn = static_cast<HostedTurn *>(opaque);
    NSString *prompt = PHChatPrompt(messages.firstObject[@"content"], turn->jpeg);
    if (![prompt isKindOfClass:NSString.class]) return -1;
    NSString *answer = turn->model(prompt);
    if (!answer.length) return -1;
    NSData *response = [NSJSONSerialization dataWithJSONObject:@{@"local":answer} options:0 error:nil];
    if (!response || response.length > capacity) return -1;
    memcpy(output, response.bytes, response.length);
    return response.length;
  }
}
BOOL PHHasRig(void) { return YES; }
NSString *PHRunHosted(NSString *prompt, NSData *image, Model model) {
  NSMutableDictionary *payload = [@{@"mode":@"local",@"prompt":prompt} mutableCopy];
  if (image) payload[@"imageBase64"] = [image base64EncodedStringWithOptions:0];
  HostedTurn turn{model, payload[@"imageBase64"]};
  NSData *input = [NSJSONSerialization dataWithJSONObject:payload options:NSJSONWritingWithoutEscapingSlashes error:nil];
  std::vector<uint8_t> output(RigLimit);
  ptrdiff_t length = phub_rig_run((const uint8_t *)input.bytes,input.length,&turn,exchange,
                                  output.data(),output.size());
  if (length <= 0) return nil;
  NSData *bytes = [NSData dataWithBytes:output.data() length:length];
  NSDictionary *result = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
  return [result[@"text"] isKindOfClass:NSString.class] ? result[@"text"] : nil;
}
#else
BOOL PHHasRig(void) { return NO; }
NSString *PHRunHosted(NSString *prompt, NSData *image, NSString *(^model)(NSString *)) {
  (void)image;
  (void)prompt;
  (void)model;
  return nil;
}
#endif

NSString *PHRunLocal(NSString *prompt, NSString *(^model)(NSString *)) {
  return PHRunHosted(prompt, nil, model);
}

#if PHUB_VISION
#include "../../../native/rig-runtime/apple-model.h"
static std::mutex gate;
BOOL PHHasVision(void) { return YES; }
#else
BOOL PHHasVision(void) { return NO; }
#endif

NSDictionary<NSString *, NSNumber *> *PHBenchmark(NSString *file, BOOL (^cancelled)(void)) {
#if PHUB_VISION
  std::unique_lock<std::mutex> lock(gate, std::try_to_lock);
  if (!lock || !file.isAbsolutePath || cancelled()) return nil;
  try {
    const auto speed = phub::benchmark(file.fileSystemRepresentation, [cancelled] { return cancelled() != NO; });
    if (!speed.count) return nil;
    return @{@"count":@(speed.count), @"firstMs":@(speed.firstMs), @"rate":@(speed.rate)};
  } catch (...) { return nil; }
#else
  (void)file; (void)cancelled;
  return nil;
#endif
}

static NSString *generate(NSString *file, NSString *projector, NSData *image, NSArray *actions, NSString *persona,
                 NSArray<NSDictionary<NSString *, NSString *> *> *history, NSString *prompt, BOOL (^cancelled)(void)) {
#if PHUB_VISION
  std::unique_lock<std::mutex> lock(gate, std::try_to_lock);
  if (!lock || cancelled()) return nil;
  NSMutableDictionary *config = [@{@"file":file, @"context":history, @"persona":persona} mutableCopy];
  if (image) {
    if (!projector) return nil;
    config[@"image"] = [image base64EncodedStringWithOptions:0];
    config[@"projector"] = projector;
  }
  phub::AppleModel model(config);
  std::string grammar;
  if (actions && !phub::actionGrammar(actions, grammar)) return nil;
  if (!model.prepare(prompt, grammar)) return nil;
  NSMutableString *answer = [NSMutableString string];
  while (!cancelled()) {
    NSString *piece = model.next();
    if (!piece) return nil;
    if (!piece.length) return answer;
    [answer appendString:piece];
  }
#else
  (void)actions; (void)file; (void)projector; (void)image; (void)persona; (void)history; (void)prompt; (void)cancelled;
#endif
  return nil;
}

NSString *PHQwen(NSString *file, NSString *projector, NSData *image, NSString *persona,
                 NSArray<NSDictionary<NSString *, NSString *> *> *history, NSString *prompt, BOOL (^cancelled)(void)) {
  return generate(file, projector, image, nil, persona, history, prompt, cancelled);
}

NSString *PHRunGame(NSString *file, NSString *persona, NSString *prompt,
                    NSArray<NSString *> *actions, BOOL (^cancelled)(void)) {
  return PHRunLocal(prompt, ^NSString *(NSString *request) {
    if (cancelled() || ![request isEqual:prompt]) return nil;
    return generate(file, nil, nil, actions, persona, @[], request, cancelled);
  });
}

NSString *PHRunScore(NSString *file, NSString *command, NSString *(^model)(NSString *, NSString *),
                     NSDictionary<NSString *, NSNumber *> *(^read)(void), BOOL (^cancelled)(void)) {
#if PHUB_RIG_IOS
  phub::ScoreProtocol protocol;
#if PHUB_VISION
  std::unique_lock<std::mutex> lock(gate, std::defer_lock);
  if (file && !lock.try_lock()) return nil;
  phub::AppleModel local(file ? @{@"file":file, @"context":@[]} : @{});
  local.scoring = true;
#else
  if (file) return nil;
#endif
  auto infer = [&](NSString *instruction, NSString *prompt, const std::string &grammar) -> NSString * {
    if (cancelled()) return nil;
#if PHUB_VISION
    if (file) {
      if (!local.prepare(prompt, grammar, instruction)) return nil;
      NSMutableString *answer = [NSMutableString string];
      while (!cancelled()) {
        NSString *piece = local.next();
        if (!piece) return nil;
        if (!piece.length) return answer;
        [answer appendString:piece];
      }
      return nil;
    }
#else
    (void)grammar;
#endif
    return model(instruction, prompt);
  };
  auto handle = [&](NSDictionary *event) -> NSDictionary * {
    if (cancelled()) return nil;
    return protocol.scoreExchange(event, infer, [&](NSDictionary *) { return read(); });
  };
  auto callback = [](void *opaque, const uint8_t *bytes, size_t size, uint8_t *out, size_t capacity) -> ptrdiff_t {
    @autoreleasepool {
      NSDictionary *reply = (*static_cast<decltype(handle) *>(opaque))(phub::decode(bytes, size));
      if (!reply) return -1;
      NSData *encoded = [NSJSONSerialization dataWithJSONObject:reply options:0 error:nil];
      if (!encoded || encoded.length > capacity) return -1;
      memcpy(out, encoded.bytes, encoded.length);
      return encoded.length;
    }
  };
  if (![PH_LOCAL_COMMANDS containsObject:command]) return nil;
  NSData *input = [NSJSONSerialization dataWithJSONObject:@{@"mode":@"score",@"prompt":command}
                                                  options:0 error:nil];
  if (!input.length) return nil;
  std::vector<uint8_t> out(RigLimit);
  ptrdiff_t length = phub_rig_run((const uint8_t *)input.bytes, input.length, &handle, callback, out.data(), out.size());
  if (length <= 0 || cancelled() || !protocol.answered) return nil;
  NSString *answer = phub::decode(out.data(), length)[@"text"];
  return [answer isEqual:[protocol.receipt[@"score"] stringValue]] ? answer : nil;
#else
  (void)file; (void)command; (void)model; (void)read; (void)cancelled;
  return nil;
#endif
}
