#include "../clear_key.hpp"
#include <cassert>
#include <fstream>
#include <iostream>
#include <vector>
#include <iterator>

using Movie = phub_media::ClearKeyMovie;
static const std::string kid = "00112233445566778899aabbccddeeff";
static const std::string key = "0123456789ABCDEF0123456789ABCDEF";
static bool active() { return true; }

static void Load(Movie &movie, const char *path) {
    std::ifstream file(path, std::ios::binary);
    assert(file);
    uint8_t block[809];
    do {
        file.read(reinterpret_cast<char *>(block), sizeof(block));
        if (file.gcount()) assert(movie.Append(block, file.gcount()));
    } while (file);
    assert(!movie.Size());
}

int main(int argc, char **argv) {
    assert(argc == 3 && Movie::Valid(kid, key));
    assert(!Movie::Valid(kid.substr(1), key) && !Movie::Valid(kid, key + "0"));
    assert(!Movie::Valid(kid, std::string(32, 'z')));
    Movie first;
    Load(first, argv[1]);
    assert(first.Prepare(kid, key, active));
    assert(first.Size() > 10000);
    uint8_t data[16] = {};
    assert(first.Read(4, data, 4) == 4 && !memcmp(data, "ftyp", 4));
    assert(first.Read(UINT64_MAX, data, 1) == 0);
    assert(first.Read(first.Size() - 1, data, 16) == 1);
    assert(!first.Append(data, 1) && !first.Prepare(kid, key, active));
    Movie invalid;
    assert(!invalid.Append(data, Movie::kLimit + 1));
    assert(!invalid.Prepare(kid, key, active));
    Movie cancelled;
    Load(cancelled, argv[1]);
    int checks = 0;
    assert(!cancelled.Prepare(kid, key, [&]{ return ++checks < 5; }));
    assert(!cancelled.Size() && !cancelled.Read(0, data, 4));
    Movie other;
    Load(other, argv[1]);
    assert(!other.Prepare(key, kid, active));
    assert(!other.Size() && !other.Read(0, data, 4));
    Movie plain;
    Load(plain, argv[2]);
    assert(!plain.Prepare(kid, key, active));
    std::cout << "ClearKey authorized in-memory MP4, range, bounds, wrong KID, plaintext, cancellation OK\n";
}
