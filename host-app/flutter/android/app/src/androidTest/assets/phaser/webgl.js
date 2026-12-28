// A textured sprite and a user-defined fragment shader must reach GLES.
new Phaser.Game({
  type: Phaser.WEBGL, width: 320, height: 180, backgroundColor: '#000000',
  audio: { noAudio: true }, render: { antialias: false, preserveDrawingBuffer: true },
  scene: {
    create() {
      if (this.game.renderer.type !== Phaser.WEBGL) throw Error('WebGL required');
      const texture = this.textures.createCanvas('blue', 16, 16);
      texture.context.fillStyle = '#0000ff';
      texture.context.fillRect(0, 0, 16, 16);
      texture.refresh();
      this.add.image(40, 40, 'blue');
      const shader = new Phaser.Display.BaseShader('green',
        'precision mediump float; void main(){gl_FragColor=vec4(0.,1.,0.,1.);}');
      this.add.shader(shader, 120, 40, 40, 40);
      const pipeline = new Phaser.Renderer.WebGL.Pipelines.SinglePipeline({
        game: this.game,
        fragShader: 'precision mediump float; void main(){gl_FragColor=vec4(1.,0.,0.,1.);}',
      });
      this.renderer.pipelines.add('red', pipeline);
      this.add.image(180, 40, 'blue').setPipeline('red');
      this.add.image(240, 40, 'blue').postFX.addColorMatrix().negative();
      this.lights.enable().setAmbientColor(0x000000);
      this.lights.addLight(280, 40, 70, 0x00ffff, 2);
      this.add.image(280, 40, '__WHITE').setDisplaySize(16, 16).setPipeline('Light2D');
      let frame = 0;
      this.game.events.on('postrender', () => {
        const gl = this.game.context;
        const pixel = new Uint8Array(4);
        for (const [x, expected] of [[40, '001'], [120, '010'], [180, '100'], [240, '110'], [280, '011']]) {
          gl.readPixels(x, 139, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, pixel);
          if ([0, 1, 2].some(i => expected[i] === '1' ? pixel[i] < 230 : pixel[i] > 20) ||
              pixel[3] !== 255) throw Error('pixel ' + x + ': ' + pixel);
        }
        const error = gl.getError();
        if (error) throw Error('GL error ' + error);
        phub.game.snapshot({ phase: 'play', round: ++frame, score: 5 });
      });
    }
  }
});
