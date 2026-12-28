#pragma once
#import <Foundation/Foundation.h>
#include <string>

namespace phub {
inline NSDictionary *decode(const void *data, size_t len) {
    id value = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:data length:len]
                                             options:0 error:nil];
    return [value isKindOfClass:NSDictionary.class] ? value : nil;
}

inline NSString *jsonText(id data) {
    NSData *encoded = [NSJSONSerialization dataWithJSONObject:data options:NSJSONWritingSortedKeys error:nil];
    return [[NSString alloc] initWithData:encoded encoding:NSUTF8StringEncoding];
}

inline bool integerInRange(id value, int maximum) {
    return [value isKindOfClass:NSNumber.class] &&
        CFGetTypeID((__bridge CFTypeRef)value) != CFBooleanGetTypeID() &&
        [value doubleValue] == [value intValue] && [value intValue] >= 0 && [value intValue] <= maximum;
}

// Only an explicit model choice can request a one-shot read. Require the
// second model response to match the authenticated local receipt exactly.
struct ScoreProtocol {
    NSString *callID = nil;
    NSDictionary *receipt = nil;
    bool answered = false;
    template<class Infer, class Read>
    NSDictionary *scoreExchange(NSDictionary *event, Infer infer, Read read) {
        if ([event[@"op"] isEqual:@"tool"]) {
            if (!callID || receipt || ![event isEqual:@{@"op":@"tool", @"name":@"score_get", @"args":@{}}]) return nil;
            NSDictionary *reply = read(event);
            if (reply.count != 2 || !integerInRange(reply[@"score"], 999) ||
                !integerInRange(reply[@"revision"], INT32_MAX)) return nil;
            receipt = reply;
            return receipt;
        }
        if (![event[@"op"] isEqual:@"model"] || answered) return nil;
        NSDictionary *body = event[@"body"];
        NSArray *messages = body[@"messages"];
        NSDictionary *last = messages.lastObject;
        if (!callID) {
            NSArray *tools = body[@"tools"];
            if (tools.count != 1 || ![tools.firstObject[@"function"][@"name"] isEqual:@"score_get"] ||
                ![last[@"role"] isEqual:@"user"] || ![PH_LOCAL_COMMANDS containsObject:last[@"content"]]) return nil;
            NSString *instruction = [NSString stringWithFormat:
                @"你负责选择本地工具。用户输入 %@ 表示读取当前数值。可用工具为 %@。"
                 "需要工具时输出 JSON 对象，包含 name 和 arguments。无需调用时 name 填 none。", last[@"content"], jsonText(tools)];
            // The local model selects the function; the grammar only fixes
            // structure. Never manufacture a call for a declined/unknown name.
            NSString *text = infer(instruction, last[@"content"],
                R"(root ::= "{\"name\":\"" [a-z_]{1,32} "\",\"arguments\":{}}")");
            NSData *raw = [text dataUsingEncoding:NSUTF8StringEncoding];
            NSDictionary *choice = raw.length ? decode(raw.bytes, raw.length) : nil;
            if (![choice isEqual:@{@"name":@"score_get", @"arguments":@{}}]) return nil;
            callID = NSUUID.UUID.UUIDString;
            NSDictionary *function = @{@"name":choice[@"name"], @"arguments":jsonText(choice[@"arguments"])};
            NSDictionary *tool = @{@"id":callID, @"type":@"function", @"function":function};
            NSDictionary *message = @{@"role":@"assistant", @"content":NSNull.null, @"tool_calls":@[tool]};
            return @{@"id":@"local", @"model":@"local", @"created":@0, @"object":@"chat.completion",
                     @"choices":@[@{@"index":@0, @"message":message, @"finish_reason":@"tool_calls"}]};
        }
        if (!receipt || ![last[@"role"] isEqual:@"tool"] || ![last[@"tool_call_id"] isEqual:callID] ||
            ![last[@"content"] isKindOfClass:NSString.class]) return nil;
        NSData *result = [last[@"content"] dataUsingEncoding:NSUTF8StringEncoding];
        if (![decode(result.bytes, result.length) isEqual:receipt]) return nil;
        NSString *text = infer(@"只提取工具回执 JSON 中 score 的值，按十进制原样输出，不要输出 revision。",
                               last[@"content"], R"(root ::= "0" | [1-9] [0-9]? [0-9]?)");
        if (![text isEqual:[receipt[@"score"] stringValue]]) return nil;
        answered = true;
        return @{@"local":text};
    }

};
} // namespace phub
