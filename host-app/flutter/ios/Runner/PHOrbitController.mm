#import "PHOrbitController.h"
#import "../GodotNative/Runtime.h"
#import "../../native/godot/GameControls.h"
#import "../../native/godot/RigPage.h"
#include "../../../native/rig-runtime/rig.h"
#include <dlfcn.h>

@interface PHOrbitController ()
- (BOOL)command:(NSString *)message;
- (void)fail;
- (void)iterate;
@end

// CADisplayLink retains its target. A covered or discarded task must not
// stay alive through the run loop.
API_AVAILABLE(ios(15.0))
@interface PHOrbitTicker : NSObject
@property(nonatomic,weak) PHOrbitController *target;
@end
@implementation PHOrbitTicker
- (void)tick:(CADisplayLink *)sender {
    if (self.target) [self.target iterate];
    else [sender invalidate];
}
@end

namespace {
// The engine is loaded once from the signed application bundle. No game-
// controlled path or fallback search is permitted. Rig is linked by Runner.
const PHGodotAPI *loadRuntime() {
    static const PHGodotAPI *runtime;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSURL *url = [NSBundle.mainBundle.privateFrameworksURL
            URLByAppendingPathComponent:@"PHubGodot.framework/PHubGodot"];
        if (!url.fileSystemRepresentation) return;
        void *framework = dlopen(url.fileSystemRepresentation, RTLD_NOW | RTLD_LOCAL | RTLD_FIRST);
        if (framework) {
            auto entry = (decltype(&PHGodotV1))dlsym(framework, "PHGodotV1");
            if (entry) runtime = entry();
        }
    });
    return runtime;
}
bool verifiedVersion;
}

@implementation PHOrbitController {
    const PHGodotAPI *_api;
    void *_extension;
    decltype(&phub_godot_command) _send;
    decltype(&phub_godot_poll) _poll;
    decltype(&phub_godot_reset) _reset;
    NSURL *_pack, *_script;
    UIView *_surface, *_cover;
    CADisplayLink *_link;
    UITouch *_touches[32];
    BOOL _closed, _shown, _attached, _hidden, _frame, _ready;
    NSUInteger _startupFrames;
    phub::Publication _publication;
    phub::AgentPage _page;
    phub::RigPage _rig;
    NSMutableArray<NSString *> *_rigReplies;
    __weak UIAlertController *_rigPrompt;
    std::shared_ptr<phub::GameControls> _controls;
    __weak UIAlertController *_prompt;
}

- (instancetype)initWithEngine:(NSURL *)engine package:(NSURL *)package {
    if (!(self = [super initWithNibName:nil bundle:nil])) return nil;
    _api = loadRuntime();
    _extension = dlsym(RTLD_DEFAULT, "phub_godot_init");
    _send = (decltype(_send))dlsym(RTLD_DEFAULT, "phub_godot_command");
    _poll = (decltype(_poll))dlsym(RTLD_DEFAULT, "phub_godot_poll");
    _reset = (decltype(_reset))dlsym(RTLD_DEFAULT, "phub_godot_reset");
    if (!_api || !_extension || !_send || !_poll || !_reset) return nil;
    _pack = package;
    _script = [engine URLByAppendingPathComponent:@"Orbit.gd"];
    _hidden = YES;
    return self;
}

