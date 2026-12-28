#import <Foundation/Foundation.h>
#import "Engines.h"
#import "../apple-score.h"
#include <cassert>

int main() {
    @autoreleasepool {
        phub::ScoreProtocol protocol;
        int calls = 0, reads = 0;
        auto infer = [&](NSString *instruction, NSString *input, const std::string &) -> NSString * {
            ++calls;
            assert([instruction containsString:input]);
            return @"{\"name\":\"score_get\",\"arguments\":{}}";
        };
        auto read = [&](NSDictionary *) { ++reads; return @{@"score":@2, @"revision":@1}; };
        auto request = [&](NSString *command) {
            NSDictionary *body = @{@"messages":@[@{@"role":@"user", @"content":command}],
                                   @"tools":@[@{@"function":@{@"name":@"score_get"}}]};
            return protocol.scoreExchange(@{@"op":@"model", @"body":body}, infer, read);
        };
        NSDictionary *tool = @{@"op":@"tool", @"name":@"score_get", @"args":@{}};
        phub::ScoreProtocol other;
        assert(!request(@"/score") && !calls && !reads);
        assert(request(@"/points") && calls == 1 && !reads);
        assert(protocol.scoreExchange(tool, infer, read) && reads == 1);
        assert(!protocol.scoreExchange(tool, infer, read) && reads == 1);
        protocol = other;
        assert(request(@"/Lap-count_2") && calls == 2);
    }
}
