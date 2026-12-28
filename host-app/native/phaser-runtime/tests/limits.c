#include "smoke.h"
#include <pthread.h>
#include <unistd.h>

extern size_t ph_live_stores(void);

static void expect_failure(const char *package, PhConfig config, const char *script,
                           PhStatus code, const char *reason) {
  Fixture f = {.package = package, .game_js = script};
  PhError error;
  PhGame *g = ph_open(&config, fixture_host(&f), &error);
  fprintf(stderr, "expected %d, got %d (%s)\n", code, error.code, error.message);
  assert(ph_live_stores() == 0);
  assert(!g && error.code == code && strstr(error.message, reason));
}

static void *stop(void *arg) {
  usleep(20000);
  ph_interrupt(arg);
  return NULL;
}

void test_limits(const char *package) {
  PhConfig config = {PH_ABI_VERSION, 8, 8};
  expect_failure(package, config, "nativeCall(0,'read','../level.json')", PH_DENIED, "../level.json");
  expect_failure(package, config, "nativeCall(0,'read','assets/../game.js')", PH_DENIED, "../game.js");
  expect_failure(package, config, "nativeCall(0,'read','https://invalid/')", PH_DENIED, "https:");
  expect_failure(package, config, "nativeCall(0,'read','/etc/passwd')", PH_DENIED, "/etc/");
  expect_failure(package, config,
    "const c=document.createElement('canvas'); c.width=4097; c.getContext('2d')",
    PH_LIMIT, "canvas");
  config.canvas_bytes = 256 * 1024;
  expect_failure(package, config,
    "const c=document.createElement('canvas'); c.width=600; c.getContext('2d')",
    PH_LIMIT, "canvas");
  config.canvas_bytes = 0;
  config.image_bytes = 1024;
  expect_failure(package, config, "new Image().src='assets/star.png'", PH_LIMIT, "assets/star.png");
  config.image_bytes = 0;
  config.max_jobs = 4;
  expect_failure(package, config, "function loop(){Promise.resolve().then(loop)}loop()",
                 PH_TIMEOUT, "microtask");
  config.max_jobs = 0;
  config.timeout_ms = 700;
  expect_failure(package, config, "Promise.resolve().then(()=>{while(true){}})",
                 PH_TIMEOUT, "game.js");
  config.timeout_ms = 0;
  config.heap_bytes = 1024 * 1024;
  expect_failure(package, config, "", PH_LIMIT, "");
  config.heap_bytes = 0;
  config.stack_bytes = 128 * 1024;
  expect_failure(package, config, "function overflow(){overflow()}overflow()", PH_LIMIT, "stack");
  config.stack_bytes = 0;

  Fixture f = {.package = package, .game_js = "setTimeout(()=>{while(true){}},0)"};
  PhError error;
  PhGame *g = ph_open(&config, fixture_host(&f), &error);
  assert(g);
  pthread_t thread;
  assert(!pthread_create(&thread, NULL, stop, g));
  uint8_t data[256];
  PhFrame frame = {data, 8, 8, 32, PH_RGBA, sizeof data};
  assert(ph_step(g, 0, NULL, 0, &frame) == PH_INTERRUPTED);
  assert(!pthread_join(thread, NULL));
  assert(ph_post(g, &(PhMessage){"show", "{}"}) == PH_INTERRUPTED);
  ph_close(g);

  f.game_js = "setTimeout(()=>phub.game.snapshot({phase:'play',round:1,score:0}),1)";
  for (int i = 0; i < 20; ++i) {
    g = ph_open(&config, fixture_host(&f), &error);
    assert(g && ph_step(g, 0, NULL, 0, &frame) == PH_PENDING);
    assert(ph_live_stores() == 1);
    ph_close(g);
    assert(ph_live_stores() == 0);
  }
  assert(f.snapshots == 0);
  fprintf(stderr, "limits: external interrupt and 20 clean shutdowns passed\n");
}
