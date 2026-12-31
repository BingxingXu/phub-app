#pragma once
#import "../lynx/PHGameAgent.h"
#include "AgentPage.h"
#include <memory>

namespace phub {
// Only native controls grant access. A game can publish a ballot or emit
// an event but cannot start listening, grant a move, or choose a model.
struct GameControls : std::enable_shared_from_this<GameControls> {
    Publication &state;
    AgentPage &page;
    PHGameAgent *agent;
    BOOL (^foreground)();
    void (^send)(NSString *);
    void (^changed)(NSString *) = nil;
    bool listening = false, deciding = false;
    int64_t expected = 0;
    uint64_t ticket = 0;

    GameControls(Publication &publication, AgentPage &session, PHGameAgent *game,
                 BOOL (^active)(), void (^write)(NSString *))
        : state(publication), page(session), agent(game), foreground(active), send(write) {
        page.emit = ^NSString *(NSString *event, NSDictionary *context) {
            return [game submitEvent:event context:context];
        };
    }

    void change(NSString *notice = nil) { if (changed) changed(notice); }
    void stop(bool resume = true) {
        ++ticket;
        listening = deciding = false;
        bool waiting = expected != 0;
        expected = 0;
        [agent revoke];
        if (waiting || state.paused) state.resume();
        if (waiting && resume) send(@"resume");
        change();
    }
    void refreshCompanionAccess() {
        stop();
        [agent refreshCompanionAccess];
        change();
    }
    void close() {
        changed = nil;
        stop(false);
        [agent close];
        page.close();
    }
    void toggle() {
        if (listening || expected) { stop(); return; }
        if (!agent.companionAllowed || !foreground() || page.closed || !page.visible) return;
        // The host's explicit confirmation is valid for this page only.
        auto weak = weak_from_this();
        uint64_t current = ticket;
        [agent invoke:@"agentCompanion" arguments:@[@"start",@""] reply:^(NSDictionary *reply) {
            auto owner = weak.lock();
            if (!owner || owner->ticket != current || !owner->agent.companionAllowed) return;
            owner->listening = [reply[@"active"] boolValue];
            owner->change(owner->listening ? nil : @"陪玩未开启");
            owner->legacyEvent();
        }];
    }
    void wake(uint64_t current, bool choice, int64_t ms) {
        auto weak = weak_from_this();
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, ms*NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
            auto owner = weak.lock();
            if (!owner || owner->ticket != current || !owner->expected || owner->deciding != choice) return;
            const auto left = owner->state.remaining(owner->agent.companionAllowed && owner->foreground());
            if (left > 0) return owner->wake(current, choice, left);
            owner->stop();
            owner->change(choice ? @"操作超时" : @"暂停超时");
        });
    }
    void playOnce() {
        if (!agent.companionAllowed || expected || !foreground() || !page.visible || state.paused || !state.actions.count) return;
        [agent invoke:@"agentCompanion" arguments:@[@"invalidate",@""] reply:^(NSDictionary *){}];
        expected = state.arm();
        if (!expected) return;
        uint64_t current = ++ticket;
        send(@"pause");
        change();
        wake(current, false, state.timeoutMs);
    }
    void legacyEvent() {
        // V2 never implies an event. Stop deriving legacy feedback as soon
        // as the game emits explicitly, even when its first event is silent.
        if (!listening || state.versioned || page.explicitEvents || !page.visible || !foreground()) return;
        NSNumber *score = state.fields[@"score"];
        NSString *observation = state.fields[@"observation"];
        NSString *phase = state.fields[@"phase"];
        if (!integer(score) || ![observation isKindOfClass:NSString.class] || !observation.length ||
            [phase isEqual:@"menu"] || (!score.longLongValue && ![phase isEqual:@"end"])) return;
        NSString *event = [NSString stringWithFormat:@"玩家得分 %@。%@",score,observation];
        [agent submitEvent:event context:@{@"phase":phase ?: @"", @"score":score}];
    }
    void published() {
        if (!expected) {
            if (state.paused) stop();
            else { legacyEvent(); change(); }
            return;
        }
        if (deciding || !foreground() || !state.decision) {
            stop();
            return;
        }
        deciding = true;
        auto weak = weak_from_this();
        uint64_t current = ticket;
        wake(current, true, state.timeoutMs);
        NSDictionary *input = @{@"observation":state.fields[@"observation"], @"actions":state.actions};
        NSData *bytes = [NSJSONSerialization dataWithJSONObject:input options:0 error:nil];
        NSString *packet = [[NSString alloc] initWithData:bytes encoding:NSUTF8StringEncoding];
        [agent invoke:@"agentCompanion" arguments:@[@"act",packet] reply:^(NSDictionary *reply) {
            auto owner = weak.lock();
            if (!owner || owner->ticket != current) return;
            auto &game = owner->state;
            NSString *key = reply[@"actionId"];
            NSString *command = [reply[@"ok"] boolValue] && [key isKindOfClass:NSString.class]
                ? game.commit(owner->expected,key,owner->agent.companionAllowed && owner->foreground()) : nil;
            const bool legal = game.resume() && command != nil;
            owner->expected = 0;
            owner->deciding = false;
            ++owner->ticket;
            if (legal) owner->send(command);
            owner->send(@"resume");
            owner->change(legal ? nil : @"本次未操作");
        }];
    }
};
}
