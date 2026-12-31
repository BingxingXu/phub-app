#pragma once
#import "../apple/PHRigAccess.h"

namespace phub {
// The game chooses only its local reply id. Never use it as a transport
// nonce, a scope, or a native command.
struct RigPage {
    BOOL (^foreground)() = nil;
    void (^write)(NSString *) = nil;
    void (^request)(NSString *, NSString *) = nil;
    NSString *prompt = nil;
    NSNumber *consent = nil;
    NSMutableDictionary<NSString *,NSString *> *pending = [NSMutableDictionary dictionary];
    NSMutableDictionary<NSString *,NSNumber *> *expires = [NSMutableDictionary dictionary];

    void reply(NSString *key, NSDictionary *result) {
        if (!write || !key) return;
        NSData *bytes = [NSJSONSerialization dataWithJSONObject:@{@"type":@"rig_v3",@"id":key,@"result":result}
            options:NSJSONWritingWithoutEscapingSlashes error:nil];
        if (!bytes || bytes.length >= 65536) {
            bytes = [NSJSONSerialization dataWithJSONObject:@{@"type":@"rig_v3",@"id":key,
                @"result":@{@"ok":@NO,@"error":@"too_large"}} options:0 error:nil];
        }
        write([[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding]);
    }

    void answer(BOOL allowed) {
        if (!prompt) return;
        NSString *key = prompt;
        prompt = nil;
        consent = @(allowed && foreground && foreground());
        reply(key,@{@"ok":@YES,@"granted":consent});
    }

    void receive(NSDictionary *packet, BOOL starting) {
        NSString *key = packet[@"id"], *raw = packet[@"raw"];
        if (packet.count != 2 || ![key isKindOfClass:NSString.class] || !key.length || key.length > 16 ||
            [key rangeOfString:@"[^0-9]" options:NSRegularExpressionSearch].location != NSNotFound) return;
        if (![raw isKindOfClass:NSString.class] || !foreground || !request || !write)
            return reply(key,@{@"ok":@NO,@"error":@"unavailable"});
        if ([raw isEqual:@"authorizeAgent"]) {
            if (!starting && !foreground()) return reply(key,@{@"ok":@NO,@"error":@"background"});
            if (consent) return reply(key,@{@"ok":@YES,@"granted":consent});
            if (prompt) return reply(key,@{@"ok":@NO,@"error":@"busy"});
            prompt = key; // The native UI can present this after the first frame.
            return;
        }
        if (!consent.boolValue || ![raw hasPrefix:@"v3:"]) return reply(key,@{@"ok":@NO,@"error":@"denied"});
        NSString *body = [raw substringFromIndex:3];
        NSData *bytes = [body dataUsingEncoding:NSUTF8StringEncoding];
        if (!bytes.length || bytes.length > 65536) return reply(key,@{@"ok":@NO,@"error":@"invalid_request"});
        if (!foreground() && !PHRigBackgroundOperation(bytes)) return reply(key,@{@"ok":@NO,@"error":@"background"});
        double now = NSProcessInfo.processInfo.systemUptime;
        for (NSString *nonce in expires.allKeys) {
            if (expires[nonce].doubleValue > now) continue;
            [pending removeObjectForKey:nonce];
            [expires removeObjectForKey:nonce];
        }
        if (pending.count >= 16) return reply(key,@{@"ok":@NO,@"error":@"busy"});
        NSString *nonce = NSUUID.UUID.UUIDString;
        pending[nonce] = key;
        expires[nonce] = @(now + 15);
        request(nonce,body);
    }

    void finish(NSString *nonce, NSData *bytes) {
        NSString *key = pending[nonce];
        if (!key) return;
        [pending removeObjectForKey:nonce];
        [expires removeObjectForKey:nonce];
        id value = bytes ? [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil] : nil;
        reply(key,[value isKindOfClass:NSDictionary.class] ? value : @{@"ok":@NO,@"error":@"runtime"});
    }

    void close() {
        foreground = nil;
        write = nil;
        request = nil;
        prompt = nil;
        consent = nil;
        [pending removeAllObjects];
        [expires removeAllObjects];
    }
};
}
