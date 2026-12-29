// Standalone command-line target, compiled without a second PHWebSession.mm.
#import "PHWebSession.mm"
#include <cassert>

int main(int argc, char **argv) {
  @autoreleasepool {
    assert(argc == 2);
    NSURL *url = [NSURL URLWithString:@"phub-game://test.app/"];
    NSMutableDictionary *packet = [@{@"seq":@2,@"v":@1,@"sessionId":@"s",
      @"type":@"ready",@"payload":@{@"orientation":@"portrait"}} mutableCopy];
    NSString *body = json(packet);
    assert(accepted(url, url, YES, @"s", 1, body));
    assert(!accepted(url, url, NO, @"s", 1, body));
    assert(!accepted(url, url, YES, @"s", 2, body));
    assert(!accepted(url, url, YES, @"t", 1, body));
    for (NSString *bad in @[@"phub-game://other.app/",@"https://test.app/",
                              @"phub-game://test.app/foo",@"phub-game://test.app/?id=1",@"about:blank"]) {
      assert(!accepted(url, [NSURL URLWithString:bad], YES, @"s", 1, body));
    }
    for (id bad in @[@YES,@0,@(-1),@2.1,@9007199254740992,@"1",NSNull.null]) {
      packet[@"seq"] = bad;
      assert(!accepted(url, url, YES, @"s", 0, json(packet)));
    }
    packet[@"seq"] = @3;
    packet[@"type"] = @"recentProgress";
    packet[@"payload"] = @{@"id":@1, @"frame":@"p0"};
    assert(accepted(url,url,YES,@"s",1,json(packet)));
    assert(!accepted(url,url,NO,@"s",1,json(packet)));
    assert(!accepted(url,url,YES,@"s",3,json(packet)));
    assert(!accepted(url,url,YES,@"t",1,json(packet)));
    assert(!progressPayload(@{@"id":@1,@"frame":@"r2/1"}));
    assert(!progressPayload(@{@"id":@YES,@"frame":@"p2"}));
    assert(!progressPayload(@{@"id":@1,@"frame":@"p2",@"extra":@1}));
    assert(progressPayload(packet[@"payload"]));
    packet[@"type"] = @"lan";
    packet[@"payload"] = @{@"op":@"host",@"value":@""};
    assert(accepted(url,url,YES,@"s",1,json(packet)));
    assert(!accepted(url,url,NO,@"s",1,json(packet)));
    assert(!accepted(url,url,YES,@"s",3,json(packet)));
    assert(!accepted(url,url,YES,@"t",1,json(packet)));
    packet[@"payload"] = @{@"op":@"host",@"value":@"",@"appId":@"another"};
    assert(!accepted(url,url,YES,@"s",1,json(packet)));
    packet[@"type"] = @"launch";
    assert(!accepted(url,url,YES,@"s",1,json(packet)));
    packet[@"type"] = @"ready";
    packet[@"credentials"] = @YES;
    assert(!accepted(url,url,YES,@"s",1,json(packet)));
    assert(!object([NSMutableData dataWithLength:MaxSave+1],MaxSave));
    NSMutableData *html = [NSMutableData dataWithContentsOfFile:@(argv[1])];
    NSString *appID = [@(argv[1]) stringByDeletingLastPathComponent].lastPathComponent;
    assert(trustedHTML(html,appID));
    assert(!trustedHTML(html,@"../other"));
    ((unsigned char *)html.mutableBytes)[1] ^= 1;
    assert(!trustedHTML(html,appID));
    puts("PASS Apple Web packet isolation, replay, type, URL and sample digest");
  }
  return 0;
}
