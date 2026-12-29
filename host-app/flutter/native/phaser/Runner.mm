#import "../apple/PHDesktopPetMenu.h"
#import <AVFoundation/AVFoundation.h>
#import <Cocoa/Cocoa.h>
#import "../distribution/generated/Engines.h"
#include <algorithm>
#include <vector>
#include <sys/resource.h>
#include "Package.h"
#include "SessionThread.h"
#include "PhaserLan.h"
#include "../shared/phaser_progress.h"
#include "Viewport.h"

static const PHStage *stage;  // One helper process per game.
static double started;
static double now() { return NSProcessInfo.processInfo.systemUptime; }
static void report(const char *line) {
  fprintf(stdout, "PHUB %s\n", line);
  fflush(stdout);
}

// Core Graphics can retain a provider after drawRect returns. Its release
// callback, not the next timer tick, determines when a slot may be written.
struct Slot {
  std::vector<uint8_t> bytes;
  std::atomic<bool> free{true};
  CGImageRef image(uint32_t w, uint32_t h) {
    CGDataProviderRef provider = CGDataProviderCreateWithData(this, bytes.data(), bytes.size(),
        [](void *info, const void *, size_t) { static_cast<Slot *>(info)->free = true; });
    CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGImageRef img = CGImageCreate(w, h, 8, 32, 4 * w, rgb,
        kCGBitmapByteOrder32Little | (CGBitmapInfo)kCGImageAlphaPremultipliedFirst,
        provider, nullptr, false, kCGRenderingIntentDefault);
    CGColorSpaceRelease(rgb);
    CGDataProviderRelease(provider);
    return img;
  }
};

@interface GameView : NSView <NSApplicationDelegate, NSWindowDelegate>
@end

@implementation GameView {
  NSWindow *_host;
  NSSize _canvas;
  SessionThread _session;
  phub::PhaserLan _lan;
  phub::PhaserProgress _progress;
  phub::PhaserFocus _progressFocus;
  NSDictionary *_engine, *_package;
  Slot _slots[2];
  CGImageRef _image;
  NSImage *_backdrop;
  NSTimer *_timer;
  AVAudioPlayer *_player;
  std::vector<PhInput> _input;
  bool _dragging, _busy, _hidden, _closing, _bridged, _failed, _focusedOnce;
  uint64_t _sequence, _drawn, _presented, _audioCount;
  double _firstMs, _lastDraw;
  std::vector<double> _intervals;
  NSMutableArray *_snapshots, *_settlements;
  bool _verify, _completed, _profile, _minimizeRequested, _restored;
  NSMutableSet *_webViews, *_viewClasses;
  unsigned _opened;
}

- (BOOL)isFlipped { return YES; }
- (BOOL)acceptsFirstMouse:(NSEvent *)event { return YES; }

- (void)fail:(const char *)code {
  if (_closing || _failed) return;
  _failed = true;
  fprintf(stdout, "PHUB error %s\n", code);
  fflush(stdout);
  [NSApp terminate:nil];
}

static uint8_t *readAsset(void *opaque, bool engine, const char *path, size_t *length) {
  GameView *view = (__bridge GameView *)opaque;
  NSData *data = (engine ? view->_engine : view->_package)[@(path)];
  if (!data) return nullptr;
  auto *bytes = static_cast<uint8_t *>(malloc(data.length));
  if (!bytes) return nullptr;
  memcpy(bytes, data.bytes, data.length);
  *length = data.length;
  return bytes;
}

#ifdef PHUB_ROUND_PROBE
#include "../tests/PhaserRoundProbe.inc"
#endif

static void receive(void *opaque, const char *type, const char *json) {
  GameView *view = (__bridge GameView *)opaque;
  if (!strcmp(type, "lan")) {
    view->_lan.receive(json);
    return;
  }
  if (!strcmp(type, "recentProgress")) {
    view->_progress.Receive(view->_progressFocus, json);
    return;
  }
  size_t len = strlen(json);
  if (len > 8192) return;
  NSData *data = [NSData dataWithBytesNoCopy:(void *)json length:len freeWhenDone:NO];
  NSDictionary *packet = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
  if (![packet isKindOfClass:NSDictionary.class]) return;
  if (!strcmp(type, "backdrop") && [packet[@"path"] isKindOfClass:NSString.class]) {
    NSData *sky = view->_package[packet[@"path"]];
    if (sky) dispatch_async(dispatch_get_main_queue(), ^{
      view->_backdrop = [[NSImage alloc] initWithData:sky];
    });
    return;
  }
  const bool ready = !strcmp(type, "ready") && !packet.count;
  bool snapshot = !strcmp(type, "snapshot") || ready;
  if (!snapshot && strcmp(type, "event")) return;
  if (len > 4096) return;
  NSDictionary *state = packet[@"state"];
  if (!ready && ![state isKindOfClass:NSDictionary.class]) return;
  if (!view->_verify) {
    if (snapshot) dispatch_async(dispatch_get_main_queue(), ^{
      if (!view->_closing && !view->_bridged) { view->_bridged = true; report("bridge snapshot"); }
    });
    return;
  }
#ifdef PHUB_ROUND_PROBE
  if (!ready) verifyRound(view, packet, state, snapshot);
#endif
}

