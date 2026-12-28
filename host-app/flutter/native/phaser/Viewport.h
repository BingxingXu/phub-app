#pragma once
#import <Cocoa/Cocoa.h>
#include <optional>

struct Viewport {
  NSRect frame;
  CGFloat scale;
  Viewport(NSRect bounds, NSSize canvas) {
    scale = MIN(bounds.size.width / canvas.width, bounds.size.height / canvas.height);
    auto width = canvas.width * scale, height = canvas.height * scale;
    frame = NSMakeRect(NSMidX(bounds) - width / 2, NSMidY(bounds) - height / 2, width, height);
  }
  std::optional<NSPoint> map(NSPoint p) const {
    if (scale <= 0 || !NSPointInRect(p, frame)) return std::nullopt;
    return NSMakePoint((p.x - frame.origin.x) / scale, (p.y - frame.origin.y) / scale);
  }
};
