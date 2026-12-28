// Phaser Examples adaptations for Phaser 3.90.0. See the source table in the runtime README.
new Phaser.Game({
  type: Phaser.WEBGL, width: 320, height: 180, backgroundColor: '#000000',
  render: { antialias: false }, audio: { noAudio: true },
  scene: {
    create() {
      const tile = (x, y) => this.add.image(x, y, '__WHITE').setDisplaySize(32, 32);
      tile(24, 30).setTint(0xff0000);
      tile(78, 30).setTint(0xff0000).setAlpha(0.5);
      tile(132, 30).setTint(0xff0000);
      tile(132, 30).setTint(0x00ff00).setBlendMode(Phaser.BlendModes.ADD);
      tile(186, 30).setTint(0xff0000, 0x00ff00, 0x0000ff, 0xff0000);
      const black = this.textures.createCanvas('ink', 8, 8);
      black.context.fillStyle = '#000000';
      black.context.fillRect(0, 0, 8, 8);
      black.refresh();
      this.add.image(240, 30, 'ink').setScale(4).setTintFill(0x00ffff);

      const rt = this.add.renderTexture(30, 104, 40, 40);
      const rect = this.add.rectangle(0, 0, 20, 20, 0xff00ff).setVisible(false);
      rt.draw(rect, 20, 20);
      const mask = this.make.graphics({ add: false }).fillStyle(0xffffff).fillRect(72, 88, 16, 32);
      tile(88, 104).setMask(mask.createBitmapMask(mask));
      const ink = this.textures.addDynamicTexture('mask', 32, 32);
      ink.fill(0xffffff, 1, 0, 0, 16, 32);
      const source = this.make.image({ x: 150, y: 104, key: 'mask', add: false });
      tile(150, 104).setTint(0x00ff00).setMask(source.createBitmapMask());
      this.add.text(206, 92, 'WebGL', { fontSize: '22px' });

      this.game.events.once('postrender', () => {
        const gl = this.game.context;
        const pixel = new Uint8Array(4);
        const cases = [
          [24, 30, 255, 0, 0], [78, 30, 128, 0, 0], [132, 30, 255, 255, 0],
          [171, 15, 255, 0, 0], [200, 15, 0, 255, 0], [171, 44, 0, 0, 255],
          [240, 30, 0, 255, 255], [30, 104, 255, 0, 255], [14, 104, 0, 0, 0],
          [80, 104, 255, 255, 255], [96, 104, 0, 0, 0], [142, 104, 0, 255, 0], [158, 104, 0, 0, 0],
        ];
        for (const [x, y, ...rgb] of cases) {
          gl.readPixels(x, 179 - y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, pixel);
          if (rgb.some((value, i) => Math.abs(pixel[i] - value) > 28))
            throw Error('WebGL example ' + x + ',' + y + ' got ' + pixel);
        }
        const glyphs = new Uint8Array(100 * 38 * 4);
        gl.readPixels(206, 52, 100, 38, gl.RGBA, gl.UNSIGNED_BYTE, glyphs);
        if (!glyphs.some((value, i) => i % 4 === 0 && value > 128)) throw Error('No text pixels');
        const error = gl.getError();
        if (error) throw Error('GL error ' + error);
        phub.game.snapshot({ phase: 'play', round: 1, score: cases.length + 1 });
      });
    }
  }
});
