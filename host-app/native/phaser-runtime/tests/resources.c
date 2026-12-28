#include "smoke.h"

void test_resources(const char *package) {
  Fixture f = {.package = package, .game_js =
    "const a = new Image(), b = new Image();"
    "a.src = 'a/p.png'; b.src = 'b/p.png';"
    "if (a.width !== 216 || b.width !== 412) throw Error('aliased images');"
    "const canvas = document.createElement('canvas');"
    "canvas.width = 37; canvas.height = 21;"
    "const c = canvas.getContext('2d');"
    "c.font = '18px sans-serif';"
    "if (!(c.measureText('星星').width > 0)) throw Error('Chinese text');"
    "c.fillStyle = '#ff0000'; c.globalAlpha = 0.5; c.fillRect(0, 0, 37, 21);"
    "const copy = c.getImageData(0, 0, 1, 1);"
    "if (copy.data[0] !== 255 || Math.abs(copy.data[3] - 128) > 1) throw Error('read');"
    "copy.data.set([0, 255, 0, 255]); c.putImageData(copy, 1, 0);"
    "if (c.getImageData(1, 0, 1, 1).data[1] !== 255) throw Error('write');"
    "const loader = {}; Phaser.Loader.FileTypesManager.install(loader);"
    "loader.audio('first', 'assets/chime.wav').audio('second', 'b/ring.wav');"
    "const sound = new Phaser.Sound.NoAudioSoundManager({});"
    "sound.play('first'); sound.play('second');"
    "__phPresent(canvas);"
  };
  PhConfig config = {PH_ABI_VERSION, 37, 21};
  PhError error;
  PhGame *g = ph_open(&config, fixture_host(&f), &error);
  if (!g) fprintf(stderr, "resource error: %s\n", error.message);
  assert(g && f.sounds == 2);
  assert(ph_post(g, &(PhMessage){"viewport", "{\"width\":1280,\"height\":800}"}) == PH_OK);
  uint8_t data[160 * 21];
  memset(data, 0xaa, sizeof data);
  PhFrame frame = {data, 37, 21, 160, PH_BGRA, sizeof data - 1};
  assert(ph_step(g, 0, NULL, 0, &frame) == PH_INVALID);
  frame.capacity++;
  frame.rowBytes = 147;
  assert(ph_step(g, 0, NULL, 0, &frame) == PH_INVALID);
  frame.rowBytes = UINT32_MAX;
  assert(ph_step(g, 0, NULL, 0, &frame) == PH_INVALID);
  frame.rowBytes = 160;
  assert(ph_step(g, 0, NULL, 0, &frame) == PH_OK);
  assert(data[0] == 0 && data[2] == data[3] && abs(data[3] - 128) <= 1);
  assert(data[5] == 255 && data[7] == 255);
  for (int row = 0; row < 21; ++row) assert(data[160 * row + 159] == 0xaa);
  frame.format = PH_RGBA;
  assert(ph_step(g, 1000, NULL, 0, &frame) == PH_OK);
  assert(data[0] == data[3] && data[2] == 0);
  ph_close(g);
  fprintf(stderr, "resources: distinct paths, WAVs, text, pixels, stride and formats passed\n");
}
