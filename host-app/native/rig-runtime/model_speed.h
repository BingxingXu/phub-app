#pragma once
#include <cstdint>

namespace phub {
struct ModelSpeed {
    int count = 0;
    int64_t firstMs = 0;
    double rate = 0;

    static ModelSpeed measure(int count, int64_t firstNs, int64_t decodeNs) {
        if (count < 2 || count > 64 || firstNs < 0 || decodeNs <= 0) return {};
        return {count, firstNs / 1000000, (count - 1) * 1e9 / decodeNs};
    }
};

} // namespace phub
