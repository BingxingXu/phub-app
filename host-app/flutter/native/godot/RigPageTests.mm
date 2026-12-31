#import "RigPage.h"
#include <cassert>

int main() {
    @autoreleasepool {
        phub::RigPage page;
        __block BOOL visible = YES;
        __block NSString *nonce = nil, *payload = nil;
        __block NSDictionary *result = nil;
        page.foreground = ^BOOL { return visible; };
        page.request = ^(NSString *tag,NSString *body) { nonce = tag; payload = body; };
        page.write = ^(NSString *reply) {
            NSData *data = [reply dataUsingEncoding:NSUTF8StringEncoding];
            assert(data.length < 65536);
            NSDictionary *parsed = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            assert([parsed[@"type"] isEqual:@"rig_v3"] && [parsed[@"id"] isEqual:@"1"]);
            result = parsed[@"result"];
        };
        auto *target = &page;
        auto request = ^(NSString *raw) {
            result = nil;
            target->receive(@{@"id":@"1",@"raw":raw},false);
        };
        NSString *run = @"v3:{\"op\":\"run\"}";
        request(run);
        assert([result[@"error"] isEqual:@"denied"] && !nonce);
        request(@"authorizeAgent");
        assert(page.prompt && !page.consent);
        request(run);
        assert([result[@"error"] isEqual:@"denied"] && !nonce);
        page.answer(YES);
        assert([result[@"granted"] boolValue]);
        request(@"pump");
        assert([result[@"error"] isEqual:@"denied"] && !nonce);
        visible = NO;
        request(run);
        assert([result[@"error"] isEqual:@"background"] && !nonce);
        request(@"v3:{\"op\":\"poll\"}");
        assert([payload isEqual:@"{\"op\":\"poll\"}"] && nonce.length == 36);
        page.finish(@"1",nil);
        assert(!result);
        page.finish(nonce,[@"{\"ok\":true}" dataUsingEncoding:NSUTF8StringEncoding]);
        assert([result[@"ok"] boolValue]);
        visible = YES;
        request(run);
        assert([payload isEqual:[run substringFromIndex:3]]);
        NSString *large = [@"x" stringByPaddingToLength:65536 withString:@"x" startingAtIndex:0];
        page.finish(nonce,[NSJSONSerialization dataWithJSONObject:@{@"value":large} options:0 error:nil]);
        assert([result[@"error"] isEqual:@"too_large"]);
        request(run);
        page.close();
        page.finish(nonce,nil);
        assert(!result && !page.consent);
        puts("PASS Apple Godot consent, foreground, nonce binding, bounded replies and close");
    }
}