- (void)configureOwner:(NSString *)owner appID:(NSString *)appID {
    if (_closed || _controls || owner.length != 64 || !appID.length) return;
    __weak PHOrbitController *weak = self;
    BOOL (^active)() = ^BOOL {
        PHOrbitController *page = weak;
        return page && !page->_closed && page->_shown && !page->_hidden && page->_ready &&
            UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
    };
    _rigReplies = [NSMutableArray array];
    _rig.foreground = ^BOOL {
        PHOrbitController *page = weak;
        return page && active() && !page->_publication.paused;
    };
    _rig.write = ^(NSString *command) {
        PHOrbitController *page = weak;
        if (!page || page->_closed) return;
        // Pause resets the engine mailbox to discard actions. Keep task
        // receipts (including run IDs) on this page until its next tick.
        if (page->_rigReplies.count < 128) [page->_rigReplies addObject:command];
        else dispatch_async(dispatch_get_main_queue(), ^{ [weak fail]; });
    };
    if (self.onRig) _rig.request = ^(NSString *nonce, NSString *raw) {
        PHOrbitController *page = weak;
        if (!page.onRig) {
            if (page) page->_rig.finish(nonce,nil);
            return;
        }
        page.onRig(raw,^(NSString *value) {
            PHOrbitController *current = weak;
            if (current) current->_rig.finish(nonce,[value dataUsingEncoding:NSUTF8StringEncoding]);
        });
    };
    PHGameAgent *agent = [[PHGameAgent alloc] initWithContents:NSBundle.mainBundle.bundleURL foreground:active
        consent:^(NSString *op, void (^answer)(BOOL)) { answer(active() && [@[@"start",@"act"] containsObject:op]); }];
    [agent configureGodot:owner appID:appID];
    agent.sendCompanion = ^(NSString *frame) {
        PHOrbitController *page = weak;
        if (page.onCompanion) page.onCompanion(frame);
    };
    _controls = std::make_shared<phub::GameControls>(_publication,_page,agent,active,^(NSString *command) {
        PHOrbitController *page = weak;
        if (active() && ![page command:command]) {
            dispatch_async(dispatch_get_main_queue(), ^{ [weak fail]; });
        }
    });
    _controls->changed = ^(NSString *notice) {
        PHOrbitController *page = weak;
        if (!notice.length || !active() || page.presentedViewController) return;
        UIAlertController *dialog = [UIAlertController alertControllerWithTitle:notice message:nil
            preferredStyle:UIAlertControllerStyleAlert];
        [dialog addAction:[UIAlertAction actionWithTitle:@"知道了" style:UIAlertActionStyleDefault handler:nil]];
        [page presentViewController:dialog animated:YES completion:nil];
    };
}
- (void)receiveEngine:(NSString *)engine weight:(NSString *)weight {
    if (!_controls || _closed) return;
    PHGameAgent *agent = _controls->agent;
    if (![agent.companionEngine isEqual:engine] || ![agent.weightID isEqual:weight]) {
        _controls->stop();
        agent.companionEngine = engine;
        agent.weightID = weight;
    }
}
- (void)receiveCompanion:(NSString *)frame {
    if (_controls && !_closed) [_controls->agent receiveCompanion:frame];
}
- (void)refreshCompanionAccess {
    if (_closed || !_controls) return;
    [_prompt dismissViewControllerAnimated:NO completion:nil];
    _prompt = nil;
    _controls->refreshCompanionAccess();
}
- (void)showGameControls {
    if (!_controls || !_controls->foreground() || self.presentedViewController) return;
    if (!_controls->agent.companionAllowed) {
        _controls->change(@"已关闭游戏陪玩和帮玩，请先在设置中允许。");
        return;
    }
    auto weak = std::weak_ptr<phub::GameControls>(_controls);
    uint64_t ticket = _controls->ticket;
    int64_t revision = _publication.revision;
    BOOL pending = _controls->expected != 0;
    BOOL moves = _publication.actions.count && !_publication.paused;
    NSString *message = pending ? @"正在本机为当前局面选择一步。" :
      [@"语音陪玩会使用本局公开事件和启用的词典。" stringByAppendingString:_controls->agent.companionDisclosure];
    if (moves) message = [message stringByAppendingString:@"帮玩仅授权本机模型执行当前候选操作中的一步。"];
    UIAlertController *dialog = [UIAlertController alertControllerWithTitle:@"本局助手" message:message
        preferredStyle:UIAlertControllerStyleAlert];
    _prompt = dialog;
    NSString *voice = pending ? @"取消帮玩并撤权" : _controls->listening ? @"停止陪玩" : @"允许语音陪玩";
    [dialog addAction:[UIAlertAction actionWithTitle:voice style:UIAlertActionStyleDefault handler:^(UIAlertAction *) {
        auto game = weak.lock();
        if (game && game->foreground() && game->ticket == ticket) game->toggle();
    }]];
    if (moves) {
        [dialog addAction:[UIAlertAction actionWithTitle:@"允许帮玩一步" style:UIAlertActionStyleDefault handler:^(UIAlertAction *) {
            auto game = weak.lock();
            if (game && game->foreground() && game->ticket == ticket && game->state.revision == revision) game->playOnce();
        }]];
    }
    [dialog addAction:[UIAlertAction actionWithTitle:@"返回" style:UIAlertActionStyleCancel handler:nil]];
    [self presentViewController:dialog animated:YES completion:nil];
}

