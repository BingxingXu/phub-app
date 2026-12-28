#import "AgentPage.h"
#include <cassert>

int main(int argc, const char **argv) {
    @autoreleasepool {
        assert(argc == 2);
        NSData *json = [NSData dataWithContentsOfFile:@(argv[1])];
        NSDictionary *fixture = [NSJSONSerialization JSONObjectWithData:json options:0 error:nil];
        assert(fixture);
        phub::AgentPage page;
        int64_t seq = 0;
        auto packet = [&](NSString *kind, NSDictionary *data) {
            return @{@"id":@(++seq), @"v":@1, @"op":kind, @"data":data};
        };
        auto expect = [&](NSString *kind, NSDictionary *data, NSString *status) {
            auto request = packet(kind, data);
            auto reply = page.receive(request);
            assert([reply[@"status"] isEqual:status]);
            assert([reply[@"id"] isEqual:request[@"id"]]);
            assert([reply[@"type"] isEqual:@"agent_result"]);
        };
        expect(@"init", @{@"version":@1}, @"closed");
        page.visible = true;
        expect(@"init", fixture[@"unknownConfig"], @"invalid_argument");
        expect(@"init", fixture[@"tooLarge"][@"config"], @"too_large");
        expect(@"init", fixture[@"unicodeBoundary"][@"config"], @"ok");
        assert([page.confirmed(@{@"id":@(seq),@"status":@"ok"}) isEqual:@"init"]);
        assert(!page.confirmed(@{@"id":@(seq),@"status":@"ok"}));
        assert([page.receive(@{@"id":@(seq),@"v":@1,@"op":@"init",@"data":@{@"version":@1}})[@"status"]
                isEqual:@"invalid_argument"]);
        expect(@"updateContext", fixture[@"unicodeBoundary"][@"context"], @"ok");
        for (NSString *key in fixture[@"reservedKey"])
            expect(@"updateContext", @{key:@1}, @"invalid_argument");
        for (NSString *group in @[@"contextKeyCount", @"jsonBoundary"]) {
            expect(@"updateContext", fixture[group][@"accepted"], @"ok");
            expect(@"updateContext", fixture[group][@"rejected"], @"too_large");
        }
        expect(@"updateContext", @{@"hp":@(NAN)}, @"invalid_argument");
        expect(@"updateContext", @{@"hp":@[ @1 ]}, @"invalid_argument");
        for (NSDictionary *row in fixture[@"fullReplace"]) expect(@"updateContext", row, @"ok");
        assert([page.snapshot isEqual:[fixture[@"fullReplace"] lastObject]]);
        expect(@"updateContext", fixture[@"emptyReset"], @"ok");
        assert(page.snapshot.count == 0);
        expect(@"emit", @{@"event":@"game.start"}, @"inactive");
        expect(@"emit", @{@"event":@"game.start", @"silent":@1}, @"invalid_argument");
        expect(@"updateContext", @{@"score":@3}, @"ok");
        __block NSString *last = nil;
        auto progress = ^BOOL(NSString *frame) { last = frame; return YES; };
        auto send = [&](NSDictionary *value, NSString *status) {
            auto reply = page.receive(packet(@"setRecentProgress", value), progress);
            assert([reply[@"status"] isEqual:status]);
        };
        send(@{@"percent":@0}, @"ok");
        assert([last isEqual:@"p0"]);
        send(@{@"current":@1,@"total":@12}, @"ok");
        send(@{@"current":@2,@"total":@1}, @"invalid_argument");
        send(@{@"percent":@YES}, @"invalid_argument");
        send(@{@"percent":@10,@"text":@"secret"}, @"invalid_argument");
        send(@{@"clear":@1}, @"invalid_argument");
        assert([last isEqual:@"r1/12"] && [page.snapshot[@"score"] isEqual:@3]);
        send(@{@"clear":@YES}, @"ok");
        assert([last isEqual:@"c"]);
        page.hide();
        send(@{@"percent":@75}, @"closed");
        assert([last isEqual:@"c"]);
        assert(!page.snapshot);
        assert(!page.confirmed(@{@"id":@(seq),@"status":@"ok"}));
        expect(@"updateContext", @{@"score":@4}, @"closed");
        page.visible = true;
        expect(@"updateContext", @{@"score":@5}, @"ok");
        page.close();
        assert(!page.snapshot && !page.config && !page.pending.count);
        expect(@"init", @{@"version":@1}, @"closed");
        puts("Agent context validation, replay guard, lifecycle and inactive events passed");
    }
}
