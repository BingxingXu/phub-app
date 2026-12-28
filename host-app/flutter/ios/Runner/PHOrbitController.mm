#import "PHOrbitController.h"
#import <WebKit/WebKit.h>
#import "../../native/godot/AgentPage.h"

// Godot's application delegate cannot own Flutter's UIWindow. Use one
// nonpersistent, offline WebKit engine per task, with no shared JS state.
@interface PHOrbitController () <WKNavigationDelegate, WKScriptMessageHandlerWithReply>
@end

// WKUserContentController retains message handlers for the lifetime of the
// web view. Avoid retaining a discarded task through its own content view.
API_AVAILABLE(ios(15.0))
@interface PHOrbitMessages : NSObject <WKScriptMessageHandlerWithReply>
@property(nonatomic,weak) PHOrbitController *target;
@end

@implementation PHOrbitMessages
- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message
        replyHandler:(void (^)(id, NSString *))reply {
    PHOrbitController *target = self.target;
    if (!target) { reply(nil,@"closed"); return; }
    [target userContentController:controller didReceiveScriptMessage:message replyHandler:reply];
}
@end

@implementation PHOrbitController {
    NSURL *_folder, *_entry;
    NSData *_pack, *_script, *_engine;
    WKWebView *_web;
    BOOL _closed, _shown, _started, _loaded, _hidden, _frame, _ready, _accepted;
    phub::Publication _publication;
    NSUInteger _offset;
    phub::AgentPage _page;
}

- (instancetype)initWithEngine:(NSURL *)engine package:(NSURL *)package {
    if (!(self = [super initWithNibName:nil bundle:nil])) return nil;
    _folder = engine;
    _entry = [engine URLByAppendingPathComponent:@"index.html"];
    _pack = [NSData dataWithContentsOfURL:package];
    _script = [NSData dataWithContentsOfURL:[engine URLByAppendingPathComponent:@"Orbit.gd"]];
    _engine = [NSData dataWithContentsOfURL:[engine URLByAppendingPathComponent:@"godot.wasm"]
                                  options:NSDataReadingMappedIfSafe error:nil];
    if (_pack.length < 24 || _pack.length > 4*1024*1024 || !_script.length || _script.length > 65536 ||
        _engine.length < 8 || _engine.length > 64*1024*1024 ||
        memcmp(_engine.bytes,"\0asm\1\0\0\0",8)) return nil;
    return self;
}

- (void)loadView {
    WKWebViewConfiguration *config = [WKWebViewConfiguration new];
    config.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
    config.allowsInlineMediaPlayback = YES;
    PHOrbitMessages *messages = [PHOrbitMessages new];
    messages.target = self;
    [config.userContentController addScriptMessageHandlerWithReply:messages
        contentWorld:WKContentWorld.pageWorld name:@"orbit"];
    _web = [[WKWebView alloc] initWithFrame:CGRectZero configuration:config];
    _web.navigationDelegate = self;
    _web.scrollView.scrollEnabled = NO;
    _web.scrollView.bounces = NO;
    self.view = _web;
    for (NSString *name in @[UIApplicationWillResignActiveNotification, UIApplicationDidBecomeActiveNotification]) {
        [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(activity:) name:name object:nil];
    }
}

- (void)announce {
    if (!_closed && _frame && _publication.revision > 0 && !_publication.paused && !_hidden && _shown && !_ready) {
        _ready = YES;
        if (self.onFirstFrame) self.onFirstFrame();
    }
}

- (void)visibility:(BOOL)visible {
    if (_closed) return;
    BOOL changed = _hidden != !visible;
    _hidden = !visible;
    if (_hidden) _page.hide();
    else _page.visible = !_publication.paused && _publication.revision > 0;
    if (changed) [_web setAllMediaPlaybackSuspended:_hidden completionHandler:nil];
    if (_loaded) {
        [_web evaluateJavaScript:_hidden ? @"window.PHOrbit.hidden=true" : @"window.PHOrbit.hidden=false"
               completionHandler:nil];
    }
    [self announce];
}

- (void)activity:(NSNotification *)notification {
    [self visibility:_shown && [notification.name isEqual:UIApplicationDidBecomeActiveNotification]];
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    if (_closed) return;
    _shown = YES;
    [self visibility:UIApplication.sharedApplication.applicationState == UIApplicationStateActive];
    if (!_started) {
        _started = YES;
        [_web loadFileURL:_entry allowingReadAccessToURL:_folder];
    }
}

- (void)viewWillDisappear:(BOOL)animated {
    _shown = NO;
    [self visibility:NO];
    [super viewWillDisappear:animated];
}

