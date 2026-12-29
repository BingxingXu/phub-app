#pragma once
#include "AppleLan.h"
#include "SessionThread.h"

namespace phub {
// The game owns this adapter until SessionThread::stop. Never call the VM
// from an emit callback, or give the session thread access to the socket.
class PhaserLan {
  std::shared_ptr<LanPage<>> page_;
  std::atomic<unsigned> toVM_{0}, toUI_{0};
 public:
  void start(NSString *app, NSString *title, LanView *view, SessionThread *session) {
    page_ = std::make_shared<LanPage<>>(app,askForLan(view,title),^(NSString *event, NSString *value) {
      if (toVM_.load() >= 64) return;
      NSData *raw = [NSJSONSerialization dataWithJSONObject:@{@"event":event,@"value":value} options:0 error:nil];
      if (!raw) return;
      NSString *body = [[NSString alloc] initWithData:raw encoding:NSUTF8StringEncoding];
      const auto ticket = page_->generation();
      ++toVM_;
      session->post(^{
        --toVM_;
        auto *game = session->game.load();
        if (!game || page_->generation() != ticket) return;
        const PhMessage reply{"lan",body.UTF8String};
        ph_post(game,&reply);
      });
    });
  }
  void visible(bool active) { if (page_) page_->visible(active); }
  void close() { if (page_) page_->close(); }

  void receive(const char *json) {
    const auto ticket = page_->epoch();
    if (!(ticket & 1) || toUI_.load() >= 32 || !json || strlen(json) > 8192) return;
    NSData *raw = [NSData dataWithBytesNoCopy:(void *)json length:strlen(json) freeWhenDone:NO];
    NSDictionary *command = [NSJSONSerialization JSONObjectWithData:raw options:0 error:nil];
    if (!validLanCommand(command)) return;
    auto weak = page_->weak_from_this();
    ++toUI_;
    dispatch_async(dispatch_get_main_queue(), ^{
      auto page = weak.lock();
      if (!page) return;
      --toUI_;
      if (page->epoch() == ticket) page->command(command);
    });
  }
};
}  // namespace phub
