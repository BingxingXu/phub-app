#include "PublicState.h"
#include <cassert>

int main() {
    @autoreleasepool {
        phub::Publication probe;
        assert(!probe.accept(@{@"publicStateVersion":@3,@"seq":@1,@"paused":@NO,@"actions":@[],@"room":@"gate"}));
        assert(probe.accept(@{@"publicStateVersion":@2,@"seq":@1,@"paused":@NO,@"actions":@[],@"room":@"gate"}));
        assert([probe.fields isEqual:@{@"room":@"gate"}]);
        PublicState state(-1);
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
    }
}
