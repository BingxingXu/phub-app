#include "../shared/recent_progress.h"
#include <cassert>
#include <iostream>
int main() {
  phub::RecentProgress p, decoded;
  for (const auto* text : {"", "p101", "p01", "p-1", "p2.5", "r2/1", "r1/0", "r0/2147483648", "r1/2/3", "p23\n", "c1"})
    assert(!phub::RecentProgress::Read(text, p));
  for (const auto* text : {"p0", "p100", "r0/12", "r2147483647/2147483647", "c"}) {
    assert(phub::RecentProgress::Read(text, p));
    assert(phub::RecentProgress::Decode(p.Pack(), decoded));
    assert(decoded.Text() == text);
  }
  for (uint64_t bad : {0ULL, 2ULL, 0xffffffffffffffffULL, 102ULL<<32, (11ULL<<32)|5})
    assert(!phub::RecentProgress::Decode(bad, decoded));
  std::cout << "PASS recent progress wire and shared memory validation\n";
}
