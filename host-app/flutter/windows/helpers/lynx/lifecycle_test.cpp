#include "lifecycle.h"
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <cassert>

using namespace phub::lynx_host;
int main() {
  Lifecycle bili(false, true);
  assert(!bili.Receive(painted));
  assert(bili.Receive(loaded));
  Lifecycle seven(true, true);
  assert(!seven.Receive(loaded));
  assert(seven.Receive(painted));
  assert(!seven.Receive(failed) && !seven.Running());
  Lifecycle game(true), tv(false);
  assert(!game.Receive(loaded));
  assert(!game.Receive(painted));
  assert(!game.Receive(storage));
  assert(!tv.Receive(navigation));
  assert(!tv.Receive(painted));
  assert(!tv.Receive(loaded));
  assert(!tv.Receive(intro));
  assert(game.Receive(intro) && game.Running());
  assert(!game.Receive(intro));
  game.Close();
  assert(!game.Running());
  assert(!game.Receive(intro));
  assert(tv.Receive(storage) && tv.Running());
  assert(!tv.Receive(failed) && !tv.Running());
  Lifecycle merged(true), invalid(false);
  assert(!merged.Receive(0));
  assert(merged.Receive(loaded | painted | intro));
  assert(!invalid.Receive(loaded | painted | navigation | storage | failed));
  assert(!invalid.Running());
  Lifecycle reopened(true);
  assert(!reopened.Receive(intro));
  assert(!reopened.Receive(loaded));
  assert(!reopened.Receive(failed));
  assert(!reopened.Receive(painted));
}
