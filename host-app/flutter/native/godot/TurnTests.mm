// Offline harness for the same native parser and nonblocking command channel.
#include "PublicState.h"
#include <cassert>
#include <iostream>
#include <unistd.h>

int main(int argc, char **argv) {
    const bool progress = argc == 3 && std::string(argv[2]) == "--progress";
    assert(argc == 2 || progress);
    @autoreleasepool {
        PublicState state([fd=atoi(argv[1])](const std::string &frame) {
            return write(fd, frame.data(), frame.size()) == static_cast<ssize_t>(frame.size());
        });
        std::string line;
        bool complete = false;
        while (std::getline(std::cin, line)) {
            state.line(line);
            assert(!state.transportFailed);
            if (progress) {
                if (line == "PHUB_TEST progress") {
                    assert(state.ready && !state.paused && state.page.lastId == 5);
                    assert(state.page.pending.count == 0);
                    assert([state.page.snapshot isEqual:@{@"room":@"garden"}]);
                    complete = true;
                }
                continue;
            }
            if (line == "PHUB_TEST started") {
                assert(state.ready && !state.paused && [state.fields[@"score"] isEqual:@0]);
                assert(state.page.config && state.page.snapshot && state.page.pending.count == 0);
                assert(state.send("pause"));
            } else if (line == "PHUB_TEST paused") {
                assert(state.paused && !state.page.snapshot && [state.fields[@"score"] isEqual:@0]);
                assert(state.resume() && state.send("resume"));
            } else if (line == "PHUB_TEST complete") {
                assert(!state.paused && [state.fields[@"score"] isEqual:@0] && state.revision == 9);
                assert(state.page.pending.count == 0 && state.page.lastId == 11);
                assert([state.page.snapshot[@"score"] isEqual:@0]);
                complete = true;
            }
        }
        state.page.close();
        assert(complete);
    }
}
