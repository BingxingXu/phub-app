#include "phub_stars.h"
#include <cassert>
#include <cstdio>
#include <cstring>
#include <vector>

static void played(void *user, const uint8_t *wav, size_t length, double rate) {
  assert(length > 44 && std::memcmp(wav, "RIFF", 4) == 0);
  assert(rate >= 1 && rate <= 1.3);
  ++*static_cast<int *>(user);
}

int main(int argc, char **argv) {
  if (argc != 2) return 64;
  int sounds = 0;
  PhStarsHost host{argv[1], &sounds, played};
  PhError error{};
  PhGame *game = ph_stars_open(&host, &error);
  if (!game) std::fprintf(stderr, "%s\n", error.message);
  assert(game);
  std::vector<uint8_t> pixels(1080 * 540 * 4);
  PhFrame frame{pixels.data(), 1080, 540, 4320, PH_BGRA, pixels.size(), 0};
  // Pause and resume via the in-game control, drag, then play a second round.
  struct Touch { int frame; PhInput event; };
  const Touch touches[] = {
    {12, {PH_DOWN, 1, 1020, 54}}, {13, {PH_UP, 1, 1020, 54}},
    {25, {PH_DOWN, 1, 540, 363}}, {26, {PH_UP, 1, 540, 363}},
    {36, {PH_DOWN, 1, 360, 420}}, {145, {PH_MOVE, 1, 780, 420}},
    {255, {PH_MOVE, 1, 475, 420}}, {370, {PH_UP, 1, 475, 420}},
    {390, {PH_DOWN, 1, 540, 363}}, {391, {PH_UP, 1, 540, 363}},
    {405, {PH_DOWN, 1, 360, 420}}, {520, {PH_MOVE, 1, 780, 420}},
    {630, {PH_MOVE, 1, 475, 420}}, {750, {PH_UP, 1, 475, 420}}
  };
  for (int i = 0; i < 780; ++i) {
    const PhInput *input = nullptr;
    for (const auto &touch : touches)
      if (touch.frame == i) input = &touch.event;
    const auto time = i * 1000000LL / 60;
    if (i == 20) {
      ph_visible(game, false);
      assert(ph_step(game, time, nullptr, 0, &frame) == PH_PENDING);
      ph_visible(game, true);
    }
    auto status = ph_step(game, time, input, input ? 1 : 0, &frame);
    assert(status == PH_OK || (i < 10 && status == PH_PENDING));
    if (i == 60) assert(pixels[3] == 255 && pixels[0] != 0);
  }
  assert(sounds == 6 && frame.sequence >= 770);
  ph_close(game);
  std::puts("PASS embedded Stars · 780 ticks · two rounds · 6 WAV callbacks");
}
