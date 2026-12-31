#import "Runtime.h"
#import <Metal/Metal.h>
#include "Instance.h"
#include <string>
#include <vector>

// No plugins from the PCK. These C++ hooks are provided by the embedding app.
void godot_apple_embedded_plugins_initialize() {}
void godot_apple_embedded_plugins_deinitialize() {}

namespace {
struct Runtime : Instance {
    GDExtensionInitializationFunction extension{};
    CALayer *layer = nil;
    NSURL *package = nil;
    bool occupied = false, booted = false, broken = false, active = false;
    GDExtensionObjectPtr display{};
    Bind resizeWindow{}, press{}, drag{}, cancel{};

    void *surface() { return (__bridge void *)layer; }

    bool startDisplay() {
        // Apple-specific methods in SwiftGodotKit's iOS-DisplayServerAppleEmbeddedBridge.
        const char *server = "DisplayServerAppleEmbedded";
        auto create = method("RenderingNativeSurfaceApple", "create", 4233771684);
        auto set = method(server, "set_native_surface", 2894024005);
        auto singleton = method(server, "get_singleton", 3060309051);
        auto release = (GDExtensionInterfaceRefSetObject)get("ref_set_object");
        resizeWindow = method(server, "resize_window", 3200960707);
        press = method(server, "touch_press", 3390648327);
        drag = method(server, "touch_drag", 1449279906);
        cancel = method(server, "touches_canceled", 2230941749);
        if (!create || !set || !singleton || !release || !resizeWindow || !press || !drag || !cancel) return false;

        libgodot_ios_initialize_rendering_layer(surface());
        uintptr_t address = reinterpret_cast<uintptr_t>(surface());
        const void *layerArg[] = {&address};
        void *native = nullptr;
        call(create, nullptr, layerArg, &native);
        if (!native) return false;
        const void *surfaceArg[] = {&native};
        call(set, nullptr, surfaceArg, nullptr);
        release(&native, nullptr);
        if (!run(start) || !run(started)) return false;
        call(singleton, nullptr, nullptr, &display);
        return display != nullptr;
    }
};
Runtime state;

GDExtensionBool initialize(GDExtensionInterfaceGetProcAddress get, GDExtensionClassLibraryPtr library,
                           GDExtensionInitialization *init) {
    state.get = get;
    return state.extension(get, library, init);
}

void resize(UIView *view) {
    if (!state.occupied || CGRectIsEmpty(view.bounds)) return;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    state.layer.frame = view.bounds;
    state.layer.contentsScale = view.contentScaleFactor;
    [CATransaction commit];
    libgodot_ios_layout_rendering_layer(state.surface());
    struct { int32_t x, y; } size = {int32_t(view.bounds.size.width * view.contentScaleFactor),
                                     int32_t(view.bounds.size.height * view.contentScaleFactor)};
    int64_t window = 0;
    const void *args[] = {&size, &window};
    state.call(state.resizeWindow, state.display, args, nullptr);
}

void visible(bool active) {
    if (!state.occupied || state.active == active) return;
    state.active = active;
    state.visible(active);
}

bool attach(UIView *view, NSURL *pack, NSURL *script, void *extension) {
    if (!NSThread.isMainThread || !extension || !view.window || CGRectIsEmpty(view.bounds) ||
        state.occupied || state.broken || !MTLCreateSystemDefaultDevice()) return false;
    if (!state.booted) {
        // Recreating libgodot in-process after destroy is unsupported. Keep
        // exactly one engine and bind it to this one reviewed pack for life.
        state.broken = true;
        state.extension = (GDExtensionInitializationFunction)extension;
        std::vector<std::string> args = {
            NSBundle.mainBundle.executablePath.fileSystemRepresentation,
            "--main-pack", pack.fileSystemRepresentation, "--script", script.fileSystemRepresentation,
            "--display-driver", "iOS", "--rendering-driver", "metal", "--rendering-method", "mobile",
            "--disable-crash-handler"
        };
        std::vector<char *> argv;
        for (auto &arg : args) argv.push_back(arg.data());
        argv.push_back(nullptr);
        state.engine = libgodot_create_godot_instance((int)args.size(), argv.data(), initialize);
        if (!state.bind()) return false;
        state.layer = (__bridge_transfer CALayer *)libgodot_ios_create_rendering_layer("metal");
        if (!state.layer) return false;
        state.layer.frame = view.bounds;
        state.layer.contentsScale = view.contentScaleFactor;
        [view.layer addSublayer:state.layer];
        if (!state.startDisplay()) {
            [state.layer removeFromSuperlayer];
            return false;
        }
        state.package = pack;
        state.booted = state.active = true;
        state.broken = false;
    } else {
        if (![state.package isEqual:pack]) return false;
        [view.layer addSublayer:state.layer];
    }
    state.occupied = true;
    visible(true);
    resize(view);
    return true;
}

void touch(int64_t slot, UITouchPhase phase, CGPoint p, CGPoint prior, double pressure, bool doubleTap) {
    if (!state.active) return;
    int64_t x = p.x, y = p.y, oldX = prior.x, oldY = prior.y, window = 0;
    if (phase == UITouchPhaseMoved) {
        float tilt[2]{};
        const void *args[] = {&slot, &oldX, &oldY, &x, &y, &pressure, &tilt, &window};
        state.call(state.drag, state.display, args, nullptr);
    } else if (phase == UITouchPhaseCancelled) {
        const void *args[] = {&slot, &window};
        state.call(state.cancel, state.display, args, nullptr);
    } else {
        GDExtensionBool down = phase == UITouchPhaseBegan, again = doubleTap && down;
        const void *args[] = {&slot, &x, &y, &down, &again, &window};
        state.call(state.press, state.display, args, nullptr);
    }
}

bool iterate() {
    if (!state.active || state.broken) return false;
    libgodot_ios_start_rendering_layer(state.surface());
    state.broken = state.run(state.iteration);
    libgodot_ios_stop_rendering_layer(state.surface());
    return !state.broken;
}

void detach() {
    visible(false);
    [state.layer removeFromSuperlayer];
    state.occupied = false;
}
}

extern "C" const PHGodotAPI *PHGodotV1() {
    static const PHGodotAPI api = {attach, resize, touch, visible, iterate, detach};
    return &api;
}
