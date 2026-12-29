#import "PHGameViewController.h"
#import <AVFoundation/AVFoundation.h>
#include "SessionThread.h"
#include "PhaserLan.h"
#include "phub_stars.h"
#include "phaser_progress.h"
#include "../../native/distribution/generated/Engines.h"
#include <vector>

#if PH_EMBED_PHASER
namespace {
// Core Animation can retain a frame beyond the next display tick. Each image
// keeps ownership of its own pixels until its provider is released.
UIImage *imageForFrame(NSData *pixels, uint32_t kWidth, uint32_t kHeight) {
  CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)pixels);
  if (!provider) return nil;
  CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGImageRef image = CGImageCreate(kWidth, kHeight, 8, 32, kWidth * 4, rgb,
      kCGBitmapByteOrder32Little | (CGBitmapInfo)kCGImageAlphaPremultipliedFirst,
      provider, nullptr, true, kCGRenderingIntentDefault);
  CGColorSpaceRelease(rgb);
  CGDataProviderRelease(provider);
  if (!image) return nil;
  UIImage *result = [UIImage imageWithCGImage:image];
  CGImageRelease(image);
  return result;
}
}  // namespace

@implementation PHGameViewController {
  UIImageView *_canvas;
  UIButton *_exit;
  UIActivityIndicatorView *_loading;
  CADisplayLink *_clock;
  AVAudioPlayer *_player;
  SessionThread _session;
  phub::PhaserLan _lan;
  PhStarsHost _host;
  phub::PhaserProgress _progress;
  phub::PhaserFocus _progressFocus;
  uint32_t kWidth, kHeight;
  size_t kFrameBytes;
  std::vector<PhInput> _events;
  UITouch *_touch;
  BOOL _started, _active, _inFlight, _closing;
}

- (instancetype)initWithAppID:(NSString *)appID {
  const auto *stage = phStage(appID.UTF8String);
  if (!stage || ![appID isEqual:@(stage->key)]) return nil;
  if ((self = [super initWithNibName:nil bundle:nil])) {
    _host.appID = stage->key;
    kWidth = stage->width;
    kHeight = stage->height;
    kFrameBytes = kWidth * kHeight * 4;
  }
  return self;
}

- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.blackColor;
  _canvas = [[UIImageView alloc] init];
  [self.view addSubview:_canvas];
  _loading = [[UIActivityIndicatorView alloc] initWithActivityIndicatorStyle:UIActivityIndicatorViewStyleLarge];
  _loading.color = UIColor.whiteColor;
  [self.view addSubview:_loading];
  [_loading startAnimating];
  _exit = [UIButton buttonWithType:UIButtonTypeSystem];
  [_exit setTitle:@"‹  返回" forState:UIControlStateNormal];
  _exit.accessibilityLabel = @"退出游戏";
  _exit.tintColor = UIColor.whiteColor;
  [_exit addTarget:self action:@selector(closeGame) forControlEvents:UIControlEventTouchUpInside];
  _exit.hidden = self.managedByRuntime;
  [self.view addSubview:_exit];

  NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
  [center addObserver:self selector:@selector(pauseGame:) name:UIApplicationWillResignActiveNotification object:nil];
  [center addObserver:self selector:@selector(resumeGame:) name:UIApplicationDidBecomeActiveNotification object:nil];
}

- (void)viewDidLayoutSubviews {
  [super viewDidLayoutSubviews];
  CGRect safe = self.view.safeAreaLayoutGuide.layoutFrame;
  _exit.frame = CGRectMake(CGRectGetMinX(safe), CGRectGetMinY(safe), 80, 44);
  CGRect available = UIEdgeInsetsInsetRect(safe, UIEdgeInsetsMake(self.managedByRuntime ? 0 : 44, 0, 0, 0));
  CGRect frame = CGRectIsEmpty(available) ? CGRectZero :
      AVMakeRectWithAspectRatioInsideRect(CGSizeMake(kWidth, kHeight), available);
  if (_touch && !CGRectEqualToRect(_canvas.frame, frame)) [self cancelTouch];
  _canvas.frame = frame;
  _loading.center = _canvas.center;
}

static void play(void *user, const uint8_t *wav, size_t length, double rate) {
  PHGameViewController *view = (__bridge PHGameViewController *)user;
  NSData *data = [NSData dataWithBytes:wav length:length];
  dispatch_async(dispatch_get_main_queue(), ^{
    if (!view->_active || view->_closing) return;
    AVAudioPlayer *player = [[AVAudioPlayer alloc] initWithData:data error:nil];
    player.enableRate = YES;
    player.rate = rate;
    view->_player = player;
    [player play];
  });
}

