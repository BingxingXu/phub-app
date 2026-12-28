#include "smoke.h"

// Run the same deterministic scene as the WebView/QuickJS comparison on a
// raster session. The caller supplies a directory containing game.js.
static uint8_t *read_asset(void *opaque, bool engine, const char *name, size_t *length) {
  char path[4096];
  snprintf(path, sizeof path, "%s/%s", engine ? "out/engine" : (char *)opaque, name);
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

static bool passed;
static void report(void *user, const char *type, const char *json) {
  fprintf(stderr, "%s %s\n", type, json);
  if (!strcmp(type, "snapshot")) passed = true;
}

int main(int argc, char **argv) {
  assert(argc == 2);
  PhConfig config = {PH_ABI_VERSION, 320, 180};
  PhError error;
  PhGame *g = ph_open(&config, (PhHost){argv[1], read_asset, report, NULL}, &error);
  if (!g) { fprintf(stderr, "%s\n", error.message); return 1; }
  static uint8_t pixels[320 * 180 * 4];
  PhFrame frame = {pixels, 320, 180, 1280, PH_RGBA, sizeof pixels};
  for (int i = 0; i < 30 && !passed; ++i) {
    if (ph_step(g, i * 16667, NULL, 0, &frame) < 0) {
      fprintf(stderr, "%s\n", ph_error(g)->message);
      ph_close(g);
      return 1;
    }
  }
  ph_close(g);
  return passed && frame.sequence > 0 ? 0 : 1;
}
