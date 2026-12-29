#import "PHWebSession.h"
#import "../apple/PHRecentProgress.h"
#import "../apple/PHLynxApproval.h"
#import <CommonCrypto/CommonDigest.h>
#import "../distribution/generated/Engines.h"
#include "../phaser/AppleLan.h"

static const NSUInteger MaxSave = 64 * 1024;
static NSString *const Scheme = @"phub-game";

static NSDictionary *object(NSData *data, NSUInteger limit) {
  if (!data.length || data.length > limit) return nil;
  id value = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  return [value isKindOfClass:NSDictionary.class] ? value : nil;
}

static NSString *json(id value) {
  NSData *data = [NSJSONSerialization dataWithJSONObject:value options:0 error:nil];
  return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

static BOOL positive(id n) {
  return [n isKindOfClass:NSNumber.class] &&
      CFGetTypeID((__bridge CFTypeRef)n) != CFBooleanGetTypeID() &&
      [n doubleValue] >= 1 && [n doubleValue] <= 9007199254740991.0 &&
      [n longLongValue] == [n doubleValue];
}

static BOOL progressPayload(NSDictionary *payload) {
  return payload.count == 2 && positive(payload[@"id"]) && PHValidRecentProgress(payload[@"frame"]);
}

static NSDictionary *accepted(NSURL *entry, NSURL *source, BOOL mainFrame, NSString *session,
                              long long received, id body) {
  if (!mainFrame || ![source.absoluteString isEqual:entry.absoluteString] ||
      ![body isKindOfClass:NSString.class] || [body length] > 132000) return nil;
  NSDictionary *packet = object([body dataUsingEncoding:NSUTF8StringEncoding],132000);
  NSDictionary *payload = packet[@"payload"];
  NSString *kind = packet[@"type"];
  NSNumber *seq = packet[@"seq"];
  if (packet.count != 5 || !positive(packet[@"v"]) || ![packet[@"v"] isEqual:@1] ||
      ![packet[@"sessionId"] isEqual:session] || !positive(seq) || seq.longLongValue <= received ||
      ![payload isKindOfClass:NSDictionary.class] || ![kind isKindOfClass:NSString.class] ||
      ![@[@"lifecycle",@"ready",@"error",@"event",@"snapshot",@"recentProgress",@"storage",@"flushed",@"lan"] containsObject:kind]) return nil;
  if ([kind isEqual:@"lan"] && !phub::validLanCommand(payload)) return nil;
  return packet;
}

static BOOL trustedHTML(NSData *html, NSString *appID) {
  if (!html.length || html.length > 4*1024*1024) return NO;
  unsigned char hash[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(html.bytes, (CC_LONG)html.length, hash);
  NSMutableString *hex = [NSMutableString new];
  for (auto b : hash) [hex appendFormat:@"%02x", b];
  return [hex isEqual:PHWebPackage(appID)[@"bundle"]];
}

// Only main-bundle resources are mounted, never unpacked user data. A custom
// scheme can have opaque JS origin on WebKit, so a null origin alone is never
// authority. Require the actual view, main frame, exact random URL and session.
@interface PHWebSession () <WKURLSchemeHandler, WKNavigationDelegate, WKScriptMessageHandler, WKUIDelegate>
@end

@implementation PHWebSession {
  NSURL *_directory, *_store, *_entry;
  NSString *_session;
  NSData *_document, *_approved;
  std::shared_ptr<phub::LanPage<>> _lan;
  void (^_event)(NSString *);
  void (^_finish)(void);
  BOOL _navigated, _served, _visible, _attached, _ready, _screen, _closed, _closing;
  long long _received, _sent, _revision;
}

- (instancetype)initWithResources:(NSURL *)directory storage:(NSURL *)storageFile
                            event:(void (^)(NSString *))event {
  if ((self = [super init])) {
    _directory = directory;
    _store = storageFile;
    _event = [event copy];
    _session = NSUUID.UUID.UUIDString;
    _entry = [NSURL URLWithString:[NSString stringWithFormat:@"%@://%@.app/", Scheme, NSUUID.UUID.UUIDString.lowercaseString]];
    WKWebViewConfiguration *config = [WKWebViewConfiguration new];
    config.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
    config.preferences.javaScriptCanOpenWindowsAutomatically = NO;
    config.mediaTypesRequiringUserActionForPlayback = WKAudiovisualMediaTypeAll;
    [config setURLSchemeHandler:self forURLScheme:Scheme];
    _view = [[WKWebView alloc] initWithFrame:CGRectZero configuration:config];
    _view.navigationDelegate = self;
    _view.UIDelegate = self;
    _view.allowsBackForwardNavigationGestures = NO;
  }
  return self;
}

- (BOOL)acceptApprovedDocument:(NSData *)file {
  if (_closed || _closing || _document || _approved) return NO;
  NSDictionary *profile = PHWebPackage(_directory.lastPathComponent);
  _approved = PHUnpackApprovedScript([file copy], profile);
  return _approved != nil;
}

- (void)mount {
  if (_closed || _document) return;
  // Only trust the signed app's resource tree, never a downloaded package
  // directory. The helper has its own bundle on macOS; iOS uses a subfolder.
  NSURL *htmlURL = [_directory URLByAppendingPathComponent:@"index.html"];
  NSURL *sdkURL = [_directory URLByAppendingPathComponent:@"minigame.js"];
  NSString *root = [NSBundle.mainBundle.bundleURL.URLByResolvingSymlinksInPath.path stringByAppendingString:@"/"];
  if (!_directory.isFileURL || !_store.isFileURL ||
      ![htmlURL.URLByResolvingSymlinksInPath.path hasPrefix:root] ||
      ![sdkURL.URLByResolvingSymlinksInPath.path hasPrefix:root]) {
    _event(@"error package"); return;
  }
  NSData *html = [NSData dataWithContentsOfURL:htmlURL];
  NSString *sdk = [NSString stringWithContentsOfURL:sdkURL encoding:NSUTF8StringEncoding error:nil];
  if (![_store.lastPathComponent isEqual:[_directory.lastPathComponent stringByAppendingPathExtension:@"json"]] ||
      !trustedHTML(html, _directory.lastPathComponent) || sdk.length < 1000 || sdk.length > 512 * 1024) {
    _event(@"error package"); return;
  }
  _document = _approved ?: html;
  _approved = nil;
  NSDictionary *attrs = [NSFileManager.defaultManager attributesOfItemAtPath:_store.path error:nil];
  if (attrs && (![attrs.fileType isEqual:NSFileTypeRegular] || attrs.fileSize > MaxSave)) {
    _event(@"error storage"); return;
  }
  NSData *saved = [NSData dataWithContentsOfURL:_store];
  NSDictionary *storage = object(saved, MaxSave);
  if (saved && !storage) { _event(@"error storage"); return; }
  NSDictionary *profile = PHWebPackage(_directory.lastPathComponent);
  __weak PHWebSession *weak = self;
  _lan = std::make_shared<phub::LanPage<>>(profile[@"marketId"] ?: profile[@"id"],
      phub::askForLan(_view, profile[@"title"]), ^(NSString *event, NSString *value) {
        PHWebSession *page = weak;
        if (page && page->_visible && !page->_closing)
          [page send:@{@"type":@"lan", @"event":event, @"value":value}];
      });
  _lan->visible(_visible);
  NSDictionary *boot = @{@"sessionId":_session, @"lanV1":@YES, @"recentProgressV1":@(self.onProgress != nil), @"safeTop":@0, @"storage":storage ?: @{},
    @"spec":@{@"entrypoint":@"index.html", @"miniGame":@{@"protocol":@1, @"mode":@"html",
      @"engine":@"none", @"renderer":@"web", @"deviceOrientation":@"portrait",
      @"requires":@[], @"webOnly":@YES}}};
  // Parse saved content strictly as JSON, including keys such as __proto__.
  NSString *script = [NSString stringWithFormat:
    @"(()=>{if(window!==top||location.href!=='%@')return;"
    "const boot=JSON.parse(%@[0]);"
    "const phubGamePort={postMessage:v=>window.webkit.messageHandlers.phubGamePort.postMessage(v)};"
    "Object.defineProperty(window,'__phubReceive',{value:data=>phubGamePort.onmessage?.({data})});"
    "%@\n})();", _entry.absoluteString, json(@[json(boot)]), sdk];
  WKUserContentController *controller = _view.configuration.userContentController;
  [controller addScriptMessageHandler:self name:@"phubGamePort"];
  [controller addUserScript:[[WKUserScript alloc] initWithSource:script injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:YES]];
  [_view loadRequest:[NSURLRequest requestWithURL:_entry]];
}

- (BOOL)acceptRequest:(NSURLRequest *)request {
  return !_closed && [request.HTTPMethod isEqual:@"GET"] &&
      [request.URL.absoluteString isEqual:_entry.absoluteString];
}

- (void)webView:(WKWebView *)view startURLSchemeTask:(id<WKURLSchemeTask>)task {
  if (view != _view || _served || ![self acceptRequest:task.request]) {
    [task didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorNoPermissionsToReadFile userInfo:nil]];
    return;
  }
  _served = YES;
  NSDictionary *headers = @{@"Content-Type":@"text/html; charset=utf-8", @"Cache-Control":@"no-store",
    @"X-Content-Type-Options":@"nosniff", @"Referrer-Policy":@"no-referrer", @"X-DNS-Prefetch-Control":@"off",
    @"Content-Security-Policy":@"default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; "
      "script-src 'unsafe-inline'; style-src 'unsafe-inline'; worker-src 'none'; frame-src 'none'; "
      "img-src data:; media-src data:; connect-src 'none'"};
  [task didReceiveResponse:[[NSHTTPURLResponse alloc] initWithURL:_entry statusCode:200 HTTPVersion:@"HTTP/1.1" headerFields:headers]];
  [task didReceiveData:_document];
  [task didFinish];
}

- (void)webView:(WKWebView *)view stopURLSchemeTask:(id<WKURLSchemeTask>)task {
  (void)view; (void)task; // The single document is served synchronously.
}

- (void)webView:(WKWebView *)view decidePolicyForNavigationAction:(WKNavigationAction *)action
 decisionHandler:(void (^)(WKNavigationActionPolicy))decide {
  BOOL allowed = !_navigated && view == _view && action.targetFrame.mainFrame && [self acceptRequest:action.request];
  if (allowed) _navigated = YES;
  decide(allowed ? WKNavigationActionPolicyAllow : WKNavigationActionPolicyCancel);
}
- (void)webView:(WKWebView *)view decidePolicyForNavigationResponse:(WKNavigationResponse *)response
 decisionHandler:(void (^)(WKNavigationResponsePolicy))decide {
  BOOL allowed = view == _view && response.forMainFrame && response.canShowMIMEType &&
      [response.response.URL.absoluteString isEqual:_entry.absoluteString] && [response.response.MIMEType isEqual:@"text/html"];
  decide(allowed ? WKNavigationResponsePolicyAllow : WKNavigationResponsePolicyCancel);
}

- (void)webView:(WKWebView *)view didFailProvisionalNavigation:(WKNavigation *)nav withError:(NSError *)error {
  (void)nav;
  if (view == _view && !_closed && !_ready && error.code != NSURLErrorCancelled) _event(@"error navigation");
}
- (void)webView:(WKWebView *)view didFailNavigation:(WKNavigation *)nav withError:(NSError *)error {
  [self webView:view didFailProvisionalNavigation:nav withError:error];
}
- (void)webViewWebContentProcessDidTerminate:(WKWebView *)view {
  if (view == _view && !_closed) _event(@"error renderer");
}

- (void)send:(NSDictionary *)data {
  if (!_attached || _closed) return;
  NSDictionary *packet = @{@"v":@1, @"type":@"lifecycle", @"sessionId":_session, @"seq":@(++_sent), @"payload":data};
  [_view evaluateJavaScript:[NSString stringWithFormat:@"window.__phubReceive(%@[0])",json(@[json(packet)])] completionHandler:nil];
}

- (void)visibility:(BOOL)visible {
  _visible = visible;
  if (_lan) _lan->visible(visible && !_closing);
  [self send:@{@"type":visible ? @"show" : @"hide"}];
}

- (void)save:(NSDictionary *)payload {
  NSString *raw = payload[@"json"];
  NSNumber *revision = payload[@"revision"];
  if (payload.count != 2 || !positive(revision) || revision.longLongValue != _revision + 1 ||
      ![raw isKindOfClass:NSString.class]) return;
  NSData *data = [raw dataUsingEncoding:NSUTF8StringEncoding];
  if (!object(data, MaxSave)) return;
  _revision = revision.longLongValue;
  if (![NSFileManager.defaultManager createDirectoryAtURL:_store.URLByDeletingLastPathComponent
                             withIntermediateDirectories:YES attributes:nil error:nil] ||
      ![data writeToURL:_store options:NSDataWritingAtomic error:nil]) {
    [self send:@{@"type":@"storageError",@"text":@"存档写入失败"}];
    _event(@"error storage"); return;
  }
  [self send:@{@"type":@"storageSaved", @"revision":revision}];
  _event(@"storageSaved");
}

// An occluded game is correctly suspended and must not run tt timers just
// because the host is waiting for readiness. Ask WebKit for a real rendering
// after verifying the trusted game's visible scene, independently of its clock.
static BOOL hasContent(CGImageRef image) {
  if (!image || CGImageGetWidth(image) < 8 || CGImageGetHeight(image) < 8) return NO;
  unsigned char pixels[64*64*4] = {};
  CGColorSpaceRef space = CGColorSpaceCreateDeviceRGB();
  CGContextRef context = CGBitmapContextCreate(pixels,64,64,8,64*4,space,
      kCGImageAlphaPremultipliedLast);
  CGColorSpaceRelease(space);
  if (!context) return NO;
  CGContextDrawImage(context, CGRectMake(0,0,64,64),image);
  CGContextRelease(context);
  int low[3] = {255,255,255}, high[3] = {};
  for (size_t i=0;i<sizeof(pixels);i+=4) {
    if (pixels[i+3] < 128) continue;
    for (int channel = 0; channel < 3; ++channel) {
      int value = pixels[i+channel];
      if (value < low[channel]) low[channel] = value;
      if (value > high[channel]) high[channel] = value;
    }
  }
  return high[0]-low[0] + high[1]-low[1] + high[2]-low[2] > 60;
}

- (void)checkScene:(NSUInteger)attempt {
  if (_closing || _closed || _screen) return;
  if (attempt >= 30) { _event(@"error first-screen"); return; }
  void (^retry)(void) = ^{
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW,200*NSEC_PER_MSEC),dispatch_get_main_queue(),^{
      [self checkScene:attempt + 1];
    });
  };
  // The SDK emits ready on load. Never require a particular game's DOM or snapshot.
  if (_view.loading || CGRectIsEmpty(_view.bounds)) { retry(); return; }
  WKSnapshotConfiguration *cfg = [WKSnapshotConfiguration new];
  cfg.snapshotWidth = @128;
  [self->_view takeSnapshotWithConfiguration:cfg completionHandler:^(id image,NSError *failure) {
    if (self->_closing || self->_closed || self->_screen) return;
#if TARGET_OS_OSX
    CGImageRef pixels = [(NSImage *)image CGImageForProposedRect:NULL context:nil hints:nil];
#else
    CGImageRef pixels = [(UIImage *)image CGImage];
#endif
    if (failure || !hasContent(pixels)) { retry(); return; }
    self->_screen = YES;
    self->_event(@"firstScreen");
  }];
}

- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message {
  if (_closed || controller != _view.configuration.userContentController || message.webView != _view ||
      ![message.name isEqual:@"phubGamePort"]) return;
  NSDictionary *packet = accepted(_entry, message.frameInfo.request.URL, message.frameInfo.mainFrame,
                                  _session, _received, message.body);
  if (!packet) return;
  NSDictionary *payload = packet[@"payload"];
  NSString *kind = packet[@"type"];
  NSNumber *seq = packet[@"seq"];
  if ([kind isEqual:@"lifecycle"] && !_attached && [payload isEqual:@{@"type":@"attached"}]) {
    _received = seq.longLongValue;
    _attached = YES;
    [self visibility:_visible];
    return;
  }
  if (!_attached) return;
  if ([kind isEqual:@"ready"] && !_ready && [payload isEqual:@{@"orientation":@"portrait"}]) {
    _ready = YES;
    _event(@"bridge ready");
    [self checkScene:0];
  } else if ([kind isEqual:@"snapshot"] && payload.count == 1 && [message.body length] <= 8192 &&
             [payload[@"state"] isKindOfClass:NSDictionary.class]) {
    // Accepted game state; this packet is suspended when the game loses focus.
  } else if ([kind isEqual:@"lan"]) {
    if (_visible && !_closing && _lan) _lan->command(payload);
  } else if ([kind isEqual:@"recentProgress"]) {
    if (!progressPayload(payload)) return;
    BOOL ok = _visible && !_closing && self.onProgress && self.onProgress(payload[@"frame"]);
    NSMutableDictionary *reply = [@{@"type":@"agentResult", @"id":payload[@"id"], @"ok":@(ok)} mutableCopy];
    if (!ok) reply[@"error"] = @{@"code":@"closed", @"message":@"Page unavailable"};
    [self send:reply];
  } else if ([kind isEqual:@"storage"]) {
    [self save:payload];
  } else if ([kind isEqual:@"error"]) {
    _event(@"error script");
  } else if (_closing && [kind isEqual:@"flushed"] && !payload.count) {
    _event(@"flushed");
    [self finish];
  } else if (![kind isEqual:@"event"] || payload.count != 2 || [message.body length] > 8192) return;
  _received = seq.longLongValue;
}

- (void)finish {
  if (_closed) return;
  _closed = YES;
  WKUserContentController *controller = _view.configuration.userContentController;
  [controller removeScriptMessageHandlerForName:@"phubGamePort"];
  [controller removeAllUserScripts];
  [_view stopLoading];
  _view.navigationDelegate = nil;
  _view.UIDelegate = nil;
  [_view removeFromSuperview];
  _view = nil;
  void (^finish)(void) = _finish;
  _finish = nil;
  if (finish) finish();
}

- (void)close:(void (^)(void))completion {
  if (_closed) { completion(); return; }
  if (_closing) {
    void (^previous)(void) = _finish;
    _finish = ^{ previous(); completion(); };
    return;
  }
  _closing = YES;
  if (_lan) _lan->close();
  _finish = [completion copy];
  if (!_attached) { [self finish]; return; }
  [self visibility:NO];
  [self send:@{@"type":@"flush"}];
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC * 2), dispatch_get_main_queue(), ^{
    if (!self->_closed) { self->_event(@"error flush-timeout"); [self finish]; }
  });
}
@end
