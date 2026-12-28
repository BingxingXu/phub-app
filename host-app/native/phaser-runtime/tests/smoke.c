#include "smoke.h"

static uint8_t *read_file(void *user, bool engine, const char *name, size_t *length) {
  Fixture *f = user;
  if (!engine && !strcmp(name, "game.js") && f->game_js) {
    *length = strlen(f->game_js);
    return (uint8_t *)strdup(f->game_js);
  }
  char path[4096];
  snprintf(path, sizeof path, "%s/%s", engine ? "out/engine" : f->package, name);
  FILE *fp = fopen(path, "rb");
  if (!fp) return NULL;
  assert(fseek(fp, 0, SEEK_END) == 0);
  *length = ftell(fp);
  rewind(fp);
  uint8_t *data = malloc(*length);
  assert(data && fread(data, 1, *length, fp) == *length);
  fclose(fp);
  return data;
}

static void emit(void *user, const char *type, const char *json) {
  Fixture *f = user;
  fprintf(stderr, "%s %s\n", type, json);
  if (!strcmp(type, "snapshot")) {
    assert(strstr(json, "\"score\":0"));
    f->snapshots++;
  } else if (!strcmp(type, "event")) {
    assert(f->snapshots == f->settlements + 1);
    if (strstr(json, "\"settlement\"")) {
      assert(strstr(json, "\"score\":3") && f->scores == 2 * f->snapshots);
      f->settlements++;
    } else {
      assert(strstr(json, f->scores % 2 ? "\"score\":2" : "\"score\":1"));
      f->scores++;
    }
  } else if (!strcmp(type, "backdrop")) {
    assert(strstr(json, "assets/sky.png"));
    f->backdrops++;
  }
}

static void audio(void *user, const char *path, double rate) {
  Fixture *f = user;
  assert(!strcmp(path, f->game_js && f->sounds ? "b/ring.wav" : "assets/chime.wav"));
  assert(rate >= 1 && rate <= 1.3);
  f->sounds++;
}

PhHost fixture_host(Fixture *f) {
  return (PhHost){f, read_file, emit, audio};
}

static uint8_t pixels[1080 * 540 * 4];

static void stars(const char *package) {
  Fixture f = {.package = package};
  PhConfig config = {PH_ABI_VERSION, 1080, 540};
  PhFrame frame = {pixels, 1080, 540, 4320, PH_RGBA, sizeof pixels};
  PhError error;
  PhGame *g = ph_open(&config, fixture_host(&f), &error);
  if (!g) fprintf(stderr, "open: %s\n", error.message);
  assert(g);
  const PhInput taps[] = {
    {PH_DOWN, 1, 1020, 54}, {PH_DOWN, 1, 540, 363}, {PH_DOWN, 1, 360, 420},
    {PH_MOVE, 1, 780, 420}, {PH_MOVE, 1, 475, 420}, {PH_UP, 1, 475, 420},
    {PH_DOWN, 1, 540, 363}, {PH_DOWN, 1, 360, 420}, {PH_MOVE, 1, 780, 420},
    {PH_MOVE, 1, 475, 420}, {PH_UP, 1, 475, 420}
  };
  const int times[] = {12, 25, 36, 145, 255, 370, 390, 405, 520, 630, 750};
  uint64_t shown = 0;
  for (int i = 0; i < 780; i++) {
    PhInput touch = {0};
    for (size_t k = 0; k < sizeof taps / sizeof taps[0]; k++) {
      if (i == times[k]) touch = taps[k];
      if ((k == 0 || k == 1 || k == 6) && i == times[k] + 1)
        touch = (PhInput){PH_UP, 1, taps[k].x, taps[k].y};
    }
    int64_t us = i * 1000000LL / 60;
    if (i == 20) {
      ph_visible(g, false);
      assert(ph_step(g, us + 3000000, NULL, 0, &frame) == PH_PENDING);
      ph_visible(g, true);
    }
    PhStatus status = ph_step(g, us + (i >= 20 ? 3000000 : 0), &touch, !!touch.action, &frame);
    if (status < 0) fprintf(stderr, "frame %d: %s\n", i, ph_error(g)->message);
    assert(status == PH_OK || (i < 10 && status == PH_PENDING));
    if (status == PH_OK) assert(frame.sequence == ++shown);
    if (i == 20 || i == 60 || i == 375 || i == 415 || i == 770) {
      size_t visible = 0;
      for (size_t j = 3; j < sizeof pixels; j += 4) visible += pixels[j] > 100;
      assert(visible > 5000);
      char path[80];
      snprintf(path, sizeof path, "out/%d.rgba", i);
      FILE *output = fopen(path, "wb");
      assert(output && fwrite(pixels, 1, sizeof pixels, output) == sizeof pixels);
      fclose(output);
    }
  }
  ph_close(g);
  fprintf(stderr, "stars: %llu frames, 2 settlements, 6 sounds, %zu bytes/frame\n",
          (unsigned long long)shown, sizeof pixels);
}

int main(int argc, char **argv) {
  assert(argc == 3);
  stars(argv[1]);
  test_resources(argv[2]);
  test_limits(argv[1]);
  return 0;
}
