// Launch only the bundled, offline 4.4.1 sample. Never accept a path from Dart.
#import <Cocoa/Cocoa.h>
#import <CommonCrypto/CommonDigest.h>
#import "../distribution/generated/Engines.h"
#include "PublicState.h"
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <string>
#include <unistd.h>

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

int main(int argc, const char **argv) {
    @autoreleasepool {
        NSString *digest = argc == 2 ? PHGodotDigest(@(argv[1])) : nil;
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
        std::string buffers[2];
        PublicState state(commands.fileHandleForWriting.fileDescriptor, PHGodotBridge(@(argv[1])).UTF8String);
        int rc = 0;
        double deadline = NSProcessInfo.processInfo.systemUptime + 10;
        while (!closing && task.running) {
            @autoreleasepool {
                if (poll(channels, 2, 40) < 0 && errno != EINTR) { rc = 67; break; }
                for (int i=0; i<2 && !closing; i++) {
                    if (!(channels[i].revents & (POLLIN | POLLHUP | POLLERR))) continue;
                    char data[4096];
                    ssize_t count = read(channels[i].fd, data, sizeof(data));
                    if (count <= 0) {
                        if (i == 0) closing = 1;
                        else channels[i].fd = -1;
                        continue;
                    }
                    auto &buf = buffers[i];
                    buf.append(data,count);
                    if (buf.size() > (i == 1 ? 65536 : 4096)) { closing = 1; rc = 68; break; }
                    size_t end;
                    while ((end=buf.find('\n')) != std::string::npos) {
                        auto line = buf.substr(0,end);
                        buf.erase(0,end+1);
                        if (i == 1) {
                            state.line(line);
                            if (state.transportFailed) { rc = 72; closing = 1; }
                        }
                        else if (line == "focus") focus(pid);
                        else if (line == "close") closing = 1;
                        else if ((line == "pause" || line == "resume") && state.ready && !state.send(line)) {
                            rc = 72;
                            closing = 1;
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
