// One short-lived turn per process. Network credentials stay in the parent.
#import <Foundation/Foundation.h>
#include "rig.h"
#include <vector>
#if !PHUB_CLOUD_ONLY
#include "apple-model.h"
#endif
#include "../../flutter/native/distribution/generated/Engines.h"
#include "apple-score.h"
#include "apple-chat.h"
#include <iostream>

namespace {
using phub::decode;

NSDictionary *readFrame() {
    std::string line;
    if (!std::getline(std::cin, line) || line.size() > RigLimit) return nil;
    return decode(line.data(), line.size());
}

bool emit(NSDictionary *frame) {
    NSData *data = [NSJSONSerialization dataWithJSONObject:frame options:0 error:nil];
    if (!data || data.length > RigLimit) return false;
    std::cout.write(static_cast<const char *>(data.bytes), data.length) << std::endl;
    return std::cout.good();
}

#if PHUB_CLOUD_ONLY
struct Turn {
    explicit Turn(NSDictionary *config) : request(config) {}
    NSDictionary *request;
    bool ended = false;

    bool prepare(NSString *prompt) {
        return emit(@{@"op":@"model", @"prompt":prompt});
    }
#else
using phub::actionGrammar;

struct Turn : phub::AppleModel, phub::ScoreProtocol {
    using phub::AppleModel::AppleModel;
    std::string actions;

    bool prepare(NSString *prompt, const std::string &grammar, NSString *instruction = nil) {
        if (!request[@"file"]) return emit(@{@"op":@"model", @"prompt":prompt});
        return AppleModel::prepare(prompt, grammar, instruction);
    }

#endif
    NSString *next() {
#if !PHUB_CLOUD_ONLY
        if (ctx) return AppleModel::next();
#endif
        NSDictionary *frame = readFrame();
        if ([frame[@"end"] isEqual:@YES]) return @"";
        return [frame[@"text"] isKindOfClass:NSString.class] ? frame[@"text"] : nil;
    }

#if !PHUB_CLOUD_ONLY
    NSString *infer(NSString *instruction, NSString *prompt, const std::string &grammar) {
        if (!prepare(prompt, grammar, instruction)) return nil;
        NSMutableString *answer = [NSMutableString string];
        while (true) {
            NSString *piece = next();
            if (!piece) return nil;
            if (!piece.length) return answer;
            [answer appendString:piece];
        }
    }