- (void)viewDidAppear:(BOOL)animated {
  [super viewDidAppear:animated];
  if (_closing) return;
  if (!_started) {
    _started = YES;
    _active = YES;
    _host.user = (__bridge void *)self;
    _host.audio = play;
    _host.lanV1 = true;
    _lan.start(@(_host.appID), PHStageTitle(@(_host.appID)), self.view, &_session);
    _lan.visible(UIApplication.sharedApplication.applicationState == UIApplicationStateActive);
    _session.start();
    _session.post(^{
      PhError error = {};
      self->_session.game = ph_stage_open(&self->_host, &error, [](void *ptr, const char *type, const char *json) {
        PHGameViewController *page = (__bridge PHGameViewController *)static_cast<PhStarsHost *>(ptr)->user;
        if (!strcmp(type, "lan")) page->_lan.receive(json);
        else if (!strcmp(type, "recentProgress")) page->_progress.Receive(page->_progressFocus, json);
      });
      if (!self->_session.game) {
        NSString *message = [NSString stringWithUTF8String:error.message];
        dispatch_async(dispatch_get_main_queue(), ^{
          [self finish:message.length ? message : @"无法启动游戏"];
        });
      }
    });
    _clock = [CADisplayLink displayLinkWithTarget:self selector:@selector(tick:)];
    _clock.preferredFramesPerSecond = 60;
    [_clock addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
  }
  [self setGameActive:UIApplication.sharedApplication.applicationState == UIApplicationStateActive];
}

- (void)tick:(CADisplayLink *)link {
  if (_inFlight || !_active || !_session.game || _closing) return;
  _inFlight = YES;
  const int64_t timeUs = (int64_t)(link.timestamp * 1000000);
  std::vector<PhInput> inputs;
  inputs.swap(_events);
  _session.post(^{
    NSMutableData *pixels = [NSMutableData dataWithLength:kFrameBytes];
    PhFrame frame = {static_cast<uint8_t *>(pixels.mutableBytes), kWidth, kHeight,
                     kWidth * 4, PH_BGRA, kFrameBytes, 0};
    PhStatus status = ph_step(self->_session.game, timeUs, inputs.data(), inputs.size(), &frame);
    if (status >= 0 && self->_progress.Pending()) {
      const auto batch = self->_progress.Take();
      dispatch_async(dispatch_get_main_queue(), ^{
        if (self->_closing) return;
        BOOL ok = self->_active && batch.Current(self->_progressFocus) && self.onProgress && self.onProgress(@(batch.Value().Text().c_str()));
        self->_session.post(^{ batch.Reply(self->_session.game, ok); });
      });
    }
    UIImage *image = status == PH_OK ? imageForFrame(pixels, kWidth, kHeight) : nil;
    dispatch_async(dispatch_get_main_queue(), ^{
      self->_inFlight = NO;
      if (self->_closing || status == PH_PENDING) return;
      if (!image) {
        [self finish:[NSString stringWithFormat:@"游戏绘制失败 (%d)", status]];
      } else if (self->_active) {
        [self->_loading stopAnimating];
        self->_canvas.image = image;
        if (self.onFirstFrame) {
          self.onFirstFrame();
          self.onFirstFrame = nil;
        }
      }
    });
  });
}

- (void)setGameActive:(BOOL)active {
  if (!_started || _closing || _active == active) return;
  _active = active;
  _lan.visible(active);
  _progressFocus.Set(active);
  _clock.paused = !active;
  if (!active) {
    [_player stop];
    _events.clear();
    _touch = nil;  // ph_visible(false) cancels the pointer in the VM.
  }
  _session.post(^{ ph_visible(self->_session.game, active); });
}

- (void)pauseGame:(NSNotification *)note { [self setGameActive:NO]; }

- (void)resumeGame:(NSNotification *)note {
  if (self.viewIfLoaded.window) [self setGameActive:YES];
}

- (void)viewWillDisappear:(BOOL)animated {
  [super viewWillDisappear:animated];
  [self setGameActive:NO];
}

- (void)viewDidDisappear:(BOOL)animated {
  [super viewDidDisappear:animated];
  if (!self.managedByRuntime && (!self.presentingViewController || self.isBeingDismissed)) [self closeGame];
}

- (void)closeGame { [self finish:nil]; }

- (void)finish:(NSString *)message {
  if (_closing) return;
  _closing = YES;
  _lan.close();
  [NSNotificationCenter.defaultCenter removeObserver:self];
  [_clock invalidate];
  _clock = nil;
  [_player stop];
  // Keep the C callbacks and embedded host alive until ph_close finishes.
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    self->_session.stop();
    dispatch_async(dispatch_get_main_queue(), ^{
      void (^reply)(NSString *) = self.onExit;
      self.onExit = nil;
      void (^done)(void) = ^{ if (reply) reply(message); };
      if (self.presentingViewController && !self.isBeingDismissed) {
        [self dismissViewControllerAnimated:YES completion:done];
      } else {
        done();
      }
    });
  });
}

- (void)cancelTouch {
  _events.push_back({PH_CANCEL, 1, 0, 0});
  _touch = nil;
}

- (void)enqueue:(int32_t)action {
  CGPoint point = [_touch locationInView:_canvas];
  CGRect bounds = _canvas.bounds;
  if (!CGRectContainsPoint(bounds, point) || _events.size() >= 255) {
    [self cancelTouch];
    return;
  }
  if (action == PH_MOVE && !_events.empty() && _events.back().action == PH_MOVE)
    _events.pop_back();
  _events.push_back({action, 1, point.x * kWidth / bounds.size.width,
                               point.y * kHeight / bounds.size.height});
}

- (void)touchesBegan:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
  if (!_active || _closing || _touch || _events.size() >= 255) return;
  UITouch *touch = touches.anyObject;
  if (!CGRectContainsPoint(_canvas.bounds, [touch locationInView:_canvas])) return;
  _touch = touch;
  [self enqueue:PH_DOWN];
}

- (void)touchesMoved:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
  if (_touch && [touches containsObject:_touch]) [self enqueue:PH_MOVE];
}

- (void)touchesEnded:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
  if (_touch && [touches containsObject:_touch]) {
    [self enqueue:PH_UP];
    _touch = nil;
  }
}

- (void)touchesCancelled:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
  if (_touch && [touches containsObject:_touch]) [self cancelTouch];
}
@end

#else
// A standalone build has no native game resources or engine archive.
@implementation PHGameViewController
- (instancetype)initWithAppID:(NSString *)appID { (void)appID; return nil; }
- (void)closeGame {}
@end
#endif