static void play(void *opaque, const char *path, double rate) {
  GameView *view = (__bridge GameView *)opaque;
  if (!stage->permits(path)) return;
  NSData *bytes = view->_package[@(path)];
  if (!bytes) return;
  dispatch_async(dispatch_get_main_queue(), ^{
    if (view->_hidden || view->_closing) return;
    AVAudioPlayer *player = [[AVAudioPlayer alloc] initWithData:bytes error:nil];
    if (view->_profile) player.volume = 0;
    player.enableRate = YES;
    player.rate = rate;
    view->_player = player;
    if ([player play]) ++view->_audioCount;
    else fprintf(stderr, "WAV playback unavailable\n");
  });
}

- (void)boot {
  _package = loadPackage([@"games/" stringByAppendingString:@(stage->key)], @(stage->digest));
  _engine = loadPackage(@"engine", ENGINE_DIGEST);
  if (!_package || !_engine) {
    dispatch_async(dispatch_get_main_queue(), ^{ [self fail:"invalid-package"]; });
    return;
  }
  PhConfig config = {};
  config.abi = PH_ABI_VERSION;
  config.host_json = R"({"nativeBackdrop":true,"recentProgressV1":true,"lanV1":true})";
  config.width = _canvas.width;
  config.height = _canvas.height;
  PhError error = {};
  _session.game = ph_open(&config, {(__bridge void *)self, readAsset, receive, play}, &error);
  if (!_session.game) {
    fprintf(stderr, "ph_open %d: %s\n", error.code, error.message);
    dispatch_async(dispatch_get_main_queue(), ^{ [self fail:"open"]; });
    return;
  }
  ++_opened;
  for (auto &slot : _slots) slot.bytes.resize(4 * config.width * config.height);
  dispatch_async(dispatch_get_main_queue(), ^{
    if (self->_closing) return;
    self->_timer = [NSTimer timerWithTimeInterval:1./60 target:self selector:@selector(render:)
        userInfo:nil repeats:YES];
    [NSRunLoop.mainRunLoop addTimer:self->_timer forMode:NSRunLoopCommonModes];
  });
}

- (void)render:(NSTimer *)timer {
  if (_busy || _closing || _hidden) return;
  Slot *slot = nullptr;
  for (auto &candidate : _slots) {
    if (candidate.free.exchange(false)) { slot = &candidate; break; }
  }
  if (!slot) return;
  _busy = true;
  std::vector<PhInput> events;
  events.swap(_input);
  uint32_t w = _canvas.width, h = _canvas.height;
  // QuickJS may publish during ph_open, before AppKit grants initial focus.
  // Keep drawing while the first activation is pending, but never defer a
  // background update until the user refocuses a previously active window.
  const bool awaitFocus = !_focusedOnce && !_host.keyWindow && now() - started < 2;
  _session.post(^{
    PhFrame frame = {slot->bytes.data(), w, h, w * 4, PH_BGRA, slot->bytes.size(), 0};
    auto game = self->_session.game.load();
    PhStatus status = ph_step(game, now() * 1000000, events.data(), events.size(), &frame);
    if (status >= 0 && !awaitFocus && self->_progress.Pending()) {
      const auto batch = self->_progress.Take();
      dispatch_async(dispatch_get_main_queue(), ^{
        if (self->_closing) return;
        const bool ok = !self->_hidden && self->_host.keyWindow && batch.Current(self->_progressFocus);
        if (ok) report(("progress " + batch.Value().Text()).c_str());
        self->_session.post(^{ batch.Reply(self->_session.game, ok); });
      });
    }
    CGImageRef image = status == PH_OK ? slot->image(w, h) : nullptr;
    if (!image) slot->free = true;
    if (status < 0 && status != PH_INTERRUPTED) fprintf(stderr, "ph_step %d: %s\n", status, ph_error(game)->message);
    dispatch_async(dispatch_get_main_queue(), ^{
      self->_busy = false;
      if (self->_closing || self->_hidden) { CGImageRelease(image); return; }
      if (status == PH_PENDING) return;
      if (!image) { [self fail:status == PH_TIMEOUT ? "timeout" : "render"]; return; }
      CGImageRelease(self->_image);
      self->_image = image;
      self->_sequence = frame.sequence;
      self.needsDisplay = YES;
    });
  });
}

