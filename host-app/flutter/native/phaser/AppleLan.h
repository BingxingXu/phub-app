#pragma once
#import <TargetConditionals.h>
#if TARGET_OS_IOS
#import <UIKit/UIKit.h>
#else
#import <Cocoa/Cocoa.h>
#endif
#include "../shared/lan_room.h"
#include <atomic>
#include <memory>

namespace phub {
using LanSend = void (^)(NSString *, NSString *);
using LanDecision = void (^)(BOOL);
using LanCancel = void (^)(void);
using LanAsk = LanCancel (^)(LanDecision);

inline bool validLanCommand(NSDictionary *packet) {
  if (![packet isKindOfClass:NSDictionary.class] || packet.count != 2) return false;
  NSString *op = packet[@"op"], *value = packet[@"value"];
  if (![op isKindOfClass:NSString.class] || ![value isKindOfClass:NSString.class] ||
      value.length > 960) return false;
  const auto size = [value lengthOfBytesUsingEncoding:NSUTF8StringEncoding];
  if (size > 960 || !value.UTF8String || strlen(value.UTF8String) != size) return false;
  if ([op isEqual:@"data"]) return size != 0;
  if ([op isEqual:@"join"]) return LanRoom::valid_address(value.UTF8String);
  return !size && ([op isEqual:@"host"] || [op isEqual:@"scan"] || [op isEqual:@"close"]);
}

#if TARGET_OS_IOS
using LanView = UIView;
#else
using LanView = NSView;
#endif

inline LanAsk askForLan(LanView *source, NSString *title) {
  __weak LanView *view = source;
  return ^LanCancel(LanDecision done) {
    NSString *question = [NSString stringWithFormat:@"允许「%@」使用局域网联机？", title];
    NSString *message = @"仅本次打开游戏期间，可在局域网或 Tailscale 内查找、创建和加入房间，与对方交换游戏数据。";
#if TARGET_OS_IOS
    UIResponder *parent = view;
    while (parent && ![parent isKindOfClass:UIViewController.class]) parent = parent.nextResponder;
    UIViewController *owner = (UIViewController *)parent;
    if (!owner || !view.window.isKeyWindow || owner.presentedViewController ||
        UIApplication.sharedApplication.applicationState != UIApplicationStateActive) {
      done(NO);
      return nil;
    }
    UIAlertController *dialog = [UIAlertController alertControllerWithTitle:question message:message
                                                            preferredStyle:UIAlertControllerStyleAlert];
    [dialog addAction:[UIAlertAction actionWithTitle:@"不允许" style:UIAlertActionStyleCancel
        handler:^(UIAlertAction *) { done(NO); }]];
    [dialog addAction:[UIAlertAction actionWithTitle:@"本次允许" style:UIAlertActionStyleDefault
        handler:^(UIAlertAction *) { done(view.window.isKeyWindow &&
            UIApplication.sharedApplication.applicationState == UIApplicationStateActive); }]];
    [owner presentViewController:dialog animated:YES completion:nil];
    return ^{ [dialog dismissViewControllerAnimated:NO completion:nil]; };
#else
    NSWindow *window = view.window;
    if (!window.keyWindow || window.attachedSheet || !NSApp.active) {
      done(NO);
      return nil;
    }
    NSAlert *dialog = [NSAlert new];
    dialog.messageText = question;
    dialog.informativeText = message;
    [dialog addButtonWithTitle:@"不允许"];
    [dialog addButtonWithTitle:@"本次允许"];
    [dialog beginSheetModalForWindow:window completionHandler:^(NSModalResponse response) {
      done(response == NSAlertSecondButtonReturn && view.window.visible && NSApp.active);
    }];
    return ^{ if (dialog.window.sheetParent) [dialog.window.sheetParent endSheet:dialog.window]; };
#endif
  };
}

// The page and transport run only on the main thread. The VM may read the two
// counters. Hiding invalidates queued commands, closing a room only invalidates
// its replies, so a close and a new scan may come from the same game frame.
template<class Room = LanRoom>
class LanPage : public std::enable_shared_from_this<LanPage<Room>> {
  std::string app_;
  Room room_;
  LanAsk ask_;
  LanCancel dismiss_ = nil;
  LanSend send_;
  NSTimer *timer_ = nil;
  std::atomic<uint64_t> epoch_{0};
  std::atomic<uint64_t> generation_{0};
  enum class Permission { unknown, waiting, denied, granted };
  Permission grant_ = Permission::unknown;
  bool opened_ = false, closed_ = false;

  void reset(bool notify = false) {
    ++generation_;
    [timer_ invalidate];
    timer_ = nil;
    if (opened_) {
      if (notify) {
        room_.command("close", "");
        poll(); // Deliver closed/self before releasing the transport.
      }
      room_.close();
    }
    opened_ = false;
    if (prompting()) {
      grant_ = Permission::unknown;
      if (dismiss_) dismiss_();
    }
    dismiss_ = nil;
  }
 public:
  LanPage(NSString *app, LanAsk ask, LanSend send) : app_(app.UTF8String), ask_(ask), send_(send) {}
  ~LanPage() { close(); }
  bool prompting() const { return grant_ == Permission::waiting; }
  uint64_t epoch() const { return epoch_.load(); }
  uint64_t generation() const { return generation_.load(); }
  void visible(bool active) {
    if (closed_ || (epoch() & 1) == active) return;
    ++epoch_;
    if (!active) reset();
  }
  void close() {
    visible(false);
    closed_ = true;
  }
  void command(NSDictionary *packet) {
    if (!(epoch() & 1) || !validLanCommand(packet)) return;
    NSString *op = packet[@"op"];
    if ([op isEqual:@"close"]) {
      reset(true);
      return;
    }
    if (prompting() || ([op isEqual:@"data"] && !opened_)) return;
    if (grant_ == Permission::unknown) {
      grant_ = Permission::waiting;
      const auto ticket = generation();
      auto weak = this->weak_from_this();
      dismiss_ = ask_(^(BOOL granted) {
        auto page = weak.lock();
        if (!page || page->generation() != ticket || !page->prompting()) return;
        page->dismiss_ = nil;
        page->grant_ = granted ? Permission::granted : Permission::denied;
        page->command(packet);
      });
      return;
    }
    if (grant_ != Permission::granted) {
      send_(@"error",@"denied");
      return;
    }
    if (!opened_) {
      // No iOS multicast entitlement. Address-based unicast remains available.
      if (!room_.open(app_, !TARGET_OS_IOS)) { send_(@"error",@"unavailable"); return; }
      opened_ = true;
      auto weak = this->weak_from_this();
      timer_ = [NSTimer timerWithTimeInterval:1./30 repeats:YES block:^(NSTimer *) {
        if (auto page = weak.lock()) page->poll();
      }];
      [NSRunLoop.mainRunLoop addTimer:timer_ forMode:NSRunLoopCommonModes];
    }
    room_.command(op.UTF8String, [packet[@"value"] UTF8String]);
  }
  void poll() {
    std::string event, value;
    for (int i = 0; i < 16 && opened_ && room_.poll(event,value); ++i) {
      NSString *type = [NSString stringWithUTF8String:event.c_str()];
      NSString *body = [[NSString alloc] initWithBytes:value.data() length:value.size() encoding:NSUTF8StringEncoding];
      if (type && body) send_(type,body);
    }
  }
};
}  // namespace phub