- (void)loadView {
    self.view = [UIView new];
    self.view.backgroundColor = UIColor.blackColor;
    _surface = [UIView new];
    _surface.userInteractionEnabled = NO;
    // Do not hide the Metal layer while waiting for its first drawable.
    _cover = [UIView new];
    _cover.userInteractionEnabled = NO;
    _cover.backgroundColor = UIColor.blackColor;
    self.view.multipleTouchEnabled = YES;
    [self.view addSubview:_surface];
    [self.view addSubview:_cover];
    for (NSString *name in @[UIApplicationWillResignActiveNotification, UIApplicationDidBecomeActiveNotification]) {
        [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(activity:) name:name object:nil];
    }
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    _surface.frame = self.view.safeAreaLayoutGuide.layoutFrame;
    _cover.frame = self.view.bounds;
    if (_attached && !_hidden) _api->resize(_surface);
}

- (BOOL)command:(NSString *)message {
    NSData *bytes = [message dataUsingEncoding:NSUTF8StringEncoding];
    return _attached && bytes.length && !_send((const uint8_t *)bytes.bytes, bytes.length);
}

- (BOOL)receive:(NSString *)line {
    if (!verifiedVersion) {
        verifiedVersion = [line isEqual:@"PHUB_ENGINE 4.7.3"];
        return verifiedVersion;
    }
    if ([line isEqual:@"PHUB_FRAME 4.7.3"]) {
        _frame = YES;
        return YES;
    }
    NSRange split = [line rangeOfString:@" "];
    if (split.location == NSNotFound) return NO;
    NSString *operation = [line substringToIndex:split.location];
    NSData *bytes = [[line substringFromIndex:NSMaxRange(split)] dataUsingEncoding:NSUTF8StringEncoding];
    BOOL rig = [operation isEqual:@"PHUB_RIG"];
    id packet = bytes.length <= (rig ? 65535 : 16384) ? [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil] : nil;
    if (![packet isKindOfClass:NSDictionary.class]) return NO;
    if (rig) {
        _rig.receive(packet,!_ready);
    } else if ([operation isEqual:@"PHUB_PUBLISH"]) {
        if (!_publication.accept(packet)) return NO;
        if (_hidden || _publication.paused) _page.hide();
        else _page.visible = true;
        if (_controls) _controls->published();
    } else if ([operation isEqual:@"PHUB_AGENT"]) {
        NSData *answer = [NSJSONSerialization dataWithJSONObject:_page.receive(packet,self.onProgress) options:0 error:nil];
        return [self command:[[NSString alloc] initWithData:answer encoding:NSUTF8StringEncoding]];
    } else if ([operation isEqual:@"PHUB_RECEIPT"]) {
        _page.confirmed(packet);
    } else return NO;
    return YES;
}