- (Viewport)viewport {
  return Viewport([self convertRectToBacking:self.bounds], _canvas);
}

- (void)drawRect:(NSRect)dirty {
  [NSColor.blackColor setFill];
  NSRectFill(dirty);
  if (!_image || _closing) return;
  auto fit = [self viewport];
  NSRect rect = [self convertRectFromBacking:fit.frame];
  if (_backdrop) {
    NSSize s = _backdrop.size;
    CGFloat k = MAX(self.bounds.size.width / s.width, self.bounds.size.height / s.height);
    NSRect cover = NSMakeRect(NSMidX(self.bounds) - k*s.width/2, NSMidY(self.bounds) - k*s.height/2,
        k*s.width, k*s.height);
    [_backdrop drawInRect:cover fromRect:NSZeroRect operation:NSCompositingOperationCopy
        fraction:1 respectFlipped:YES hints:nil];
  }
  CGContextRef ctx = NSGraphicsContext.currentContext.CGContext;
  CGContextSaveGState(ctx);
  CGContextTranslateCTM(ctx, NSMinX(rect), NSMaxY(rect));
  CGContextScaleCTM(ctx, 1, -1);
  CGContextDrawImage(ctx, (NSRect){NSZeroPoint, rect.size}, _image);
  CGContextRestoreGState(ctx);
  if (_drawn == _sequence || _hidden || NSIsEmptyRect(rect)) return;
  if (!_presented) {
    // A renderer may issue an empty load frame before its first scene.
    NSData *data = CFBridgingRelease(CGDataProviderCopyData(CGImageGetDataProvider(_image)));
    const auto *pixels = (const uint32_t *)data.bytes;
    if (!data.length || std::all_of(pixels, pixels + data.length / 4,
        [&](uint32_t pixel) { return pixel == pixels[0]; })) return;
  }
  _drawn = _sequence;
  double t = now();
  if (!_presented++) {
    _firstMs = (t - started) * 1000;
    report("firstScreen");
  }
#ifdef PHUB_ROUND_PROBE
  if (_verify) {
    [self recordViews:_host.contentView];
    if (_lastDraw) _intervals.push_back((t - _lastDraw) * 1000);
    _lastDraw = t;
    dispatch_async(dispatch_get_main_queue(), ^{ [self verifyFrame]; });
  }
#endif
}

- (void)cancelDrag {
  if (_dragging) _input.push_back({PH_CANCEL, 1, 0, 0});
  _dragging = false;
}
- (void)pointer:(NSEvent *)event action:(int)action {
  if (_hidden || _closing || (!_dragging && action != PH_DOWN)) return;
  auto local = [self convertPoint:event.locationInWindow fromView:nil];
  auto p = [self viewport].map([self convertPointToBacking:local]);
  if (!p || _input.size() >= 255) { [self cancelDrag]; return; }
  _dragging = action != PH_UP;
  if (action == PH_MOVE && !_input.empty() && _input.back().action == PH_MOVE) _input.pop_back();
  _input.push_back({action, 1, p->x, p->y});
}
- (void)mouseDown:(NSEvent *)event { [self pointer:event action:PH_DOWN]; }
- (void)mouseDragged:(NSEvent *)event { [self pointer:event action:PH_MOVE]; }
- (void)mouseUp:(NSEvent *)event { [self pointer:event action:PH_UP]; }
- (void)windowDidBecomeKey:(NSNotification *)n {
  _focusedOnce = true;
  _progressFocus.Set(!_hidden);
  _lan.visible(!_hidden);
}
- (void)windowDidResignKey:(NSNotification *)n {
  _progressFocus.Set(false);
  if (!_host.attachedSheet) _lan.visible(false);
  [self cancelDrag];
}
- (void)windowDidChangeBackingProperties:(NSNotification *)n { self.needsDisplay = YES; }
- (void)windowDidResize:(NSNotification *)n { self.needsDisplay = YES; }
- (void)visibility {
  bool hidden = _host.miniaturized || NSApp.hidden;
  if (_hidden == hidden || _closing) return;
  _hidden = hidden;
  _progressFocus.Set(!hidden && _host.keyWindow);
  _lan.visible(!hidden && _host.keyWindow);
  _lastDraw = 0;
  if (hidden) {
    _dragging = false;
    _input.clear();
    [_player stop];
  }
  _session.post(^{ ph_visible(self->_session.game, !hidden); });
}
- (void)windowDidMiniaturize:(NSNotification *)n {
  [self visibility];
#ifdef PHUB_ROUND_PROBE
  if (_minimizeRequested && !_restored) [self verifyMinimized];
#endif
}
- (void)windowDidDeminiaturize:(NSNotification *)n {
  [self visibility];
  if (_minimizeRequested) _restored = true;
}
- (void)applicationDidHide:(NSNotification *)n { [self visibility]; }
- (void)applicationDidUnhide:(NSNotification *)n { [self visibility]; }

