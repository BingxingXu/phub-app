#pragma once
#import <UIKit/UIKit.h>

// Main thread only. The dynamic library owns the process-wide engine and
// rendering layer. The host owns the one active game task and its permissions.
struct PHGodotAPI {
    bool (*attach)(UIView *view, NSURL *pack, NSURL *script, void *extension);
    void (*resize)(UIView *view);
    void (*touch)(int64_t slot, UITouchPhase phase, CGPoint position, CGPoint previous,
                  double pressure, bool doubleTap);
    void (*visible)(bool active);
    bool (*iterate)();
    void (*detach)();
};
extern "C" const PHGodotAPI *PHGodotV1();
