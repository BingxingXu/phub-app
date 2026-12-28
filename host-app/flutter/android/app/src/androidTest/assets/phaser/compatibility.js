// Run the same game in Android WebView and in the QuickJS/Skia host.
(() => {
  const results = window.results = {};
  const report = (name, result) => { results[name] = result; };
  const check = (name, fn) => {
    try { fn(); report(name, 'ok'); }
    catch (e) { report(name, String(e)); }
  };
  function assert(value, message) { if (!value) throw Error(message); }
  function canvas(w, h) {
    const c = document.createElement('canvas');
    c.width = w;
    c.height = h;
    return c.getContext('2d');
  }
  function pixel(c, x, y, channel) {
    const rgba = c.getImageData(x, y, 1, 1).data;
    assert(rgba[channel] > 225 && rgba[3] > 225, [x, y, ...rgba].join(','));
  }
  const tile = canvas(2, 2);
  tile.fillStyle = 'red';
  tile.fillRect(0, 0, 1, 2);
  tile.fillStyle = 'blue';
  tile.fillRect(1, 0, 1, 2);
  check('pattern', () => {
    const c = canvas(16, 16);
    c.fillStyle = c.createPattern(tile.canvas, 'repeat');
    c.fillRect(0, 0, 16, 16);
    pixel(c, 12, 8, 0);
    pixel(c, 13, 8, 2);
  });
  check('gradient', () => {
    const c = canvas(64, 64);
    const g = c.createLinearGradient(0, 0, 64, 0);
    g.addColorStop(1, 'blue');
    g.addColorStop(0, 'red');
    c.fillStyle = g;
    c.fillRect(0, 0, 64, 20);
    pixel(c, 1, 10, 0);
    pixel(c, 62, 10, 2);
    const r = c.createRadialGradient(30, 40, 0, 30, 40, 20);
    r.addColorStop(0, 'blue');
    r.addColorStop(1, 'red');
    c.fillStyle = r;
    c.fillRect(0, 20, 64, 44);
    pixel(c, 30, 40, 2);
    pixel(c, 52, 40, 0);
  });
  check('line', () => {
    const c = canvas(32, 16);
    c.setLineDash([4]);
    c.save();
    c.setLineDash([]);
    c.restore();
    assert(c.getLineDash().join() === '4,4', 'dash restore');
    c.lineWidth = 2;
    c.moveTo(0, 4);
    c.lineTo(32, 4);
    c.stroke();
    pixel(c, 2, 4, 3);
    assert(!c.getImageData(6, 4, 1, 1).data[3], 'solid gap');
  });
  check('shadow', () => {
    const c = canvas(32, 16);
    c.shadowColor = 'red';
    c.shadowOffsetX = 10;
    c.fillRect(0, 0, 6, 6);
    pixel(c, 12, 2, 0);
  });
  check('text', () => {
    const c = canvas(80, 40);
    c.font = '20px sans-serif';
    const m = c.measureText('Ag');
    assert(m.actualBoundingBoxRight > 0 && m.actualBoundingBoxAscent > 0 && m.width > 0, JSON.stringify(m));
    c.textAlign = 'right';
    c.fillText('Ag', 55, 25);
    assert(c.getImageData(5, 0, 49, 40).data.some(v => v), 'text not right aligned');
  });
  check('smoothing', () => {
    const c = canvas(32, 32);
    c.imageSmoothingEnabled = false;
    c.drawImage(tile.canvas, 0, 0, 32, 32);
    pixel(c, 15, 8, 0);
    pixel(c, 16, 8, 2);
  });
  new Phaser.Game({
    type: Phaser.CANVAS, width: 320, height: 180, audio: { noAudio: true },
    fps: { forceSetTimeOut: true },
    physics: { default: 'arcade', arcade: { gravity: { y: 0 } }, matter: { gravity: { y: 0 } } },
    scene: {
      physics: { matter: { gravity: { y: 0 } } },
      create() {
        this.textures.addCanvas('tile', tile.canvas);
        check('tileSprite', () => {
          const sprite = this.add.tileSprite(16, 16, 32, 32, 'tile');
          this.add.container(2, 0, [sprite]);
          sprite.tilePositionX = 1;
          this.game.events.once('postrender', () => check('tilePixels', () => {
            pixel(this.game.context, 10, 10, 2);
            pixel(this.game.context, 11, 10, 0);
          }));
        });
        // Small deterministic adaptations of Phaser Examples. See the fixture index.
        check('animation', () => {
          this.anims.create({ key: 'cycle', frames: [{ key: 'tile' }, { key: '__WHITE' }],
            frameRate: 10, repeat: 1 });
          const sprite = this.add.sprite(80, 80, 'tile').play('cycle');
          sprite.anims.update(110, 110);
          assert(sprite.texture.key === '__WHITE', 'animation did not advance');
          sprite.anims.update(220, 110);
          assert(sprite.texture.key === 'tile', 'animation did not repeat');
        });
        check('arcade', () => {
          const box = this.add.rectangle(90, 80, 8, 8, 0xffffff);
          this.physics.add.existing(box);
          box.body.setVelocityX(120);
          const x = box.body.x;
          this.physics.world.step(1 / 60);
          assert(box.body.x > x, 'arcade motion');
        });
        check('matter', () => {
          const body = this.matter.add.rectangle(120, 120, 10, 10);
          this.matter.body.setVelocity(body, { x: 2, y: 0 });
          this.matter.world.step(1000 / 60);
          assert(body.position.x > 120, 'matter motion');
        });
        check('tilemap', () => {
          const map = this.make.tilemap({ data: [[0, 0], [0, 0]], tileWidth: 2, tileHeight: 2 });
          const tiles = map.addTilesetImage('tile', 'tile', 2, 2, 0, 0, 0);
          const layer = map.createLayer(0, tiles, 40, 40);
          assert(layer.getTileAt(1, 1).index === 0, 'tile lookup');
        });
        check('particles', () => {
          const emitter = this.add.particles(140, 90, 'tile', { emitting: false, lifespan: 1000 });
          emitter.explode(4);
          assert(emitter.getAliveParticleCount() === 4, 'particle burst');
        });
        check('tween', () => {
          const target = { x: 0 };
          const tween = this.tweens.add({ targets: target, x: 100, duration: 1000 });
          tween.seek(500, 10);
          assert(target.x > 45 && target.x < 55, 'tween x=' + target.x);
        });
        check('mask', () => {
          const rect = this.make.graphics({ add: false }).fillRect(190, 70, 20, 20);
          this.add.rectangle(200, 80, 60, 60, 0xff0000).setMask(rect.createGeometryMask());
        });
        check('camera', () => {
          this.cameras.add(270, 0, 50, 50).setBackgroundColor(0x00ff00).setScroll(500, 500);
        });
        this.game.events.once('postrender', () => check('scenePixels', () => {
          const c = this.game.context;
          pixel(c, 40, 40, 0);
          pixel(c, 200, 80, 0);
          assert(c.getImageData(220, 80, 1, 1).data[0] === 0, 'mask did not clip');
          pixel(c, 310, 20, 1);
        }));
        this.game.events.once('postrender', () => {
          report('frame', 'ok');
          if (typeof phub === 'undefined') return;
          const failed = Object.entries(results).filter(([, result]) => result !== 'ok');
          if (failed.length) throw Error(JSON.stringify(failed));
          phub.game.snapshot({ phase: 'play', round: 1, score: Object.keys(results).length });
        });
      }
    }
  });
})();
