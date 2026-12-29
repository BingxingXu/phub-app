#import "../PHPinnedTransfer.h"
#import "../PHProxy.h"
#include <cassert>

// The linker supplies only this in-memory transport. The numeric address
// keeps host lookup local. No DNS queries, real sockets or Keychain I/O.
static NSMutableArray<NSURLRequest *> *sent;
static NSArray<NSString *> *redirects;
NSString *PHProxyForURL(NSURL *) { return @"http://127.0.0.1:1"; }
dispatch_block_t PHPinnedFetch(NSURLRequest *request, NSArray<NSString *> *, NSString *,
                               NSUInteger, PHBytes completion) {
  [sent addObject:[request copy]];
  NSString *next = sent.count <= redirects.count ? redirects[sent.count - 1] : nil;
  NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:request.URL statusCode:next ? 302 : 200
      HTTPVersion:@"HTTP/1.1" headerFields:next ? @{@"Location":next} : @{}];
  dispatch_async(dispatch_get_main_queue(), ^{
    completion([@"{}" dataUsingEncoding:NSUTF8StringEncoding],response);
  });
  return ^{};
}

static NSDictionary *call(PHDirect *page, NSString *op, NSDictionary *options, NSArray *locations = @[]) {
  sent = [NSMutableArray array];
  redirects = locations;
  NSData *data = [NSJSONSerialization dataWithJSONObject:options options:0 error:nil];
  NSString *raw = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
  __block NSDictionary *result;
  [page invoke:op arguments:@[@"https://a.example.com/",raw] reply:^(NSDictionary *answer) {
    assert(!result);
    result = answer;
  }];
  NSDate *timeout = [NSDate dateWithTimeIntervalSinceNow:3];
  while (!result && timeout.timeIntervalSinceNow > 0)
    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
  assert(result);
  return result;
}

