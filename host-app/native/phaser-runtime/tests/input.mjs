import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

// Real Phaser dispatch, with no GPU needed for event tests.
const events = [];
const context = vm.createContext({
  __phStage: { width: 320, height: 180 },
  __phBoot: '{}',
  __phEmit() {},
  nativeCall(id, op) {
    if (op === 'image') return 32 * 65536 + 32;
    return 0;
  },
  record: (...args) => events.push(args),
});
for (const file of ['environment.js', 'phaser.min.js', 'adapter.js', 'host.js']) {
  const path = file === 'phaser.min.js' ? process.argv[2] : new URL('../js/' + file, import.meta.url);
  vm.runInContext(readFileSync(path, 'utf8'), context, { filename: file });
}
vm.runInContext(`
  new Phaser.Game({ width: 320, height: 180, input: { activePointers: 3 }, scene: {
    create() {
      this.input.on('pointerdown', p => record('down', p.identifier, p.x, p.y));
      this.input.on('pointermove', p => record('move', p.identifier, p.x, p.y));
      this.input.on('pointerup', p => record('up', p.identifier));
      this.input.keyboard?.on('keydown-LEFT', () => record('left'));
      this.input.keyboard?.on('keyup-LEFT', () => record('released'));
    }
  }});
  for (let i = 0; i < 10; i++) advance(i * 17);
`, context);
context.__phInput(1, 4, 50, 60);
context.__phInput(1, 9, 150, 160);
context.__phInput(2, 4, 55, 66);
context.__phInput(3, 9, 150, 160);
context.__phInput(4, 0, 0, 0);
context.__phPost('key', '{"keyCode":37,"down":true}');
context.advance(200);
context.__phPost('hide', '{}');
context.advance(220);
assert.deepEqual(events, [
  ['down', 4, 50, 60], ['down', 9, 150, 160], ['move', 4, 55, 66],
  ['up', 9], ['up', 4], ['left'], ['released'],
]);
console.log('Phaser multi-touch, cancel and keyboard release passed');
