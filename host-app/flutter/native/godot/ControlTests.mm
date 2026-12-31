#import "GameControls.h"
#include <cassert>

// Simulate only an asynchronous ballot result. Production lifecycle,
// publication validation, admission, and ID checks run unmodified.
@interface DeferredGame : PHGameAgent
@property(nonatomic,copy) PHGameAnswer decision;
@property(nonatomic) int emissions;
@property(nonatomic) BOOL blocked;
@end
@implementation DeferredGame
- (BOOL)companionAllowed { return !self.blocked; }
- (void)invoke:(NSString *)method arguments:(NSArray<NSString *> *)args reply:(PHGameAnswer)reply {
    assert([method isEqual:@"agentCompanion"]);
    if ([args.firstObject isEqual:@"act"]) self.decision = reply;
    else reply(@{@"ok":@YES, @"active":@YES});
}
- (NSString *)submitEvent:(NSString *)event context:(NSDictionary *)context {
    assert(event.length && context);
    ++self.emissions;
    return @"accepted";
}
@end

int main() {
    @autoreleasepool {
        phub::AgentPage page;
        phub::Publication state;
        __block BOOL visible = YES;
        auto foreground = ^BOOL { return visible; };
        DeferredGame *game = [[DeferredGame alloc] initWithContents:NSBundle.mainBundle.bundleURL
            foreground:foreground consent:^(NSString *,void (^answer)(BOOL)){ answer(NO); }];
        NSMutableArray *writes = [NSMutableArray array];
        auto control = std::make_shared<phub::GameControls>(state,page,game,foreground,^(NSString *line) {
            [writes addObject:line];
        });
        NSDictionary *option = @{@"id":@"move",@"label":@"移动"};
        NSArray *actions = @[option];
        auto publish = [&](int seq, BOOL paused, NSArray *list, BOOL v2 = YES) {
            NSMutableDictionary *row = [@{@"seq":@(seq), @"paused":@(paused), @"actions":list,
                 @"score":@2, @"observation":@"前方开阔"} mutableCopy];
            if (v2) row[@"publicStateVersion"] = @2;
            if (!state.accept(row)) return false;
            if (paused) page.hide(); else page.visible = true;
            control->published();
            return true;
        };
        assert(!publish(1,NO,@[option,option]));
        assert(!publish(1,NO,@[@{@"id":@"exit\n",@"label":@"fake"}]));
        assert(!publish(1,NO,@[@{@"id":@"move",@"label":@" "}]));
        assert(publish(1,NO,actions) && !writes.count && !game.decision);
        control->toggle();
        assert(control->listening && game.emissions == 0); // V2 is explicit only.
        NSDictionary *packet = @{@"id":@1,@"v":@1,@"op":@"emit",@"data":@{@"event":@"完成"}};
        assert([page.receive(packet)[@"status"] isEqual:@"accepted"] && game.emissions == 1);
        assert([page.receive(packet)[@"status"] isEqual:@"invalid_argument"]);
        assert(!publish(2,YES,@[])); // A rejected publication revokes a pending move.
        control->playOnce();
        control->playOnce();
        assert(writes.count == 1 && [writes.firstObject isEqual:@"pause"]);
        assert(!game.decision && publish(2,YES,actions) && game.decision);
        NSDictionary *ok = @{@"ok":@YES,@"actionId":@"move"};
        game.decision(ok);
        game.decision(ok);
        assert(writes.count == 3 && [writes.lastObject isEqual:@"resume"]);
        NSDictionary *act = [NSJSONSerialization JSONObjectWithData:[writes[1] dataUsingEncoding:NSUTF8StringEncoding]
                                                            options:0 error:nil];
        assert(([act isEqual:@{@"type":@"act",@"seq":@2,@"id":@"move"}]));
        assert(publish(3,NO,actions));
        control->playOnce();
        assert(publish(4,YES,actions));
        game.decision(@{@"ok":@YES,@"actionId":@"not-on-ballot"});
        assert(writes.count == 5 && [writes.lastObject isEqual:@"resume"]);
        assert(publish(5,NO,actions));
        control->playOnce();
        assert(publish(6,YES,actions));
        PHGameAnswer late = game.decision;
        visible = NO;
        control->stop();
        visible = YES;
        late(ok);
        assert(writes.count == 7 && !control->listening);
        assert(publish(7,NO,actions));
        control->playOnce();
        assert(publish(8,NO,actions)); // Changed before pause acknowledgement.
        late(ok);
        assert(writes.count == 9 && [writes.lastObject isEqual:@"resume"]);
        assert(publish(9,NO,actions,NO));
        control->toggle();
        assert(game.emissions == 1); // Explicit event takes precedence.
        control->playOnce();
        assert(publish(10,YES,actions,NO));
        PHGameAnswer revoked = game.decision;
        game.blocked = YES;
        control->refreshCompanionAccess();
        assert(publish(11,NO,actions,NO));
        control->toggle();
        control->playOnce();
        assert(!control->listening && !control->expected && writes.count == 11);
        game.blocked = NO;
        control->refreshCompanionAccess();
        revoked(ok);
        assert(!control->listening && writes.count == 11 && [writes.lastObject isEqual:@"resume"]);
        control->close();
        assert(page.closed && !page.emit);
        phub::Publication legacy;
        phub::AgentPage legacyPage;
        auto second = std::make_shared<phub::GameControls>(legacy,legacyPage,game,foreground,^(NSString *){});
        legacyPage.visible = true;
        assert((legacy.accept(@{@"seq":@1,@"paused":@NO,@"actions":@[],@"observation":@"前方开阔",@"score":@2})));
        second->listening = true;
        second->published();
        assert(game.emissions == 2);
        second->close();
        puts("PASS Godot V2 events, one-shot pause/act/resume, stale and illegal choices, revoke and close");
    }
}
