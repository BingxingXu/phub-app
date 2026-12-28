// Standalone, sandboxed integration test. Only the UI consent and foreground
// checks are overridden. Session persistence and seat choices use production code.
#define main PHubStandaloneMain
#include "../Runner.mm"
#undef main
#include "../apple/tests/SoftwareRenderer.h"

static int outcome = -1; // Main thread only.
static void finish(int code) {
  if (outcome != -1) return;
  outcome = code;
  CFRunLoopStop(CFRunLoopGetMain());
}

static napi_value sevenResult(napi_env env, napi_callback_info info) {
  size_t n = 1;
  napi_value arg;
  char phase[24] = {};
  if (napi_get_cb_info(env, info, &n, &arg, nullptr, nullptr) != napi_ok || n != 1 ||
      napi_get_value_string_utf8(env, arg, phase, sizeof(phase), nullptr) != napi_ok)
    return nullptr;
  NSString *stage = @(phase);
  dispatch_async(dispatch_get_main_queue(), ^{
    if ([stage isEqual:@"complete"]) finish(0);
    else {
      if ([stage rangeOfString:@"^(open|pause|resume|turn-[1-9]|ballot|replay|finish)$"
                       options:NSRegularExpressionSearch].location != NSNotFound)
        fprintf(stderr, "PHUB error stage_%s\n", stage.UTF8String);
      finish(3);
    }
  });
  return nullptr;
}

static napi_value testHost(napi_env env, napi_value exports, const char *name, void *context) {
  napi_value fn;
  if (!createHost(env, exports, name, context) ||
      napi_create_function(env, "sevenResult", NAPI_AUTO_LENGTH, sevenResult, nullptr, &fn) != napi_ok ||
      napi_set_named_property(env, exports, "sevenResult", fn) != napi_ok) return nullptr;
  return exports;
}

@interface SevenPage : PHMacPage
@property NSUInteger approvals;
@property NSUInteger collects;
@property NSUInteger commits;
@property NSUInteger ballots;
@end
@implementation SevenPage
- (BOOL)visible { return YES; }
- (NSURL *)hostContents { return NSBundle.mainBundle.resourceURL.URLByDeletingLastPathComponent; }
// This separate fixture stands in for a user selecting the second ballot option.
- (void)ballot:(NSDictionary *)input reply:(PHGameAnswer)reply {
  ++_ballots;
  if (![input[@"actions"][1][@"id"] isEqual:@"vote:B"]) { finish(8); return; }
  reply(@{@"ok":@YES, @"choice":@{@"actionId":@"vote:B"}});
}
- (void)confirm:(NSString *)question message:(NSString *)message button:(NSString *)button
          answer:(void (^)(BOOL))answer {
  // Start and resume each require a new confirmation. Never consent to further requests.
  answer(++_approvals <= 2);
}
- (void)invoke:(NSString *)method arguments:(NSArray *)args reply:(PHGameAnswer)reply {
  if (![method isEqual:@"agentSession"] || args.count != 2) {
    report("error unexpected_call");
    finish(4);
    return;
  }
  NSString *op = args[0];
  if ([op isEqual:@"collect"]) ++_collects;
  if ([op isEqual:@"commit"]) ++_commits;
  [super invoke:method arguments:args reply:^(NSDictionary *response) {
    if (![response[@"ok"] boolValue]) {
      NSString *code = response[@"error"][@"code"];
      if ([code isKindOfClass:NSString.class] &&
          [code rangeOfString:@"^[a-z_]{1,40}$" options:NSRegularExpressionSearch].location != NSNotFound)
        fprintf(stderr,"PHUB error native_%s\n",code.UTF8String);
      else report("error native");
    }
    reply(response);
  }];
}
@end

int main() {
  @autoreleasepool {
    signal(SIGPIPE, SIG_IGN);
    alarm(250);
    NSString *root = NSBundle.mainBundle.resourcePath;
    auto &env = LynxEnv::GetInstance();
    env.SetICUDataPath([root stringByAppendingPathComponent:@"icudtl.dat"].fileSystemRepresentation);
    env.SetDevtoolEnabled(false);
    env.SetLogboxEnabled(false);
    SevenPage *scope = [[SevenPage alloc] initWithWindow:nil appID:@"silent-seven"
        owner:[@"7" stringByPaddingToLength:64 withString:@"7" startingAtIndex:0]];
    macPage = scope;
    auto view = LynxView::Builder().SetScreenSize(420, 760, 1).SetFrame(0, 0, 420, 760)
        .SetWindowlessRenderer(std::make_shared<SoftwareRenderer>())
        .SetEnableJSRuntime(true).RegisterNativeModule("MiniAppHost", testHost, nullptr).Build();
    view->AddClient(std::make_shared<Client>(false));
    LynxView *target = view.get();
    scope.emit = ^(NSString *name, NSString *value) {
      if (![name isEqual:@"hostAgentProgress"]) return;
      NSDictionary *event = [NSJSONSerialization JSONObjectWithData:[value dataUsingEncoding:NSUTF8StringEncoding]
                                                             options:0 error:nil];
      NSSet *allowed = [NSSet setWithArray:@[@"handle", @"turnId", @"received", @"total"]];
      if (![event isKindOfClass:NSDictionary.class] || ![allowed isEqual:[NSSet setWithArray:event.allKeys]]) {
        report("error progress_fields");
        finish(5);
        return;
      }
      NSData *json = [NSJSONSerialization dataWithJSONObject:@[value] options:0 error:nil];
      target->SendGlobalEvent(name.UTF8String, std::string((const char *)json.bytes, json.length));
    };
    auto meta = std::make_shared<LynxLoadMeta>();
    std::ifstream file([root stringByAppendingPathComponent:@"test.bundle"].fileSystemRepresentation, std::ios::binary);
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(file)), {});
    if (bytes.empty()) return 2;
    meta->SetBinaryData(std::move(bytes));
    meta->SetUrl("file:///test.bundle");
    view->LoadTemplate(meta);
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:240];
    while (outcome == -1 && deadline.timeIntervalSinceNow > 0) {
      @autoreleasepool {
        [NSRunLoop.mainRunLoop runMode:NSDefaultRunLoopMode beforeDate:deadline];
      }
    }
    scope.emit = nil;
    [scope close];
    view.reset();
    if (outcome == -1) { report("error timeout"); return 6; }
    if (outcome) return outcome;
    if (scope.ballots != PHUB_TEST_PLAY || scope.approvals != 2 || scope.collects != 9 || scope.commits != 9) {
      report("error counts");
      return 7;
    }
    report("seven complete");
    return 0;
  }
}