- (void)iterate {
    if (_closed || _hidden || !_shown || !_attached) return;
    for (NSString *reply in _rigReplies) {
        if (![self command:reply]) { [self fail]; return; }
    }
    [_rigReplies removeAllObjects];
    if (!_api->iterate()) { [self fail]; return; }
    uint8_t bytes[65536];
    for (int i = 0; i < 128; ++i) {
        ptrdiff_t length = _poll(bytes,sizeof(bytes));
        if (!length) break;
        if (length < 0 || (size_t)length > sizeof(bytes) ||
            ![self receive:[[NSString alloc] initWithBytes:bytes length:length encoding:NSUTF8StringEncoding]]) {
            [self fail];
            return;
        }
    }
    if (!_ready && verifiedVersion && _frame && _publication.revision > 0 && !_publication.paused) {
        _ready = YES;
        [_cover removeFromSuperview];
        _cover = nil;
        if (self.onFirstFrame) self.onFirstFrame();
    } else if (!_ready && ++_startupFrames > 600) [self fail];
    if (_rig.prompt && !_rigPrompt && !self.presentedViewController && _rig.foreground && _rig.foreground()) {
        UIAlertController *dialog = [UIAlertController alertControllerWithTitle:PHRigPermission message:PHRigDisclosure
            preferredStyle:UIAlertControllerStyleAlert];
        _rigPrompt = dialog;
        __weak PHOrbitController *weak = self;
        __weak UIAlertController *current = dialog;
        void (^finish)(BOOL) = ^(BOOL allowed) {
            PHOrbitController *page = weak;
            if (page && current && page->_rigPrompt == current) {
                page->_rigPrompt = nil;
                page->_rig.answer(allowed);
            }
        };
        [dialog addAction:[UIAlertAction actionWithTitle:@"取消" style:UIAlertActionStyleCancel
            handler:^(__unused UIAlertAction *choice) { finish(NO); }]];
        [dialog addAction:[UIAlertAction actionWithTitle:@"允许本次" style:UIAlertActionStyleDefault
            handler:^(__unused UIAlertAction *choice) { finish(YES); }]];
        [self presentViewController:dialog animated:YES completion:nil];
    }
}

- (void)cancelTouches {
    for (int slot = 0; slot < 32; ++slot) {
        if (!_touches[slot]) continue;
        _api->touch(slot, UITouchPhaseCancelled, CGPointZero, CGPointZero, 0, false);
        _touches[slot] = nil;
    }
}

- (void)forwardTouches:(NSSet<UITouch *> *)touches phase:(UITouchPhase)phase {
    if (!_attached || _closed || _hidden || !_ready) return;
    CGAffineTransform scale = CGAffineTransformMakeScale(_surface.contentScaleFactor, _surface.contentScaleFactor);
    for (UITouch *touch in touches) {
        CGPoint point = [touch locationInView:_surface];
        if (phase == UITouchPhaseBegan && !CGRectContainsPoint(_surface.bounds,point)) continue;
        for (int slot = 0; slot < 32; ++slot) {
            if (phase == UITouchPhaseBegan ? _touches[slot] != nil : _touches[slot] != touch) continue;
            _touches[slot] = phase == UITouchPhaseEnded || phase == UITouchPhaseCancelled ? nil : touch;
            _api->touch(slot, phase, CGPointApplyAffineTransform(point,scale),
                CGPointApplyAffineTransform([touch previousLocationInView:_surface],scale),
                touch.maximumPossibleForce > 0 ? touch.force/touch.maximumPossibleForce : 0, touch.tapCount == 2);
            break;
        }
    }
}
- (void)touchesBegan:(NSSet *)touches withEvent:(UIEvent *)event {
    [self forwardTouches:touches phase:UITouchPhaseBegan];
}
- (void)touchesMoved:(NSSet *)touches withEvent:(UIEvent *)event {
    [self forwardTouches:touches phase:UITouchPhaseMoved];
}
- (void)touchesEnded:(NSSet *)touches withEvent:(UIEvent *)event {
    [self forwardTouches:touches phase:UITouchPhaseEnded];
}
- (void)touchesCancelled:(NSSet *)touches withEvent:(UIEvent *)event {
    [self forwardTouches:touches phase:UITouchPhaseCancelled];
}