- (void)closeGame {
    if (_closed) return;
    _closed = YES;
    _page.close();
    [NSNotificationCenter.defaultCenter removeObserver:self];
    _web.navigationDelegate = nil;
    [_web.configuration.userContentController removeScriptMessageHandlerForName:@"orbit" contentWorld:WKContentWorld.pageWorld];
    [_web stopLoading];
    [_web setAllMediaPlaybackSuspended:YES completionHandler:nil];
    if (_loaded) [_web evaluateJavaScript:@"window.PHOrbit.closed=true" completionHandler:nil];
    _pack = _script = _engine = nil;
    self.onFirstFrame = nil;
    self.onFailure = nil;
}

- (void)fail {
    if (_closed) return;
    void (^callback)(void) = self.onFailure;
    [self closeGame];
    if (callback) dispatch_async(dispatch_get_main_queue(),callback);
}

- (void)webView:(WKWebView *)webView decidePolicyForNavigationAction:(WKNavigationAction *)action
        decisionHandler:(void (^)(WKNavigationActionPolicy))decide {
    BOOL valid = !_closed && !_accepted && webView == _web && action.targetFrame.mainFrame &&
                 [action.request.URL.URLByStandardizingPath isEqual:_entry.URLByStandardizingPath];
    if (valid) _accepted = YES;
    decide(valid ? WKNavigationActionPolicyAllow : WKNavigationActionPolicyCancel);
}

- (void)webView:(WKWebView *)webView didFinishNavigation:(WKNavigation *)navigation {
    (void)navigation;
    if (_closed || webView != _web) return;
    _loaded = YES;
    [self visibility:_shown && UIApplication.sharedApplication.applicationState == UIApplicationStateActive];
}
- (void)webViewWebContentProcessDidTerminate:(WKWebView *)webView {
    if (_web == webView) [self fail];
}
- (void)webView:(WKWebView *)webView didFailNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    (void)navigation;
    (void)error;
    if (_web == webView) [self fail];
}
- (void)webView:(WKWebView *)webView didFailProvisionalNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    [self webView:webView didFailNavigation:navigation withError:error];
}

- (BOOL)publish:(NSDictionary *)state {
    if (!_publication.accept(state)) return NO;
    if (_hidden || _publication.paused) _page.hide();
    else _page.visible = true;
    [self announce];
    return YES;
}

- (NSString *)asset:(NSDictionary *)request {
    NSNumber *value = request[@"offset"];
    if (!phub::number(value) || !std::isfinite(value.doubleValue) || value.doubleValue < 0 ||
        value.doubleValue > 64*1024*1024 || std::floor(value.doubleValue) != value.doubleValue) return nil;
    NSUInteger offset = value.unsignedIntegerValue;
    id name = request[@"asset"];
    if ([name isEqual:@"pack"] && !offset) return [_pack base64EncodedStringWithOptions:0];
    if ([name isEqual:@"script"] && !offset) return [_script base64EncodedStringWithOptions:0];
    if (![name isEqual:@"engine"] || !_engine || offset != _offset || offset > _engine.length) return nil;
    NSUInteger length = MIN(_engine.length-offset,256*1024);
    if (!length) { _engine = nil; return @""; }
    _offset += length;
    return [[_engine subdataWithRange:NSMakeRange(offset,length)] base64EncodedStringWithOptions:0];
}

- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message
        replyHandler:(void (^)(id, NSString *))reply {
    (void)controller;
    if (_closed || !_accepted || message.webView != _web || !message.frameInfo.mainFrame ||
        ![message.body isKindOfClass:NSDictionary.class]) { reply(nil,@"closed"); return; }
    NSDictionary *request = message.body;
    id operation = request[@"op"];
    if ([operation isEqual:@"asset"]) {
        NSString *chunk = [self asset:request];
        reply(chunk,chunk ? nil : @"unavailable");
        return;
    }
    if ([operation isEqual:@"rendered"]) {
        _frame = YES;
        [self announce];
        reply(@YES,nil);
        return;
    }
    if ([operation isEqual:@"failed"]) { reply(@YES,nil); [self fail]; return; }
    NSString *raw = request[@"raw"];
    if (![raw isKindOfClass:NSString.class] || raw.length > 16384) { reply(nil,@"invalid"); return; }
    NSData *bytes = [raw dataUsingEncoding:NSUTF8StringEncoding];
    id packet = bytes.length <= 16384 ? [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil] : nil;
    if (![packet isKindOfClass:NSDictionary.class]) { reply(nil,@"invalid"); return; }
    if ([operation isEqual:@"publish"]) {
        BOOL valid = [self publish:packet];
        reply(@(valid),valid ? nil : @"invalid");
    } else if ([operation isEqual:@"agent"]) {
        NSData *answer = [NSJSONSerialization dataWithJSONObject:_page.receive(packet, self.onProgress) options:0 error:nil];
        reply([[NSString alloc] initWithData:answer encoding:NSUTF8StringEncoding],nil);
    } else if ([operation isEqual:@"receipt"]) {
        _page.confirmed(packet);
        reply(@YES,nil);
    } else reply(nil,@"invalid");
}
@end
