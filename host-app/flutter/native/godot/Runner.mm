// Launch only the bundled, offline 4.4.1 sample. Never accept a path from Dart.
#import <Cocoa/Cocoa.h>
#import <CommonCrypto/CommonDigest.h>
#import "../distribution/generated/Engines.h"
#include "PublicState.h"
#include "../../../native/rig-runtime/rig.h"
#include "GameControls.h"
#include "RigPage.h"
#include <fcntl.h>
#include <memory>
#include <poll.h>
#include <signal.h>
#include <string>
#include <unistd.h>

class RustPipe {
    std::unique_ptr<void, decltype(&phub_godot_free)> handle;
public:
    RustPipe(int input, int output): handle(phub_godot_open(input, output), phub_godot_free) {}
    ptrdiff_t read(uint8_t *out, size_t size) {
        return phub_godot_read(handle.get(), out, size);
    }
    bool send(const std::string &frame) {
        return phub_godot_write(handle.get(), reinterpret_cast<const uint8_t *>(frame.data()), frame.size()) == 0;
    }
};

static volatile sig_atomic_t closing;
static void stop(int) { closing = 1; }

static bool matches(NSData *data, NSString *expected) {
    if (!data || !data.length || data.length > 4*1024*1024) return false;
    unsigned char hash[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(data.bytes, (CC_LONG)data.length, hash);
    NSMutableString *hex = [NSMutableString string];
    for (auto b : hash) [hex appendFormat:@"%02x", b];
    return [hex isEqual:expected];
}

static bool trusted(NSURL *pack, NSURL *bootstrap, NSString *digest) {
    if (!matches([NSData dataWithContentsOfURL:bootstrap], @PHUB_BRIDGE_SHA)) return false;
    NSData *data = [NSData dataWithContentsOfURL:pack options:NSDataReadingMappedIfSafe error:nil];
    const unsigned char header[] = {'G','D','P','C',2,0,0,0,4,0,0,0,4,0,0,0,1,0,0,0,0,0,0,0};
    if (data.length < sizeof(header) || memcmp(header,data.bytes,sizeof(header))) return false;
    return matches(data, digest);
}

static bool windowVisible(pid_t pid) {
    NSArray *windows = CFBridgingRelease(CGWindowListCopyWindowInfo(
        kCGWindowListOptionOnScreenOnly | kCGWindowListExcludeDesktopElements, kCGNullWindowID));
    for (NSDictionary *window in windows) {
        if ([window[(id)kCGWindowOwnerPID] intValue] != pid || [window[(id)kCGWindowLayer] intValue] != 0) continue;
        NSDictionary *bounds = window[(id)kCGWindowBounds];
        if ([bounds[@"Width"] intValue] > 150 && [bounds[@"Height"] intValue] > 150) return true;
    }
    return false;
}

static void focus(pid_t pid) {
    NSRunningApplication *app = [NSRunningApplication runningApplicationWithProcessIdentifier:pid];
    [app activateWithOptions:NSApplicationActivateAllWindows];
}

// An accessory panel must not steal key status from the Godot process.
// The two-step confirmation is entirely native and expires on focus loss.
@interface PHGamePanel : NSObject
@property(nonatomic,strong) NSPanel *panel, *permission;
@property(nonatomic,copy) void (^consent)(BOOL);
@property(nonatomic,strong) NSButton *voice, *action;
@property(nonatomic,strong) NSTextField *message;
@property(nonatomic,copy) NSString *confirming;
@property(nonatomic,assign) int64_t revision;
@property(nonatomic,assign) uint64_t ticket;
@property(nonatomic,assign) double expiry;
@end
@implementation PHGamePanel {
    std::weak_ptr<phub::GameControls> _controls;
}
- (instancetype)initWithControls:(const std::shared_ptr<phub::GameControls>&)controls {
    if (!(self = [super init])) return nil;
    _controls = controls;
    _panel = [[NSPanel alloc] initWithContentRect:NSMakeRect(0,0,348,72)
      styleMask:NSWindowStyleMaskNonactivatingPanel | NSWindowStyleMaskBorderless
      backing:NSBackingStoreBuffered defer:YES];
    _panel.level = NSFloatingWindowLevel;
    _panel.hidesOnDeactivate = NO;
    _panel.movableByWindowBackground = YES;
    _panel.collectionBehavior = NSWindowCollectionBehaviorCanJoinAllSpaces | NSWindowCollectionBehaviorFullScreenAuxiliary;
    NSRect screen = NSScreen.mainScreen.visibleFrame;
    [_panel setFrameTopLeftPoint:NSMakePoint(NSMaxX(screen)-360,NSMaxY(screen)-12)];
    _voice = [NSButton buttonWithTitle:@"" target:self action:@selector(pressed:)];
    _action = [NSButton buttonWithTitle:@"" target:self action:@selector(pressed:)];
    _voice.frame = NSMakeRect(8,6,162,30);
    _action.frame = NSMakeRect(178,6,162,30);
    _message = [NSTextField wrappingLabelWithString:@""];
    _message.font = [NSFont systemFontOfSize:12];
    _message.frame = NSMakeRect(12,36,324,34);
    for (NSView *view in @[_voice,_action,_message]) [_panel.contentView addSubview:view];
    __weak PHGamePanel *weak = self;
    controls->changed = ^(NSString *notice) { [weak refresh:notice]; };
    [self refresh:nil];
    return self;
}
- (void)ask:(void (^)(BOOL))answer {
    if (_permission) return;
    _consent = [answer copy];
    _permission = [[NSPanel alloc] initWithContentRect:NSMakeRect(0,0,392,180)
        styleMask:NSWindowStyleMaskNonactivatingPanel | NSWindowStyleMaskTitled
        backing:NSBackingStoreBuffered defer:YES];
    _permission.title = @"PHub · 游戏权限";
    _permission.level = NSModalPanelWindowLevel;
    _permission.hidesOnDeactivate = NO;
    _permission.collectionBehavior = _panel.collectionBehavior;
    NSTextField *title = [NSTextField labelWithString:PHRigPermission];
    title.font = [NSFont boldSystemFontOfSize:14];
    title.frame = NSMakeRect(16,140,360,24);
    NSTextField *body = [NSTextField wrappingLabelWithString:PHRigDisclosure];
    body.frame = NSMakeRect(16,52,360,86);
    NSButton *deny = [NSButton buttonWithTitle:@"取消" target:self action:@selector(choice:)];
    deny.frame = NSMakeRect(158,12,96,30);
    NSButton *allow = [NSButton buttonWithTitle:@"允许本次" target:self action:@selector(choice:)];
    allow.frame = NSMakeRect(264,12,112,30);
    allow.tag = 1;
    for (NSView *view in @[title,body,deny,allow]) [_permission.contentView addSubview:view];
    [_permission center];
    [_permission orderFrontRegardless];
}
- (void)choice:(NSButton *)button {
    if (!_permission || (button && button.window != _permission)) return;
    [_permission orderOut:nil];
    _permission = nil;
    if (_consent) _consent(button.tag == 1);
    _consent = nil;
}
- (void)refresh:(NSString *)notice {
    auto control = _controls.lock();
    if (!control) return;
    if (!notice && [_confirming isEqual:@"start"] && _ticket == control->ticket && control->foreground()) return;
    _confirming = nil;
    _voice.title = control->listening ? @"停止陪玩" : @"语音陪玩";
    _action.title = control->expected ? @"取消帮玩" : @"帮玩一步";
    _voice.enabled = !control->expected;
    _action.enabled = control->expected || (!control->state.paused && control->state.actions.count);
    _message.stringValue = notice ?: (control->expected ? @"正在本机选择当前操作…" :
       (control->listening ? @"语音陪玩中，切换应用即停止" : @"PHub · 仅在本局前台生效"));
}
- (void)pressed:(NSButton *)button {
    auto control = _controls.lock();
    if (!control || !control->foreground()) return;
    BOOL voice = button == _voice;
    if (control->expected || (voice && control->listening)) { control->stop(); return; }
    NSString *op = voice ? @"start" : @"act";
    if ([_confirming isEqual:op] && _ticket == control->ticket && (voice || _revision == control->state.revision) &&
        NSProcessInfo.processInfo.systemUptime < _expiry) {
        _confirming = nil;
        if (voice) control->toggle(); else control->playOnce();
        return;
    }
    [self refresh:voice ? [@"允许根据本局事件和词典朗读反馈？" stringByAppendingString:control->agent.companionDisclosure] :
        @"允许本机模型从当前候选操作中选择并执行一步？"];
    _confirming = op;
    _ticket = control->ticket;
    _revision = control->state.revision;
    _expiry = NSProcessInfo.processInfo.systemUptime + 10;
    button.title = @"确认允许";
}
- (void)update:(BOOL)visible {
    if (visible && !_panel.visible) [_panel orderFrontRegardless];
    if (!visible && _panel.visible) { [_panel orderOut:nil]; [self refresh:nil]; }
    if (_confirming && NSProcessInfo.processInfo.systemUptime >= _expiry) { _confirming = nil; [self refresh:nil]; }
}
@end

int main(int argc, const char **argv) {
    @autoreleasepool {
        NSString *digest = (argc == 2 || argc == 3) ? PHGodotDigest(@(argv[1])) : nil;
        if (!digest) return 64;
        NSURL *root = [NSBundle.mainBundle.bundleURL URLByAppendingPathComponent:[NSString stringWithFormat:@"Contents/Helpers/%@.app/Contents", @(argv[1])]];
        NSURL *resources = [root URLByAppendingPathComponent:@"Resources"];
        NSURL *pack = [resources URLByAppendingPathComponent:@"game.pck"];
        NSURL *bootstrap = [resources URLByAppendingPathComponent:@"PhubGame.gd"];
        if (!trusted(pack, bootstrap, digest)) { report("error unverified_pack"); return 65; }
        NSTask *task = [NSTask new];
        NSPipe *lines = [NSPipe pipe];
        task.executableURL = [root URLByAppendingPathComponent:@"MacOS/PHubEngine"];
        task.currentDirectoryURL = resources;
        task.arguments = @[@"--main-pack", pack.path, @"--script", bootstrap.path, @"--rendering-method", @"gl_compatibility",
                           @"--max-fps", @"60", @"--disable-crash-handler"];
        NSPipe *commands = [NSPipe pipe];
        for (NSFileHandle *handle in @[commands.fileHandleForReading, commands.fileHandleForWriting]) {
            int fd = handle.fileDescriptor;
            if (fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK) == -1) return 71;
        }
        task.standardInput = commands;
        task.standardOutput = lines;
        task.standardError = NSFileHandle.fileHandleWithNullDevice;
        task.environment = @{@"HOME":NSHomeDirectory(), @"TMPDIR":NSTemporaryDirectory()};
        if (![task launchAndReturnError:nil]) { report("error engine_launch"); return 66; }
        signal(SIGTERM, stop);
        signal(SIGINT, stop);
        signal(SIGPIPE, SIG_IGN);
        pid_t pid = task.processIdentifier;
        pollfd channels[] = {{STDIN_FILENO, POLLIN, 0}, {lines.fileHandleForReading.fileDescriptor, POLLIN, 0}};
        RustPipe host(STDIN_FILENO, STDOUT_FILENO);
        RustPipe engine(channels[1].fd, commands.fileHandleForWriting.fileDescriptor);
        hostReport = [&](const std::string &s) { if (!host.send(s)) closing = 1; };
        PublicState state([&](const std::string &s) { return engine.send(s); }, PHGodotBridge(@(argv[1])).UTF8String);
        // The runner inherits the host's sandbox. The engine only receives
        // its reviewed script, never the owner, helper commands or credentials.
        __block BOOL visible = NO;
        auto active = ^BOOL {
            return visible && !closing && task.running &&
                [NSRunningApplication runningApplicationWithProcessIdentifier:pid].active;
        };
        std::shared_ptr<phub::GameControls> controls;
        PHGamePanel *panel = nil;
        if (argc == 3) {
            NSString *owner = @(argv[2]);
            if (owner.length != 64 || [owner rangeOfString:@"[^a-f0-9]" options:NSRegularExpressionSearch].location != NSNotFound) {
                [task terminate];
                [task waitUntilExit];
                return 64;
            }
            [NSApplication sharedApplication];
            [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
            [NSApp finishLaunching];
            NSURL *contents = NSBundle.mainBundle.bundleURL.URLByDeletingLastPathComponent.URLByDeletingLastPathComponent;
            PHGameAgent *agent = [[PHGameAgent alloc] initWithContents:contents foreground:active
                consent:^(NSString *op, void (^answer)(BOOL)) { answer(active() && [@[@"start",@"act"] containsObject:op]); }];
            [agent configureGodot:owner appID:@(argv[1])];
            agent.sendCompanion = ^(NSString *frame) {
                if (frame.length <= 16384) report(("companion " + std::string(frame.UTF8String)).c_str());
            };
            PublicState *target = &state;
            controls = std::make_shared<phub::GameControls>(state,state.page,agent,active,^(NSString *message) {
                if (!target->send(message.UTF8String)) target->transportFailed = true;
            });
            auto weak = std::weak_ptr<phub::GameControls>(controls);
            state.published = ^{ if (auto game = weak.lock()) game->published(); };
            panel = [[PHGamePanel alloc] initWithControls:controls];
        }
        phub::RigPage rig;
        phub::RigPage *bridge = &rig;
        std::string prefix;
        if (controls) {
            PublicState *target = &state;
            rig.foreground = ^BOOL { return active() && !target->paused; };
            rig.write = ^(NSString *command) {
                if (!target->send(command.UTF8String)) target->transportFailed = true;
            };
            rig.request = ^(NSString *nonce, NSString *body) {
                NSData *bytes = [body dataUsingEncoding:NSUTF8StringEncoding];
                std::string encoded([bytes base64EncodedStringWithOptions:0].UTF8String);
                std::string tag(nonce.UTF8String);
                if (encoded.size() > 60000) {
                    report(("rpc+ " + tag + " " + encoded.substr(0,60000)).c_str());
                    encoded.erase(0,60000);
                }
                report(("rpc " + tag + " " + encoded).c_str());
            };
        }
        int rc = 0;
        double deadline = NSProcessInfo.processInfo.systemUptime + 10;
        while (!closing && task.running) {
            @autoreleasepool {
                if (controls) {
                    BOOL next = state.first && [NSRunningApplication runningApplicationWithProcessIdentifier:pid].active;
                    if (!next && visible) { visible = NO; controls->stop(); }
                    visible = next;
                    if (rig.prompt && rig.foreground()) [panel ask:^(BOOL granted) { bridge->answer(granted); }];
                    else if (panel.permission) [panel choice:nil];
                    [panel update:visible && controls->agent.companionAllowed && controls->agent.companionEngine != nil];
                    [NSRunLoop.mainRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.001]];
                    for (int n=0; n<32; ++n) {
                        NSEvent *event = [NSApp nextEventMatchingMask:NSEventMaskAny untilDate:NSDate.distantPast
                                               inMode:NSDefaultRunLoopMode dequeue:YES];
                        if (!event) break;
                        [NSApp sendEvent:event];
                    }
                    [NSApp updateWindows];
                    if (state.transportFailed) { rc = 72; break; }
                }
                if (poll(channels, 2, 40) < 0 && errno != EINTR) { rc = 67; break; }
                for (int i=0; i<2 && !closing; i++) {
                    if (channels[i].fd < 0) continue;
                    // Rust can have complete lines buffered even after poll stops reporting data.
                    for (int j = 0; j < 128 && !closing; ++j) {
                        uint8_t data[65536];
                        auto n = (i ? engine : host).read(data, sizeof(data));
                        if (n == 0) break;
                        if (n < 0) {
                            if (i == 0) closing = 1;
                            else { channels[i].fd = -1; if (task.running) closing = 1; }
                            break;
                        }
                        std::string line(reinterpret_cast<const char *>(data), n);
                        if (i == 1) {
                            if (controls && state.engine && line.rfind("PHUB_RIG ",0) == 0) {
                                NSData *bytes = [NSData dataWithBytes:data+9 length:n-9];
                                id value = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
                                if ([value isKindOfClass:NSDictionary.class]) rig.receive(value,!state.first);
                            } else state.line(line);
                            if (state.transportFailed) { rc = 72; closing = 1; }
                        }
                        else if (controls && line.rfind("rpc+ ",0) == 0 && line.size() == 60042) {
                            prefix = line.substr(5);
                        } else if (controls && line.rfind("rpc ",0) == 0 && line.size() > 41 && line[40] == ' ') {
                            auto frame = line.substr(4);
                            if (!prefix.empty()) {
                                auto head = std::move(prefix);
                                prefix.clear();
                                if (head.compare(0,37,frame,0,37) != 0) continue;
                                frame = head + frame.substr(37);
                            }
                            if (frame.size() > 87421) continue;
                            NSData *reply = [[NSData alloc] initWithBase64EncodedString:@(frame.substr(37).c_str()) options:0];
                            rig.finish(@(frame.substr(0,36).c_str()),reply);
                        }
                        else if (line == "focus") focus(pid);
                        else if (line == "close") closing = 1;
                        else if ((line == "pause" || line == "resume") && state.ready) {
                            if (controls) controls->stop(false);
                            if ((line == "resume" && !state.resume()) || !state.send(line)) { rc = 72; closing = 1; }
                        } else if (controls && line == "revoke") { rig.close(); controls->stop(); }
                        else if (controls && line == "companion-access") controls->refreshCompanionAccess();
                        else if (controls && line.rfind("weight ",0) == 0 && line.size() <= 71) {
                            NSString *weight = @(line.substr(7).c_str());
                            if (![controls->agent.weightID isEqual:weight]) controls->stop();
                            controls->agent.weightID = weight;
                        } else if (controls && line.rfind("companion-engine ",0) == 0) {
                            NSString *key = @(line.substr(17).c_str());
                            if ([@[@"cloud",@"custom",@"local"] containsObject:key] && ![controls->agent.companionEngine isEqual:key]) {
                                controls->stop();
                                controls->agent.companionEngine = key;
                            }
                        } else if (controls && line.rfind("companion ",0) == 0) {
                            [controls->agent receiveCompanion:@(line.substr(10).c_str())];
                        }
                    }
                }
                if (!state.first && state.ready && windowVisible(pid)) {
                    state.first = true;
                    focus(pid);
                    report("firstScreen");
                }
                if (!state.first && NSProcessInfo.processInfo.systemUptime > deadline) {
                    report(state.ready ? "error no_window" : "error no_status");
                    rc = 69;
                    break;
                }
            }
        }
        rig.close();
        if (controls) { [panel choice:nil]; controls->close(); [panel.panel orderOut:nil]; }
        state.page.close();
        if (state.ready) report("contextClosed");
        if (task.running && state.send("close")) {
            for (int i=0; i<20 && task.running; i++) usleep(25000);
        }
        if (task.running) {
            [task terminate];
            for (int n=0; n<30 && task.running; n++) usleep(50000);
            if (task.running) kill(pid, SIGKILL);
        }
        [task waitUntilExit];
        if (!rc && !closing && task.terminationStatus != 0) {
            report("error engine_exit");
            return 70;
        }
        return rc;
    }
}
