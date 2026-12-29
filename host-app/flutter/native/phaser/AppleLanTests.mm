// Test the shared Apple permission gate without presenting UI or opening sockets.
#import "AppleLan.h"
#import "PhaserLan.h"
#include <cassert>
#include <deque>

struct TestTransport {
  static inline unsigned opens, closes;
  static inline std::string id;
  static inline std::deque<std::string> queue;
  bool open(const std::string& game, bool broadcast) {
    assert(broadcast);
    id = game;
    ++opens;
    return true;
  }
  void command(const std::string& op, const std::string& value) {
    if (op == "close") queue.clear();
    queue.push_back(op + value);
  }
  bool poll(std::string& event, std::string& value) {
    if (queue.empty()) return false;
    event = "data";
    value = queue.front();
    queue.pop_front();
    if (value == "close") { event = "closed"; value = "self"; }
    return true;
  }
  void close() { ++closes; queue.clear(); }
};

// A missing window deterministically denies access. Exercise a full round
// trip through the real session thread without opening any native dialogs.
struct PhGame { NSThread *thread; std::atomic<int> replies{0}; };
PhStatus ph_post(PhGame *game, const PhMessage *message) {
  assert(game->thread == NSThread.currentThread && ![NSThread isMainThread]);
  assert(!strcmp(message->type,"lan"));
  NSData *body = [NSData dataWithBytes:message->json length:strlen(message->json)];
  NSDictionary *reply = [NSJSONSerialization JSONObjectWithData:body options:0 error:nil];
  assert([reply isEqual:(@{@"event":@"error",@"value":@"denied"})]);
  ++game->replies;
  return PH_OK;
}
void ph_interrupt(PhGame *) {}
void ph_close(PhGame *) {}

static void checkPhaserLan() {
  SessionThread thread;
  phub::PhaserLan bridge;
  PhGame game{};
  thread.game = &game;
  bridge.start(@"test",@"Test",nil,&thread);
  bridge.visible(true);
  thread.start();
  auto *vm = &game;
  auto *adapter = &bridge;
  thread.post(^{
    vm->thread = NSThread.currentThread;
    adapter->receive(R"({"op":"host","value":"","id":"other"})");
    adapter->receive(R"({"op":"close","value":""})");
    adapter->receive(R"({"op":"scan","value":""})");
    assert(!vm->replies);
  });
  NSDate *limit = [NSDate dateWithTimeIntervalSinceNow:1];
  while (game.replies == 0 && limit.timeIntervalSinceNow > 0)
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:.01]];
  bridge.close();
  thread.stop();
  assert(game.replies == 1);
}

int main() {
  @autoreleasepool {
    using Page = phub::LanPage<TestTransport>;
    __block unsigned prompts = 0;
    __block phub::LanDecision answer;
    phub::LanAsk ask = ^phub::LanCancel(phub::LanDecision done) { ++prompts; answer = done; return nil; };
    NSMutableArray *events = [NSMutableArray array];
    phub::LanSend send = ^(NSString *event, NSString *value) { [events addObject:@[event,value]]; };
    NSDictionary *host = @{@"op":@"host",@"value":@""};
    NSDictionary *join = @{@"op":@"join",@"value":@"100.100.1.2"};
    NSDictionary *data = @{@"op":@"data",@"value":@"你好"};
    for (NSDictionary *bad in @[@{}, @{@"op":@"scan",@"value":@1},
           @{@"op":@"browse",@"value":@""}, @{@"op":@"host",@"value":@"host"},
           @{@"op":@"host",@"value":@"",@"appId":@"another"}, @{@"op":@"data",@"value":@""},
           @{@"op":@"data",@"value":@"a\0b"}, @{@"op":@"join",@"value":@"8.8.8.8"},
           @{@"op":@"join",@"value":@"192.168.0.4:1234"}]) assert(!phub::validLanCommand(bad));
    NSString *edge = [@"" stringByPaddingToLength:320 withString:@"中" startingAtIndex:0];
    assert(phub::validLanCommand(@{@"op":@"data",@"value":edge}));
    assert(!phub::validLanCommand(@{@"op":@"data",@"value":[edge stringByAppendingString:@"a"]}));
    auto denied = std::make_shared<Page>(@"verified",ask,send);
    denied->command(host);
    denied->visible(true);
    denied->command(data);
    denied->command(@{@"op":@"close",@"value":@""});
    assert(!prompts && !TestTransport::opens);
    denied->command(host);
    denied->command(join);
    assert(prompts == 1 && !TestTransport::opens);
    answer(NO);
    denied->command(join);
    assert(prompts == 1 && !TestTransport::opens && events.count == 2);
    assert([events.lastObject isEqual:(@[@"error",@"denied"])]);
    [events removeAllObjects];

    auto page = std::make_shared<Page>(@"reviewed-game",ask,send);
    page->visible(true);
    page->command(host);
    auto stale = answer;
    page->visible(false);
    page->visible(true);
    stale(YES);
    assert(!TestTransport::opens);
    page->command(join);
    answer(YES);
    assert(prompts == 3 && TestTransport::opens == 1 && TestTransport::id == "reviewed-game");
    for (int n=0; n<17; n++) page->command(data);
    page->poll();
    assert(events.count == 16 && [events.firstObject isEqual:(@[@"data",@"join100.100.1.2"])]);
    page->poll();
    assert(events.count == 18 && [events.lastObject isEqual:(@[@"data",@"data你好"])]);
    page->visible(false);
    page->command(host);
    assert(TestTransport::closes == 1 && TestTransport::opens == 1);
    page->visible(true);
    page->command(host);
    assert(TestTransport::opens == 2 && prompts == 3);
    page->command(@{@"op":@"close",@"value":@""});
    page->poll();
    assert([events.lastObject isEqual:(@[@"closed",@"self"])]);
    page->command(host);
    page->close();
    page->visible(true);
    page->command(host);
    assert(TestTransport::closes == 3 && TestTransport::opens == 3);
    checkPhaserLan();
    puts("PASS Apple LAN validation, permission, session isolation, delivery and Phaser thread");
  }
}
