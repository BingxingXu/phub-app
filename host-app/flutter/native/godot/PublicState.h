#pragma once
#include "AgentPage.h"
#include <string>
#include <functional>

static std::function<void(const std::string&)> hostReport;

static void report(const char *event) {
    if (hostReport) { hostReport(std::string("PHUB ") + event + "\n"); return; }
    printf("PHUB %s\n", event);
    fflush(stdout);
}

struct PublicState : phub::Publication {
    bool transportFailed = false;
    bool engine = false;
    bool ready = false;
    bool first = false;
    std::function<bool(const std::string&)> channel;
    phub::AgentPage page;
    void (^published)(void) = nil;
    const std::string readyEvent;
    explicit PublicState(std::function<bool(const std::string&)> send, const char *bridge = "published"):
        channel(std::move(send)), readyEvent(std::string("bridge ") + bridge) {}

    bool send(const std::string &line) {
        return channel && channel(line + "\n");
    }

    void publish(NSDictionary *state) {
        bool wasPaused = paused;
        if (!accept(state)) return;
        if (paused != wasPaused) {
            if (paused) page.hide();
            else page.visible = true;
            report(paused ? "contextPaused" : "contextResumed");
        } else {
            if (!ready) {
                ready = true;
                page.visible = true;
                report(readyEvent.c_str());
            }
            report("published");
        }
        if (published) published();
    }

    void line(const std::string &s) {
        if (s == "PHUB_ENGINE 4.4.1") {
            engine = true;
            return;
        }
        if (!engine) return;
        const auto boundary = s.find(' ');
        if (boundary == std::string::npos) return;
        const auto op = s.substr(0,boundary);
        if (op != "PHUB_PUBLISH" && op != "PHUB_AGENT" && op != "PHUB_RECEIPT") return;
        NSString *raw = [[NSString alloc] initWithBytes:s.data()+boundary+1 length:s.size()-boundary-1
                                              encoding:NSUTF8StringEncoding];
        if (!raw.length || raw.length > 16384) return;
        id packet = [NSJSONSerialization JSONObjectWithData:[raw dataUsingEncoding:NSUTF8StringEncoding]
                                                    options:0 error:nil];
        if (![packet isKindOfClass:NSDictionary.class]) return;
        if (op == "PHUB_PUBLISH") publish(packet);
        if (op == "PHUB_AGENT") {
            NSDictionary *receipt = page.receive(packet, ^BOOL(NSString *frame) {
                report(("progress " + std::string(frame.UTF8String)).c_str());
                return YES;
            });
            NSData *data = [NSJSONSerialization dataWithJSONObject:receipt options:0 error:nil];
            if (!send(std::string((const char *)data.bytes,data.length))) transportFailed = true;
        }
        if (op == "PHUB_RECEIPT") {
            NSString *operation = page.confirmed(packet);
            if ([operation isEqual:@"init"]) report("contextReady");
            if ([operation isEqual:@"updateContext"]) report("contextUpdated");
        }
    }
};
