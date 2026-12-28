// Run against the real context after Phaser has allocated its default pipelines.
new Phaser.Game({
  type: Phaser.WEBGL, width: 320, height: 180, audio: { noAudio: true },
  scene: {
    create() {
      const gl = this.game.context;
      let checks = 0;
      const bytes = () => __phGL('resourceBytes', '');
      const start = bytes();
      function usage(n) {
        if (bytes() !== start + n) throw Error('GPU accounting ' + (bytes() - start) + ' expected ' + n);
        checks++;
      }
      function limited(fn) {
        try { fn(); } catch (e) {
          if (!(e instanceof RangeError) || !e.message.includes('WebGL budget')) throw e;
          checks++;
          return;
        }
        throw Error('WebGL budget not enforced');
      }
      const buffer = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
      const allocate = n => gl.bufferData(gl.ARRAY_BUFFER, n, gl.DYNAMIC_DRAW);
      allocate(256);
      usage(256);
      allocate(128);
      usage(128);
      limited(() => allocate(64 * 1024 * 1024 + 1));
      usage(128);
      gl.deleteBuffer(buffer);
      usage(0);

      const t = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, t);
      const texture = size => gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, size, size, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
      texture(16);
      texture(8);
      usage(256);
      gl.generateMipmap(gl.TEXTURE_2D);
      usage(340);
      gl.generateMipmap(gl.TEXTURE_2D);
      usage(340);
      gl.deleteTexture(t);
      usage(0);

      const r = gl.createRenderbuffer();
      gl.bindRenderbuffer(gl.RENDERBUFFER, r);
      gl.renderbufferStorage(gl.RENDERBUFFER, gl.DEPTH_STENCIL, 16, 16);
      usage(1024);
      gl.deleteRenderbuffer(r);
      usage(0);

      const shader = gl.createShader(gl.FRAGMENT_SHADER);
      limited(() => gl.shaderSource(shader, ' '.repeat(256 * 1024 + 1)));
      gl.deleteShader(shader);
      const buffers = [];
      limited(() => {
        for (let i = 0; i <= 1024; i++) buffers.push(gl.createBuffer());
      });
      for (const b of buffers) gl.deleteBuffer(b);
      const first = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, first);
      allocate(36 * 1024 * 1024);
      const big = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, big);
      limited(() => texture(4096));
      gl.deleteTexture(big);
      const depth = gl.createRenderbuffer();
      gl.bindRenderbuffer(gl.RENDERBUFFER, depth);
      limited(() => gl.renderbufferStorage(gl.RENDERBUFFER, gl.DEPTH_STENCIL, 4096, 4096));
      gl.deleteRenderbuffer(depth);
      const second = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, second);
      limited(() => allocate(64 * 1024 * 1024));
      usage(36 * 1024 * 1024);
      gl.deleteBuffer(first);
      allocate(1024);
      gl.deleteBuffer(second);
      usage(0);
      if (gl.getError()) throw Error('GL error after quota checks');
      this.game.events.once('postrender', () => phub.game.snapshot({ phase: 'play', round: 1, score: checks }));
    }
  }
});
