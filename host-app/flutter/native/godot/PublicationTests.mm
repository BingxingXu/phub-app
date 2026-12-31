#include "PublicState.h"
#include <cassert>

int main() {
    @autoreleasepool {
        phub::Publication probe;
        assert(!probe.accept(@{@"publicStateVersion":@3,@"seq":@1,@"paused":@NO,@"actions":@[],@"room":@"gate"}));
        assert(probe.accept(@{@"publicStateVersion":@2,@"seq":@1,@"paused":@NO,@"actions":@[],@"room":@"gate"}));
        assert([probe.fields isEqual:@{@"room":@"gate"}]);
        phub::Publication ballot;
        auto offer = [&](int seq, BOOL paused, NSString *room, BOOL reverse = NO) {
            NSDictionary *a = @{@"id":@"a",@"label":@"A"}, *b = @{@"id":@"b",@"label":@"B"};
            return ballot.accept(@{@"seq":@(seq),@"paused":@(paused),@"observation":room,
                @"actions":reverse ? @[b,a] : @[a,b]});
        };
        assert(offer(1,NO,@"before"));
        assert(!offer(2,YES,@"before",YES)); // Same IDs in a different order.
        assert(offer(2,YES,@"before"));
        assert(!ballot.consume(2,@"b",false));
        assert(!ballot.consume(2,@"b",true)); // Foreground loss disarms.
        assert(offer(3,NO,@"before"));
        assert(offer(4,YES,@"before"));
        assert(ballot.resume() && !ballot.consume(4,@"a",true));
        assert(offer(5,NO,@"before"));
        assert(offer(6,YES,@"before"));
        assert(!offer(6,YES,@"before"));
        assert(!ballot.consume(6,@"a",true)); // Rejected publications still advance private state.
        assert(offer(7,NO,@"before"));
        assert(offer(8,YES,@"before"));
        assert(!ballot.consume(7,@"a",true));
        assert(ballot.consume(8,@"a",true));
        assert(!ballot.consume(8,@"b",true));
        assert(ballot.resume() && offer(9,NO,@"after")); // The committed move can change the scene.
        assert(!offer(10,YES,@"before"));
        assert(!ballot.accept(@{@"seq":@10.0,@"paused":@NO,@"actions":@[]}));
        assert(!ballot.accept(@{@"seq":@10,@"paused":@NO,@"actions":@[],@"state":@{@"serial":@42}}));
        assert(ballot.revision == 9);

        phub::GameState turn;
        auto begin = [&](int now, NSString *task) {
            return turn.step(phub_game_run,@"begin",@{@"task":task,@"active":@YES,
                @"nowMs":@(now),@"ttlMs":@1000});
        };
        auto finish = [&](NSNumber *ticket, int now, BOOL active) {
            return turn.step(phub_game_run,@"finish",@{@"ticket":ticket,@"active":@(active),@"nowMs":@(now)})[@"status"];
        };
        NSDictionary *first = begin(100,@"companion");
        assert(!first[@"state"] && [first[@"status"] isEqual:@"accepted"]);
        assert([begin(101,@"decision")[@"status"] isEqual:@"busy"]);
        assert([turn.step(phub_game_run,@"cancel")[@"status"] isEqual:@"accepted"]);
        assert([begin(110,@"companion")[@"status"] isEqual:@"rate_limited"]);
        NSNumber *next = begin(110,@"decision")[@"ticket"];
        assert([finish(first[@"ticket"],111,YES) isEqual:@"stale"]);
        assert([finish(next,1110,YES) isEqual:@"expired"]);
        assert([finish(begin(1120,@"decision")[@"ticket"],1121,NO) isEqual:@"inactive"]);
        assert([finish(begin(1130,@"decision")[@"ticket"],1131,YES) isEqual:@"accepted"]);

        PublicState state(nullptr);
        auto publish = [&](int revision, BOOL paused, id room, NSArray *actions = @[]) {
            state.publish(@{@"seq":@(revision), @"paused":@(paused), @"actions":actions, @"room":room});
        };
        publish(1,YES,@"garden");
        publish(1,NO,@"garden",@[@"move"]);
        publish(1,NO,@{@"nested":@1});
        assert(!state.ready);
        publish(1,NO,@"garden");
        assert(state.ready && state.revision == 1 && state.page.visible);
        publish(1,NO,@"attic");
        publish(2,YES,@"attic");
        assert(!state.paused && state.revision == 1);
        publish(2,YES,@"garden");
        assert(state.paused && !state.page.visible);
        publish(3,NO,@"attic");
        assert(state.paused && state.revision == 2);
        publish(3,NO,@"garden");
        publish(4,NO,@"attic");
        assert(!state.paused && state.page.visible && state.revision == 4);
        puts("PASS private Apple Rust sessions, ticket expiry, cancellation and strict one-shot ballots");
    }
}
