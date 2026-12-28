#import "../apple/PHDirect.h"
#include <arpa/inet.h>
#include <cassert>

// Replace transport only. Exercise real grants, projection, binding and revocation.
@interface ResourcePage : PHDirect
@property(nonatomic,copy) NSData *directory;
@property(nonatomic) BOOL echo;
@end
@implementation ResourcePage
- (void)send:(NSMutableURLRequest *)request token:(NSString *)token requestID:(NSString *)requestID
       limit:(NSUInteger)limit redirects:(int)hops media:(BOOL)media reply:(PHBytes)reply {
  NSData *body = self.directory;
  if ([request.URL.host isEqual:@"cdn.example.com"]) {
    assert(!request.HTTPShouldHandleCookies && ![request valueForHTTPHeaderField:@"Cookie"]);
    assert([request.URL.query isEqual:@"signature=private123"]);
    body = [(self.echo ? @"{\"text\":\"private123\"}" : @"{\"text\":\"caption\"}") dataUsingEncoding:NSUTF8StringEncoding];
  }
  reply(body,[[NSHTTPURLResponse alloc] initWithURL:request.URL statusCode:200 HTTPVersion:@"HTTP/1.1" headerFields:@{}]);
}
@end

static NSURL *url(NSString *raw) { return [NSURL URLWithString:raw]; }
static NSDictionary *call(PHDirect *host, NSString *op, NSArray *args) {
  __block NSDictionary *value;
  [host invoke:op arguments:args reply:^(NSDictionary *json) { value = json; }];
  assert(value);
  return value;
}
static BOOL valid(NSString *address) {
  sockaddr_storage storage = {};
  auto p = (sockaddr_in *)&storage;
  auto q = (sockaddr_in6 *)&storage;
  if (inet_pton(AF_INET,address.UTF8String,&p->sin_addr)) p->sin_family = AF_INET;
  else { assert(inet_pton(AF_INET6,address.UTF8String,&q->sin6_addr)); q->sin6_family = AF_INET6; }
  return PHPublicAddress((sockaddr *)&storage);
}