int main() {
  @autoreleasepool {
    NSArray *origins = @[@"https://a.example.com",@"https://b.example.com"];
    NSDictionary *manifest = @{@"networkGroups":@[@{@"id":@"test",@"origins":origins}],
                               @"mediaDomains":@[@"a.example.com"]};
    __block NSUInteger prompts = 0;
    PHDirect *page = [[PHDirect alloc] initWithOwner:@"fixture" appID:@"fixture" preview:YES manifest:manifest
        hosts:[NSSet setWithArray:@[@"a.example.com",@"b.example.com"]]
        consent:^(NSArray *targets,BOOL persist,void (^answer)(BOOL)) {
          assert(!persist && targets.count);
          ++prompts;
          answer(YES);
        }];
    [page restrictToMemory];
    assert(page.available);
    NSString *op = @"requestWithOptions";
    auto reject = ^(id headers) {
      NSDictionary *answer = call(page,op,@{@"headers":headers});
      assert([answer[@"error"][@"code"] isEqual:@"invalid_value"] && !sent.count);
    };
    for (NSString *key in @[@"Cookie",@"Authorization",@"Host",@"Origin",@"Proxy-Authorization",
        @"Content-Length",@"Range",@"Accept-Encoding",@"Connection",@"X-Unknown",@"X-Requested-Wıth"])
      reject(@{key:@"x"});
    for (id value in @[@1,NSNull.null,@"a\nb",@"a\tb",@"中文",@"\x7f",
                        [@"a" stringByPaddingToLength:4097 withString:@"a" startingAtIndex:0]])
      reject(@{@"Accept":value});
    reject(@{@"Accept":@"first",@"aCcEpT":@"second"});
    reject(@[]);
    for (NSString *ref in @[@"http://a.example.com/",@"https://undeclared.example.com/",
           @"https://a.example.com/?private=1",@"https://a.example.com/#fragment",
           @"https://user@a.example.com/",@"https://a.example.com:444/"])
      reject(@{@"rEfErEr":ref});
    assert(!prompts);
    NSString *token = call(page,@"createNetworkSession",@{@"group":@"test"})[@"sessionId"];
    assert(token && prompts == 1);
    NSArray *names = @[@"Accept",@"Accept-Language",@"User-Agent",@"X-Requested-With",@"Referer",@"Content-Type",
      @"X-Khronos",@"X-Helios",@"X-Medusa",@"X-SS-Stub",@"X-SS-Req-Ticket",@"X-Gorgon",
      @"X-Argus",@"X-Ladon",@"X-XS-From-Web",@"X-SS-DP",@"X-TT-Request-Tag",@"X-TT-Store-Region",
      @"X-TT-Store-Region-Src",@"X-VC-BDTuring-SDK-Version",@"LC",@"SDK-Version",@"X-Reading-Request",
      @"Content-Encoding"];
    NSMutableDictionary *all = [NSMutableDictionary dictionary];
    for (NSString *key in names) all[key] = @"fixture";
    all[@"Referer"] = @"https://a.example.com/example";
    assert(all.count == 24);
    auto get = ^NSDictionary *(NSDictionary *headers,NSArray *locations) {
      return call(page,op,@{@"sessionId":token,@"headers":headers},locations);
    };
    assert([get(all,@[])[@"ok"] boolValue] && sent.count == 1);
    for (NSString *name in names) assert([[sent.firstObject valueForHTTPHeaderField:name] isEqual:all[name]]);
    all[@"accept"] = @"duplicate";
    reject(all);
    [all removeObjectForKey:@"accept"];
    NSMutableDictionary *budget = [NSMutableDictionary dictionary];
    NSUInteger bytes = 0;
    for (NSString *key in @[@"aCcEpT",@"user-agent",@"LC",@"sdk-version"]) {
      bytes += key.length;
      NSUInteger length = MIN(4096,16384-bytes);
      budget[key] = [@"" stringByPaddingToLength:length withString:@"a" startingAtIndex:0];
      bytes += length;
    }
    assert(bytes == 16384 && [get(budget,@[])[@"ok"] boolValue]);
    budget[@"sdk-version"] = [budget[@"sdk-version"] stringByAppendingString:@"z"];
    reject(budget);
    assert(prompts == 1);
    puts("PASS request allowlist, case folding, ASCII, byte bounds, Referer and rejection before prompting");
    NSArray *hops = @[@"/same",@"https://b.example.com/new",@"https://a.example.com/back"];
    assert([get(all,hops)[@"ok"] boolValue] && sent.count == 4);
    for (NSString *name in names) {
      assert([[sent[1] valueForHTTPHeaderField:name] isEqual:all[name]]);
      if ([@[@"Accept",@"Accept-Language",@"User-Agent",@"Referer",@"Content-Type"] containsObject:name]) continue;
      assert(![sent[2] valueForHTTPHeaderField:name] && ![sent[3] valueForHTTPHeaderField:name]);
    }
    assert(![get(all,@[@"https://outside.example.com/"])[@"ok"] boolValue] && sent.count == 1);
    NSDictionary *post = @{@"method":@"POST",@"body":@"fixture",@"sessionId":token,@"headers":all};
    assert(![call(page,op,post,hops)[@"ok"] boolValue] && sent.count == 1);
    puts("PASS same-origin redirect, cross-origin stripping, undeclared target and POST rejection");
    NSString *video = @"https://a.example.com/clip.mp4";
    NSDictionary *source = @{@"src":video,@"headers":@{@"Referer":all[@"Referer"],@"User-Agent":@"fixture"}};
    [page authorizeSources:@[source] primary:video answer:^(BOOL ok) { assert(ok); }];
    assert(prompts == 2 && [page validateSources:@[source] primary:video]);
    for (NSString *name in names) {
      if ([name isEqual:@"Referer"] || [name isEqual:@"User-Agent"]) continue;
      NSDictionary *invalid = @{@"src":video,@"headers":@{name:@"fixture"}};
      assert(![page validateSources:@[invalid] primary:video]);
    }
    [page revoke];
    assert(![page validateSources:@[source] primary:video]);
    assert(![get(all,@[])[@"ok"] boolValue] && !sent.count && prompts == 2);
    [page close];
    puts("PASS separate media headers, authorization and revocation");
  }
}
