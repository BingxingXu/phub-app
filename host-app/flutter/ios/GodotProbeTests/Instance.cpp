// Native macOS libgodot from the very same release. This runs no simulator.
// The host bridge uses stdin/stdout on macOS and Rust's mailbox on iOS.
#include "Instance.h"
#include <cstdio>
#include <cstring>
#include <unistd.h>

extern "C" GDExtensionBool phub_godot_init(GDExtensionInterfaceGetProcAddress, GDExtensionClassLibraryPtr,
                                           GDExtensionInitialization *);
static Instance instance;
static GDExtensionBool boot(GDExtensionInterfaceGetProcAddress get, GDExtensionClassLibraryPtr library,
                            GDExtensionInitialization *init) {
    instance.get = get;
    return phub_godot_init(get, library, init);
}

int main(int argc, char **argv) {
    int channel[2];
    if (pipe(channel) || dup2(channel[0], STDIN_FILENO) < 0) return 2;
    auto send = [&](const char *text) {
        return write(channel[1], text, strlen(text)) == (ssize_t)strlen(text);
    };
    instance.engine = libgodot_create_godot_instance(argc, argv, boot);
    if (!instance.bind() || !instance.run(instance.start) || !instance.run(instance.started)) return 3;
    for (int task = 0; task < 3; ++task) {
        if (!send("close\nopen\n")) return 4;
        for (int frame = 0; frame < 40; ++frame) {
            if (frame == 8 && !send("{\"type\":\"agent_result\",\"id\":1,\"status\":\"ok\"}\n")) return 5;
            if (frame == 10 && !send("pause\n")) return 6;
            if (frame == 15) {
                instance.visible(false);
                instance.visible(true);
                if (!send("resume\n")) return 7;
            }
            if (frame == 25 && task != 1 && !send("close\n")) return 8;
            if (instance.run(instance.iteration)) return 9;
        }
    }
    instance.destroy();
}