- (void)applicationDidFinishLaunching:(NSNotification *)note {
#ifdef PHUB_ROUND_PROBE
  _profile = [NSProcessInfo.processInfo.environment[@"PHUB_PROFILE_GAMES"] isEqual:@"1"];
  _verify = _profile || [NSProcessInfo.processInfo.environment[@"PHUB_VERIFY_ROUNDS"] isEqual:@"1"];
  if (_verify) {
    _webViews = [NSMutableSet set];
    _viewClasses = [NSMutableSet set];
  }
  _snapshots = [NSMutableArray array];
  _settlements = [NSMutableArray array];
#endif
  _canvas = NSMakeSize(stage->width, stage->height);
  NSMenu *menu = [NSMenu new], *commands = [NSMenu new];
  NSMenuItem *item = [NSMenuItem new];
  item.submenu = commands;
  [menu addItem:item];
  NSMenuItem *close = [commands addItemWithTitle:@"关闭窗口" action:@selector(performClose:) keyEquivalent:@"w"];
  [commands addItemWithTitle:@"退出游戏" action:@selector(terminate:) keyEquivalent:@"q"];
  NSApp.mainMenu = menu;
  [PHDesktopPetMenu install:^(NSString *line) { report(line.UTF8String); }];
  NSRect screen = NSScreen.mainScreen.visibleFrame;
  CGFloat width = MIN(840, NSWidth(screen) * .66);
  _host = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, width, width * _canvas.height / _canvas.width)
      styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable |
        NSWindowStyleMaskResizable | NSWindowStyleMaskMiniaturizable
      backing:NSBackingStoreBuffered defer:NO];
  close.target = _host;
  _host.title = [PHStageTitle(@(stage->key)) stringByAppendingString:@" · PHub Phaser"];
  _host.releasedWhenClosed = NO;
  _host.contentMinSize = NSMakeSize(400, 200);
  _host.contentView = self;
  _host.delegate = self;
  _lan.start(@(stage->key), PHStageTitle(@(stage->key)), self, &_session);
  [_host center];
  [_host makeKeyAndOrderFront:nil];
  [NSApp activateIgnoringOtherApps:YES];
  _session.start();
  _session.post(^{ [self boot]; });
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
    char line[64];
    while (fgets(line, sizeof(line), stdin)) {
      if (!strcmp(line, "close\n")) break;
      if (!strcmp(line, "focus\n")) dispatch_async(dispatch_get_main_queue(), ^{
        [self->_host makeKeyAndOrderFront:nil];
        [NSApp activateIgnoringOtherApps:YES];
      });
    }
    dispatch_async(dispatch_get_main_queue(), ^{ [NSApp terminate:nil]; });
  });
}

- (void)windowWillClose:(NSNotification *)note {
  if (note.object == _host) dispatch_async(dispatch_get_main_queue(), ^{ [NSApp terminate:nil]; });
}
- (void)applicationWillTerminate:(NSNotification *)note {
  _closing = true;
  _lan.close();
  [_timer invalidate];
  [_player stop];
  _session.stop();
  CGImageRelease(_image);
#ifdef PHUB_ROUND_PROBE
  if ((_completed || _profile) && !_intervals.empty()) [self exportEvidence];
  if (_completed) report("verified");
#endif
  if (_failed) exit(2);
}

#ifdef PHUB_ROUND_PROBE
#include "Verification.inc"
#endif
@end

int main(int argc, const char **argv) {
  @autoreleasepool {
    stage = argc == 2 ? phStage(argv[1]) : nullptr;
    if (!stage) return 64;
    signal(SIGPIPE, SIG_IGN);
    started = now();
    [NSApplication sharedApplication];
    GameView *view = [GameView new];
    NSApp.delegate = view;
    [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
    [NSApp run];
  }
  return 0;
}
