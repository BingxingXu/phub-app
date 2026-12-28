// Force a real AppKit focus round trip between a VM step and its UI commit.
// Included only by check-phaser-window.sh --switch-focus.
#import <Cocoa/Cocoa.h>
#include "phub_phaser.h"

static PhStatus stepAndSwitchFocus(PhGame *game, int64_t time, const PhInput *events,
                                   size_t count, PhFrame *frame) {
  const auto status = ph_step(game, time, events, count, frame);
  dispatch_async(dispatch_get_main_queue(), ^{
    static bool switched = false;
    NSWindow *gameWindow = NSApp.keyWindow;
    if (switched || !gameWindow) return;
    switched = true;
    NSWindow *other = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, 120, 80)
        styleMask:NSWindowStyleMaskTitled backing:NSBackingStoreBuffered defer:NO];
    other.releasedWhenClosed = NO;
    [other makeKeyAndOrderFront:nil];
    assert(other.keyWindow && !gameWindow.keyWindow);
    [gameWindow makeKeyAndOrderFront:nil];
    assert(gameWindow.keyWindow);
    [other close];
    puts("PHUB focus round trip");
    fflush(stdout);
  });
  return status;
}

#define ph_step stepAndSwitchFocus
