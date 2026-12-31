#pragma once
#import <Foundation/Foundation.h>
#include <cmath>
#import "../apple/PHRecentProgress.h"
#include "../lynx/PHGameState.h"
#include <TargetConditionals.h>
#include <dlfcn.h>
#include <cstring>

// Only fixed status markers and validated numeric progress leave this page.
// The transport never returns raw context to Dart.
namespace phub {
static bool number(id value) {
    return [value isKindOfClass:NSNumber.class] && CFGetTypeID((__bridge CFTypeRef)value) != CFBooleanGetTypeID();
}
static bool integer(id value) {
    return number(value) && !CFNumberIsFloatType((__bridge CFNumberRef)value);
}
static bool boolean(id value) {
    return value && CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID();
}
static NSUInteger points(NSString *s) {
    return [s lengthOfBytesUsingEncoding:NSUTF32LittleEndianStringEncoding] / 4;
}

static NSString *validateSnapshot(id value) {
    if (![value isKindOfClass:NSDictionary.class]) return @"invalid_argument";
    NSDictionary *raw = value;
    if (raw.count > 20) return @"too_large";
    for (NSString *key in raw) {
        if (!key.length || [@[@"__proto__", @"constructor", @"prototype"] containsObject:key])
            return @"invalid_argument";
        if (points(key) > 32) return @"too_large";
        id field = raw[key];
        if ([field isKindOfClass:NSString.class]) {
            if (points(field) > 128) return @"too_large";
        } else if (!boolean(field) && (!number(field) || !std::isfinite([field doubleValue]))) {
            return @"invalid_argument";
        }
    }
    NSData *json = [NSJSONSerialization dataWithJSONObject:raw options:NSJSONWritingWithoutEscapingSlashes error:nil];
    if (!json) return @"invalid_argument";
    if (points([[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding]) > 1024) return @"too_large";
    return nil;
}

// Only the validated public projection is available to native controls.
// The opaque authorization state never shares storage with a game snapshot.
struct Publication {
private:
    GameState session;
    NSDictionary *step(NSString *action, NSDictionary *fields = nil) {
#if TARGET_OS_IOS
        // NativeSmoke also builds this controller without the Rig framework.
        static auto run = reinterpret_cast<decltype(&phub_game_run)>(dlsym(RTLD_DEFAULT, "phub_game_run"));
#else
        auto run = &phub_game_run;
#endif
        return session.step(run,action,fields);
    }
public:
    int64_t revision = 0;
    bool paused = false, versioned = false, decision = false;
    int64_t timeoutMs = 0;
    int64_t remaining(bool active) {
        NSDictionary *reply = step(@"pilotPoll", @{@"active":@(active)});
        return [reply[@"remainingMs"] longLongValue];
    }
    int64_t arm() {
        NSDictionary *r = step(@"arm",@{@"active":@YES});
        if (![r[@"status"] isEqual:@"accepted"]) return 0;
        timeoutMs = [r[@"timeoutMs"] longLongValue];
        return [r[@"expected"] longLongValue];
    }
    NSString *commit(int64_t seq, NSString *key, bool active) {
        NSDictionary *r = step(@"commit",@{@"seq":@(seq),@"id":key,@"active":@(active)});
        if (![r[@"status"] isEqual:@"accepted"] || ![r[@"command"] isKindOfClass:NSDictionary.class]) return nil;
        NSData *bytes = [NSJSONSerialization dataWithJSONObject:r[@"command"] options:0 error:nil];
        return bytes ? [[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding] : nil;
    }
    NSArray *actions = nil;
    NSDictionary *fields = nil;

    bool accept(NSDictionary *snapshot) {
        // NSJSONSerialization would turn 1.0 into an integer on re-encoding.
        // Pass a rejected snapshot through Rust too, to disarm stale choices.
        if (!integer(snapshot[@"seq"]) || (snapshot[@"publicStateVersion"] && !integer(snapshot[@"publicStateVersion"])))
            snapshot = @{};
        NSDictionary *reply = step(@"publish",@{@"snapshot":snapshot,@"strict":@YES});
        if (![reply[@"status"] isEqual:@"accepted"] || ![reply[@"fields"] isKindOfClass:NSDictionary.class])
            return false;
        decision = [reply[@"decision"] boolValue];
        timeoutMs = [reply[@"timeoutMs"] longLongValue];
        versioned = snapshot[@"publicStateVersion"] != nil;
        actions = [[NSArray alloc] initWithArray:snapshot[@"actions"] copyItems:YES];
        fields = reply[@"fields"];
        revision = [snapshot[@"seq"] longLongValue];
        paused = [snapshot[@"paused"] boolValue];
        return true;
    }

    bool consume(int64_t seq, NSString *key, bool active) {
        NSDictionary *r = step(@"consume",@{@"seq":@(seq),@"id":key,@"active":@(active)});
        return [r[@"status"] isEqual:@"accepted"];
    }
    bool resume() { return [step(@"resume")[@"status"] isEqual:@"accepted"]; }
};

struct AgentPage {
    bool visible = false, closed = false;
    int64_t lastId = 0;
    bool explicitEvents = false;
    NSDictionary *config = nil;
    NSDictionary *snapshot = nil;
    NSString *(^emit)(NSString *, NSDictionary *) = nil;
    NSMutableDictionary *pending = [NSMutableDictionary dictionary];

    void hide() {
        visible = false;
        snapshot = nil;
        [pending removeAllObjects];
    }
    void close() {
        closed = true;
        hide();
        config = nil;
        emit = nil;
    }

    NSString *handle(NSString *op, NSDictionary *data) {
        if ([op isEqual:@"init"]) {
            if (!integer(data[@"version"]) || [data[@"version"] longLongValue] != 1) return @"invalid_argument";
            NSUInteger count = 0;
            for (NSString *key in data) {
                if ([key isEqual:@"version"]) continue;
                if (![@[@"description",@"rules",@"instructions"] containsObject:key] ||
                    ![data[key] isKindOfClass:NSString.class]) return @"invalid_argument";
                count += points(data[key]);
            }
            if (count > 1000) return @"too_large";
            config = [data copy];
            return @"ok";
        }
        if ([op isEqual:@"updateContext"]) {
            NSString *failure = validateSnapshot(data);
            if (failure) return failure;
            snapshot = [data copy];
            return @"ok";
        }
        if ([op isEqual:@"emit"]) {
            NSString *event = data[@"event"];
            if (![event isKindOfClass:NSString.class] ||
                ![event stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length)
                return @"invalid_argument";
            for (NSString *key in data)
                if (![@[@"event", @"context", @"silent"] containsObject:key]) return @"invalid_argument";
            if (points(event) > 256) return @"too_large";
            if (data[@"silent"] && !boolean(data[@"silent"])) return @"invalid_argument";
            if (data[@"context"]) {
                NSString *failure = validateSnapshot(data[@"context"]);
                if (failure) return failure;
                snapshot = [data[@"context"] copy];
            }
            explicitEvents = true;
            if (!emit || [data[@"silent"] boolValue]) return @"inactive";
            return emit(event, snapshot ?: @{});
        }
        return @"invalid_argument";
    }

    static NSString *progressFrame(NSDictionary *data) {
        if (data.count == 1 && boolean(data[@"clear"]) && [data[@"clear"] boolValue]) return @"c";
        NSString *frame = nil;
        if (data.count == 1 && integer(data[@"percent"]))
            frame = [NSString stringWithFormat:@"p%@", data[@"percent"]];
        if (data.count == 2 && integer(data[@"current"]) && integer(data[@"total"]))
            frame = [NSString stringWithFormat:@"r%@/%@", data[@"current"], data[@"total"]];
        return PHValidRecentProgress(frame) ? frame : nil;
    }

    NSDictionary *receive(NSDictionary *packet, BOOL (^progress)(NSString *) = nil) {
        NSNumber *seq = packet[@"id"];
        NSString *status = @"invalid_argument";
        if (!integer(seq) || seq.longLongValue <= 0 || seq.longLongValue > 9007199254740991LL) seq = @0;
        if (seq.longLongValue > lastId && packet.count == 4 && integer(packet[@"v"]) &&
            [packet[@"v"] longLongValue] == 1 && [packet[@"data"] isKindOfClass:NSDictionary.class] &&
            [packet[@"op"] isKindOfClass:NSString.class]) {
            lastId = seq.longLongValue;
            if (closed || !visible) status = @"closed";
            else if (pending.count >= 32) status = @"busy";
            else {
                if ([packet[@"op"] isEqual:@"setRecentProgress"]) {
                    NSString *frame = progressFrame(packet[@"data"]);
                    if (frame) status = progress && progress(frame) ? @"ok" : @"closed";
                } else status = handle(packet[@"op"], packet[@"data"]);
                if ([status isEqual:@"ok"]) pending[seq] = packet[@"op"];
            }
        }
        return @{@"type":@"agent_result", @"id":seq, @"status":status};
    }

    NSString *confirmed(NSDictionary *packet) {
        NSNumber *seq = packet[@"id"];
        if (closed || !visible || !integer(seq) || packet.count != 2) return nil;
        NSString *operation = pending[seq];
        [pending removeObjectForKey:seq];
        return [packet[@"status"] isEqual:@"ok"] ? operation : nil;
    }
};
}
