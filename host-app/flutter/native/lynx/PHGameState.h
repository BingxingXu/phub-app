#pragma once
#import <Foundation/Foundation.h>
#include "../../../native/rig-runtime/rig.h"

namespace phub {
// One private state per agent, and a separate one per Godot publication
// channel. Only the native main queue advances it. Never return it to a page.
class GameState {
    NSDictionary *state = nil;
    bool failed = false;
public:
    GameState() = default;
    GameState(const GameState &) = delete;
    GameState &operator=(const GameState &) = delete;

    NSDictionary *step(decltype(&phub_game_run) run, NSString *action, NSDictionary *fields = nil) {
        NSCAssert(NSThread.isMainThread, @"game session queue");
        if (!run || failed) return nil;
        // A transport or ABI failure must not reset the rate limit or leave
        // the previous ballot usable. A policy rejection still advances state.
        failed = true;
        NSMutableDictionary *request = fields ? fields.mutableCopy : [NSMutableDictionary dictionary];
        request[@"op"] = @"session";
        request[@"action"] = action;
        request[@"state"] = state ?: @{};
        if (![NSJSONSerialization isValidJSONObject:request]) return nil;
        NSData *input = [NSJSONSerialization dataWithJSONObject:request options:NSJSONWritingWithoutEscapingSlashes error:nil];
        if (!input.length || input.length > RigLimit) return nil;
        NSMutableData *out = [NSMutableData dataWithLength:32768];
        ptrdiff_t size = run((const uint8_t *)input.bytes,input.length,nullptr,nullptr,nullptr,
                             (uint8_t *)out.mutableBytes,out.length);
        if (size <= 0 || (size_t)size > out.length) return nil;
        out.length = size;
        id reply = [NSJSONSerialization JSONObjectWithData:out options:0 error:nil];
        if (![reply isKindOfClass:NSDictionary.class] || reply[@"error"] ||
            ![reply[@"state"] isKindOfClass:NSDictionary.class] ||
            ![reply[@"status"] isKindOfClass:NSString.class]) return nil;
        state = reply[@"state"];
        failed = false;
        NSMutableDictionary *result = [reply mutableCopy];
        [result removeObjectForKey:@"state"];
        return result;
    }
};
}