    bool prepare(NSString *prompt) { return prepare(prompt, actions); }
#endif
    NSDictionary *exchange(NSDictionary *event) {
#if !PHUB_CLOUD_ONLY
        if (scoring) return scoreExchange(event,
            [this](NSString *instruction, NSString *prompt, const std::string &grammar) {
                return infer(instruction, prompt, grammar);
            }, [](NSDictionary *request) -> NSDictionary * { return emit(request) ? readFrame() : nil; });
#endif
        NSString *op = event[@"op"];
        if ([op isEqual:@"model"]) {
            NSString *prompt = PHChatPrompt([event[@"body"][@"messages"] lastObject][@"content"], request[@"imageBase64"]);
            return [prompt isKindOfClass:NSString.class] && prepare(prompt) ? @{} : nil;
        }
        if ([op isEqual:@"delta"]) return emit(event) ? @{@"continue":@YES} : nil;
        if (![op isEqual:@"next"]) return nil;
        if (ended) return @{};
        NSString *text = next();
        if (!text) return nil;
        ended = !text.length;
        NSDictionary *choice = @{@"index":@0, @"delta":ended ? @{} : @{@"content":text},
                                 @"finish_reason":ended ? @"stop" : NSNull.null};
        NSDictionary *chunk = @{@"id":@"phub", @"model":@"phub", @"created":@0,
                                @"object":@"chat.completion.chunk", @"choices":@[choice]};
        NSData *json = [NSJSONSerialization dataWithJSONObject:chunk options:0 error:nil];
        NSString *sse = [NSString stringWithFormat:@"data: %@\n\n%@",
            [[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding], ended ? @"data: [DONE]\n\n" : @""];
        return @{@"sse":sse};
    }
};

ptrdiff_t exchange(void *ctx, const uint8_t *input, size_t length, uint8_t *output, size_t cap) {
    @autoreleasepool {
        NSDictionary *reply = static_cast<Turn *>(ctx)->exchange(decode(input, length));
        if (!reply) return -1;
        NSData *data = [NSJSONSerialization dataWithJSONObject:reply options:0 error:nil];
        if (!data || data.length > cap) return -1;
        memcpy(output, data.bytes, data.length);
        return data.length;
    }
}
}

int main() {
    @autoreleasepool {
        Turn turn{readFrame()};
#if PHUB_CLOUD_ONLY
        // Never forward local inference, benchmark or score requests to the network.
        if (turn.request[@"file"] || turn.request[@"actions"] || turn.request[@"image"] ||
            turn.request[@"projector"] || (turn.request[@"mode"] && ![turn.request[@"mode"] isEqual:@"stream"])) return 1;
#else
        if ([turn.request[@"mode"] isEqual:@"benchmark"]) {
            NSString *path = turn.request[@"file"];
            if (turn.request.count != 2 || ![path isKindOfClass:NSString.class] || !path.isAbsolutePath) return 1;
            try {
                const auto speed = phub::benchmark(path.fileSystemRepresentation, [] { return false; });
                if (!speed.count) return 2;
                return emit(@{@"count":@(speed.count), @"firstMs":@(speed.firstMs), @"rate":@(speed.rate)}) ? 0 : 3;
            } catch (...) { return 2; }
        }
#endif
        NSString *prompt = turn.request[@"prompt"];
        if (![prompt isKindOfClass:NSString.class] || !prompt.length) return 1;
        NSString *mode = turn.request[@"mode"] ?: @"stream";
#if !PHUB_CLOUD_ONLY
        turn.scoring = [mode isEqual:@"score"];
        if (turn.request[@"image"] || turn.request[@"projector"]) {
#if PHUB_VISION
            if (turn.scoring || turn.request[@"actions"] || !turn.request[@"file"] ||
                ![turn.request[@"image"] isKindOfClass:NSString.class] ||
                ![turn.request[@"projector"] isKindOfClass:NSString.class]) return 1;
#else
            return 1;
#endif
        }
        if (turn.scoring) {
            if (![PH_LOCAL_COMMANDS containsObject:prompt] || ![turn.request[@"file"] isKindOfClass:NSString.class] ||
                ![turn.request[@"context"] isEqual:@[]] || turn.request[@"actions"]) return 1;
        } else if (![mode isEqual:@"stream"]) return 1;
        if (turn.request[@"actions"] && (!turn.request[@"file"] ||
            !actionGrammar(turn.request[@"actions"], turn.actions))) return 1;
#endif
        NSMutableDictionary *payload = [@{@"mode":mode, @"prompt":prompt} mutableCopy];
        if (NSString *jpeg = turn.request[@"imageBase64"]) {
            if (turn.request[@"file"] || ![jpeg isKindOfClass:NSString.class]) return 1;
            payload[@"imageBase64"] = jpeg;
        }
        NSData *input = [NSJSONSerialization dataWithJSONObject:payload options:NSJSONWritingWithoutEscapingSlashes error:nil];
        std::vector<uint8_t> out(RigLimit);
        auto n = phub_rig_run((const uint8_t *)input.bytes, input.length, &turn, exchange, out.data(), out.size());
        if (n <= 0) return 2;
        NSString *answer = decode(out.data(), n)[@"text"];
        if (![answer isKindOfClass:NSString.class] || !answer.length) return 3;
#if !PHUB_CLOUD_ONLY
        if (!turn.actions.empty() && ![turn.request[@"actions"] containsObject:answer]) return 3;
        if (turn.scoring && (!turn.answered || ![answer isEqual:[turn.receipt[@"score"] stringValue]])) return 3;
#endif
        return emit(@{@"op":@"done", @"text":answer}) ? 0 : 4;
    }
}