- (void)visibility:(BOOL)visible {
    if (_closed || _hidden == !visible) return;
    _hidden = !visible;
    if (_hidden) {
        [_prompt dismissViewControllerAnimated:NO completion:nil];
        [_rigPrompt dismissViewControllerAnimated:NO completion:nil];
        _rigPrompt = nil;
        _rig.answer(NO);
        [self cancelTouches];
        if (_controls) _controls->stop(false);
        _page.hide();
        _link.paused = YES;
        // Drop any as-yet unconsumed action. The native engine pauses now.
        // The SDK consumes pause before resume on its next foreground tick.
        if (_attached) {
            _api->visible(false);
            if (_publication.revision > 0) {
                _reset();
                if (![self command:@"pause"]) [self fail];
            }
        }
        return;
    }
    if (!_attached) {
        [self.view layoutIfNeeded];
        _attached = _api->attach(_surface, _pack, _script, _extension);
        // The extension announces itself only once, at scene initialization.
        // Consume that event even if the user closes before the first tick.
        if (_attached && !verifiedVersion) {
            uint8_t engine[64];
            ptrdiff_t count = _poll(engine, sizeof(engine));
            if (count <= 0 || (size_t)count > sizeof(engine) ||
                ![self receive:[[NSString alloc] initWithBytes:engine length:count encoding:NSUTF8StringEncoding]]) {
                [self fail];
                return;
            }
        }
        // A close while backgrounded must not render a frame. Tear down
        // the previous scene first, before opening the next account's task.
        if (!_attached || ![self command:@"close"] || ![self command:@"open"]) {
            [self fail];
            return;
        }
        PHOrbitTicker *ticker = [PHOrbitTicker new];
        ticker.target = self;
        _link = [CADisplayLink displayLinkWithTarget:ticker selector:@selector(tick:)];
        _link.preferredFramesPerSecond = 60;
        [_link addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
    } else {
        _api->visible(true);
        _api->resize(_surface);
        if (_publication.revision > 0 && (!_publication.resume() || ![self command:@"resume"])) {
            [self fail];
            return;
        }
        _link.paused = NO;
    }
}

- (void)activity:(NSNotification *)notification {
    [self visibility:_shown && [notification.name isEqual:UIApplicationDidBecomeActiveNotification]];
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    _shown = YES;
    [self visibility:UIApplication.sharedApplication.applicationState == UIApplicationStateActive];
}

- (void)viewWillDisappear:(BOOL)animated {
    _shown = NO;
    [self visibility:NO];
    [super viewWillDisappear:animated];
}

- (void)closeGame {
    if (_closed) return;
    _closed = YES;
    _rig.close();
    _rigReplies = nil;
    if (self.onRigClose) self.onRigClose();
    self.onRigClose = nil;
    self.onRig = nil;
    [_link invalidate];
    [self cancelTouches];
    if (_controls) _controls->close();
    _page.close();
    [NSNotificationCenter.defaultCenter removeObserver:self];
    if (_attached) {
        _reset();
        if (!_hidden && UIApplication.sharedApplication.applicationState == UIApplicationStateActive &&
            [self command:@"close"]) _api->iterate();
        _api->detach();
        _reset();
        _attached = NO;
    }
    self.onCompanion = nil;
    self.onProgress = nil;
    self.onFirstFrame = nil;
    self.onFailure = nil;
}
- (void)dealloc { [self closeGame]; }

- (void)fail {
    if (_closed) return;
    void (^callback)(void) = self.onFailure;
    [self closeGame];
    if (callback) dispatch_async(dispatch_get_main_queue(),callback);
}
@end