int main() {
  @autoreleasepool {
    NSSet *rules = [NSSet setWithArray:@[@"com",@"uk",@"co.uk",@"io",@"github.io",@"ck",@"*.ck",@"!www.ck"]];
    assert([PHSite(@"a.example.co.uk",rules) isEqual:@"example.co.uk"]);
    assert(!PHSite(@"co.uk",rules) && !PHSite(@"github.io",rules));
    assert(!PHSite(@"x.ck",rules) && [PHSite(@"api.www.ck",rules) isEqual:@"www.ck"]);
    assert([PHOrigin(url(@"https://WWW.example.com:443/api")) isEqual:@"https://www.example.com"]);
    for (NSString *raw in @[@"http://a.example.com/",@"https://a.example.com:444/",@"https://x@a.example.com/",
          @"https://127.0.0.1/",@"https://[::1]/",@"https://localhost/",@"https://example.com./"])
      assert(!PHOrigin(url(raw)));
    for (NSString *ip in @[@"127.0.0.1",@"0.0.0.0",@"192.168.0.1",@"169.254.0.9",@"100.100.0.1",@"::1",
         @"fe80::1",@"fd01::1",@"::ffff:127.0.0.1",@"2001:db8::1",@"224.0.1.1",@"192.0.2.1"])
      assert(!valid(ip));
    assert(valid(@"8.8.8.8") && valid(@"2606:4700:4700::1111"));

    NSURL *login = url(@"https://login.example.com/api/sign"), *api = url(@"https://api.example.com/api/me");
    NSHTTPCookie *host = [NSHTTPCookie cookiesWithResponseHeaderFields:@{@"Set-Cookie":@"s=x; Secure; Path=/api"}
        forURL:login].firstObject;
    NSHTTPCookie *group = [NSHTTPCookie cookiesWithResponseHeaderFields:@{@"Set-Cookie":@"g=y; Domain=example.com; Path=/api; Secure"}
        forURL:login].firstObject;
    assert(PHCookieMatches(host,login,rules) && !PHCookieMatches(host,api,rules));
    assert(PHCookieMatches(group,api,rules) && !PHCookieMatches(group,url(@"https://api.example.com/apix"),rules));
    assert(!PHCookieMatches(group,url(@"https://api.example.net/api"),rules));
    NSData *loginBody = [@"{\"code\":0,\"data\":{\"code\":1,\"access_token\":\"hidden\"}}" dataUsingEncoding:NSUTF8StringEncoding];
    assert(!PHResponseText(loginBody,NO,YES));
    assert(!PHResponseText([@"{\"code\":true}" dataUsingEncoding:NSUTF8StringEncoding],YES,YES));
    assert(!PHResponseText([@"{\"code\":0.5}" dataUsingEncoding:NSUTF8StringEncoding],YES,YES));
    NSString *redacted = PHResponseText(loginBody,YES,YES);
    assert(redacted && ![redacted containsString:@"hidden"] && [redacted containsString:@"code"]);
    assert(!PHResponseText([@"{\"data\":\"?token%3Dabc\"}" dataUsingEncoding:NSUTF8StringEncoding],NO,YES));

    NSArray *fields = @[@"code",@"data.items.title",@"data.items.link"];
    NSString *resource = @"data.items.link";
    assert(!PHValidProjection(@[@"data.*"],nil));
    assert(!PHValidProjection(@[@"data",resource],resource));
    assert(!PHValidProjection(fields,@"data.items.secret"));
    NSData *directory = [NSJSONSerialization dataWithJSONObject:@{@"code":@0,@"data":@{@"items":@[
        @{@"title":@"one",@"link":@"//cdn.example.com/sub?signature=private123",@"password":@"hidden"}]}}
        options:0 error:nil];
    NSString *output = PHProjectResponse(directory,fields,resource,@[],^NSString *(NSURL *target) {
      assert([target.host isEqual:@"cdn.example.com"]);
      return @"opaque";
    });
    assert([output containsString:@"opaque"] && [output containsString:@"one"] &&
           ![output containsString:@"private123"] && ![output containsString:@"hidden"]);
    NSHTTPCookie *secret = [NSHTTPCookie cookiesWithResponseHeaderFields:
        @{@"Set-Cookie":@"s=private123; Secure; Path=/"} forURL:login].firstObject;
    assert(!PHProjectResponse(directory,fields,resource,@[secret],^NSString *(NSURL *) {
      assert(false); return nil;
    }));
    assert(!PHProjectResponse(loginBody,@[@"data.access_token"],nil,@[],nil));

    NSDictionary *manifest = @{@"mediaDomains":@[@"api.example.com",@"*.example.net"],@"networkGroups":@[@{@"id":@"auth",@"origins":@[@"https://login.example.com",@"https://api.example.com"]}]};
    NSSet *hosts = [NSSet setWithArray:@[@"login.example.com",@"api.example.com",@"media.example.net"]];
    PHConsent consent = ^(NSArray *origins, BOOL persist, void (^answer)(BOOL)) { answer(!persist && origins.count>0); };
    PHDirect *page = [[PHDirect alloc] initWithOwner:@"user" appID:@"a" preview:YES manifest:manifest hosts:hosts consent:consent];
    assert(page.available);
    NSArray *args = @[login.absoluteString,@"{\"group\":\"auth\"}"];
    ResourcePage *sample = [[ResourcePage alloc] initWithOwner:@"viewer" appID:@"sample" preview:YES
        manifest:manifest hosts:[hosts setByAddingObject:@"cdn.example.com"] consent:consent];
    sample.directory = directory;
    NSString *session = call(sample,@"createNetworkSession",args)[@"sessionId"];
    auto request = ^NSDictionary *(NSString *target, NSDictionary *options) {
      NSData *raw = [NSJSONSerialization dataWithJSONObject:options options:0 error:nil];
      return call(sample,@"requestWithOptions",@[target,[[NSString alloc] initWithData:raw encoding:NSUTF8StringEncoding]]);
    };
    auto issue = ^NSDictionary *{
      NSDictionary *value = request(api.absoluteString,@{@"sessionId":session,@"responseFields":fields,@"resourceField":resource});
      NSData *body = [value[@"body"] dataUsingEncoding:NSUTF8StringEncoding];
      NSDictionary *data = [NSJSONSerialization JSONObjectWithData:body options:0 error:nil];
      NSDictionary *link = data[@"data"][@"items"][0][@"link"];
      assert([link[@"origin"] isEqual:@"https://cdn.example.com/"]);
      return @{@"resourceRef":link[@"ref"]};
    };
    NSString *cdn = @"https://cdn.example.com/";
    NSDictionary *ref = issue();
    assert([request(cdn,ref)[@"body"] containsString:@"caption"]);
    assert([request(cdn,ref)[@"ok"] isEqual:@NO]);
    assert([request(api.absoluteString,issue())[@"ok"] isEqual:@NO]);
    sample.echo = YES;
    assert([request(cdn,issue())[@"ok"] isEqual:@NO]);
    ref = issue();
    [sample revoke];
    assert([request(cdn,ref)[@"ok"] isEqual:@NO]);
    [sample close];
    [page restrictToMemory];
    assert(!page.temporaryPermissions.count);
    NSString *token = call(page,@"createNetworkSession",args)[@"sessionId"];
    assert([token hasPrefix:@"ng:"]);
    NSDictionary *snapshot = page.temporaryPermissions;
    assert([snapshot[@"origins"] count] == 2 && ![snapshot[@"grantId"] isEqual:token]);
    assert([call(page,@"createNetworkSession",@[login.absoluteString,@"{\"group\":\"auth\",\"persist\":true}"])[@"ok"] isEqual:@NO]);
    NSDictionary *source = @{@"src":api.absoluteString,@"sessionId":token,@"headers":@{@"User-Agent":@"AppleTest"}};
    assert(![page validateSources:@[source] primary:api.absoluteString]);
    [page authorizeSources:@[source] primary:api.absoluteString answer:^(BOOL ok){ assert(ok); }];
    assert([page validateSources:@[source] primary:api.absoluteString]);
    assert(![page revokeTemporaryPermissions:snapshot[@"grantId"]]);
    PHDirect *sibling = [[PHDirect alloc] initWithOwner:@"user" appID:@"a" preview:YES manifest:manifest hosts:hosts consent:consent];
    NSString *another = call(sibling,@"createNetworkSession",args)[@"sessionId"];
    NSDictionary *otherSource = @{@"src":api.absoluteString,@"sessionId":another};
    [sibling authorizeSources:@[otherSource] primary:api.absoluteString answer:^(BOOL ok){ assert(ok); }];
    assert([sibling validateSources:@[otherSource] primary:api.absoluteString]);
    NSDictionary *foreign = @{@"src":@"https://media.example.net/a.mp4",@"sessionId":token};
    assert(![page validateSources:@[foreign] primary:foreign[@"src"]]);
    NSDictionary *forged = @{@"src":api.absoluteString,@"sessionId":token,@"headers":@{@"Cookie":@"bad"}};
    assert(![page validateSources:@[forged] primary:api.absoluteString]);
    PHDirect *second = [[PHDirect alloc] initWithOwner:@"user" appID:@"a" preview:NO manifest:manifest hosts:hosts consent:consent];
    assert(![second validateSources:@[source] primary:api.absoluteString]);
    assert([call(page,@"clearNetworkSession",@[token])[@"ok"] boolValue]);
    assert(![page validateSources:@[source] primary:api.absoluteString]);
    assert(![sibling validateSources:@[otherSource] primary:api.absoluteString]);
    [sibling close];
    assert(call(page,@"createNetworkSession",args)[@"sessionId"]);
    NSString *handle = page.temporaryPermissions[@"grantId"];
    assert([page revokeTemporaryPermissions:handle]);
    assert(!page.temporaryPermissions.count && ![page revokeTemporaryPermissions:handle]);
    NSDictionary *fixture = [NSJSONSerialization JSONObjectWithData:[NSData dataWithContentsOfFile:
        @"../../shared/fixtures/host/network-media.json"] options:0 error:nil];
    assert(fixture);
    PHDirect *shared = [[PHDirect alloc] initWithOwner:@"guest" appID:@"example" preview:YES
        manifest:fixture[@"manifest"] hosts:[hosts setByAddingObject:@"app.example.com"] consent:consent];
    NSArray *playlist = fixture[@"sources"];
    NSString *first = playlist.firstObject[@"src"];
    [shared authorizeSources:playlist primary:first answer:^(BOOL ok){ assert(ok); }];
    assert([shared validateSources:playlist primary:first]);
    assert(![shared validateSources:playlist primary:@"https://cdn.example.org/c.mp4"]);
    assert(![shared validateSources:@[@{@"src":@"https://third.example.org/c.mp4"}] primary:@"https://third.example.org/c.mp4"]);
    assert(![shared validateSources:@[@{@"src":@"http://cdn.example.org/a.mp4"}] primary:@"http://cdn.example.org/a.mp4"]);
    [shared close];
    __block void (^late)(BOOL);
    __block NSDictionary *result;
    PHDirect *stale = [[PHDirect alloc] initWithOwner:@"user" appID:@"a" preview:YES manifest:manifest hosts:hosts
        consent:^(__unused NSArray *o,__unused BOOL p,void (^answer)(BOOL)) { late = answer; }];
    [stale invoke:@"createNetworkSession" arguments:args reply:^(NSDictionary *value){ result = value; }];
    [stale revoke];
    late(YES);
    assert(result && ![result[@"ok"] boolValue]);
    [page close]; [second close]; [stale close];
    assert(!page.available);
    puts("PASS Apple origins, PSL, IPs, cookies, redaction, consent, sessions, source authorization and revocation");
  }
}
