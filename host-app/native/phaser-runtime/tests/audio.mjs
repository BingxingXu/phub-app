import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const context = vm.createContext({
  __phStage: { width: 320, height: 180 },
  __phBoot: '{"audioControl":true}',
  __phEmit() {},
  nativeCall(id, op) {
    if (op === 'image') return 32 * 65536 + 32;
    if (op === 'wav') return 0.5;
    return 0;
  },
});
for (const file of ['environment.js', 'phaser.min.js', 'adapter.js', 'host.js']) {
  const path = file === 'phaser.min.js' ? process.argv[2] : new URL('../js/' + file, import.meta.url);
  vm.runInContext(readFileSync(path, 'utf8'), context, { filename: file });
}
vm.runInContext(`
  new Phaser.Game({ width: 320, height: 180, scene: {
    preload() { this.load.audio('ping', ['ping.wav']); },
    create() { globalThis.sound = this.sound; }
  }});
  for (let i = 0; i < 10; i++) advance(i * 17);
`, context);
const {sound} = context;
assert.ok(sound);
const ping = sound.add('ping', {volume: 0.3});
assert.equal(ping.duration, 0.5);
assert.equal(ping.play(), true);
context.advance(270);
assert.ok(ping.seek > 0.1 && ping.seek < 0.15);
assert.equal(ping.pause(), true);
assert.equal(ping.isPaused, true);
context.advance(950);
assert.equal(ping.resume(), true);
let complete = 0;
ping.on('complete', () => complete++);
context.advance(1400);
assert.equal(complete, 1);
assert.equal(ping.isPlaying, false);
ping.setLoop(true).play();
context.advance(2100);
assert.equal(ping.isPlaying, true);
sound.stopAll();
assert.equal(ping.isPlaying, false);
console.log('Phaser audio cache, playback, pause, resume, completion, looping and stop passed');
