// Loaded before Phaser device detection in the GLES build. Feature probes
// create temporary canvases. Only the selected game renderer acquires EGL.
if (typeof __phGL === 'function') (() => {
  const gl = __phGL;
  const constants = {
    ZERO: 0, ONE: 1, NO_ERROR: 0, TRIANGLES: 4, TRIANGLE_STRIP: 5, TRIANGLE_FAN: 6,
    POINTS: 0, LINES: 1, BYTE: 0x1400, UNSIGNED_BYTE: 0x1401, SHORT: 0x1402,
    UNSIGNED_SHORT: 0x1403, FLOAT: 0x1406, RGBA: 0x1908,
    COLOR_BUFFER_BIT: 0x4000, DEPTH_BUFFER_BIT: 256, STENCIL_BUFFER_BIT: 1024,
    BLEND: 0xbe2, CULL_FACE: 0xb44, DEPTH_TEST: 0xb71, SCISSOR_TEST: 0xc11,
    STENCIL_TEST: 0xb90, EQUAL: 0x202, NOTEQUAL: 0x205, ALWAYS: 0x207,
    KEEP: 0x1e00, REPLACE: 0x1e01, INCR: 0x1e02, DECR: 0x1e03,
    SRC_COLOR: 0x300, ONE_MINUS_SRC_COLOR: 0x301, SRC_ALPHA: 0x302,
    ONE_MINUS_SRC_ALPHA: 0x303, DST_ALPHA: 0x304, ONE_MINUS_DST_ALPHA: 0x305,
    DST_COLOR: 0x306, ONE_MINUS_DST_COLOR: 0x307, FUNC_ADD: 0x8006,
    FUNC_SUBTRACT: 0x800a, FUNC_REVERSE_SUBTRACT: 0x800b,
    TEXTURE_2D: 0xde1, TEXTURE_BINDING_2D: 0x8069, TEXTURE_MAG_FILTER: 0x2800,
    TEXTURE_MIN_FILTER: 0x2801, TEXTURE_WRAP_S: 0x2802, TEXTURE_WRAP_T: 0x2803,
    NEAREST: 0x2600, LINEAR: 0x2601, NEAREST_MIPMAP_NEAREST: 0x2700,
    LINEAR_MIPMAP_NEAREST: 0x2701, NEAREST_MIPMAP_LINEAR: 0x2702,
    LINEAR_MIPMAP_LINEAR: 0x2703, REPEAT: 0x2901, CLAMP_TO_EDGE: 0x812f,
    MIRRORED_REPEAT: 0x8370, UNPACK_FLIP_Y_WEBGL: 0x9240,
    UNPACK_PREMULTIPLY_ALPHA_WEBGL: 0x9241, UNPACK_ALIGNMENT: 0xcf5,
    MAX_TEXTURE_SIZE: 0xd33, MAX_TEXTURE_IMAGE_UNITS: 0x8872,
    ARRAY_BUFFER: 0x8892, ELEMENT_ARRAY_BUFFER: 0x8893, ARRAY_BUFFER_BINDING: 0x8894,
    STREAM_DRAW: 0x88e0, STATIC_DRAW: 0x88e4, DYNAMIC_DRAW: 0x88e8,
    VERTEX_SHADER: 0x8b31, FRAGMENT_SHADER: 0x8b30, COMPILE_STATUS: 0x8b81,
    LINK_STATUS: 0x8b82, ACTIVE_UNIFORMS: 0x8b86, ACTIVE_ATTRIBUTES: 0x8b89,
    FRAMEBUFFER: 0x8d40, FRAMEBUFFER_BINDING: 0x8ca6, FRAMEBUFFER_COMPLETE: 0x8cd5,
    FRAMEBUFFER_ATTACHMENT_OBJECT_NAME: 0x8cd1, COLOR_ATTACHMENT0: 0x8ce0,
    DEPTH_STENCIL_ATTACHMENT: 0x821a, DEPTH_STENCIL: 0x84f9, RENDERBUFFER: 0x8d41,
  };
  for (let i = 0; i < 32; i++) constants['TEXTURE' + i] = 0x84c0 + i;
  function bytes(view) {
    if (view instanceof ArrayBuffer) return view;
    if (!ArrayBuffer.isView(view)) throw TypeError('Expected typed array');
    return view.byteOffset || view.byteLength !== view.buffer.byteLength
      ? view.buffer.slice(view.byteOffset, view.byteOffset + view.byteLength) : view.buffer;
  }
  class WebGLRenderingContext {
    constructor(canvas, options) {
      this.canvas = canvas;
      this.options = options;
      this.flip = this.premultiply = false;
    }
    get drawingBufferWidth() { return this.canvas.width; }
    get drawingBufferHeight() { return this.canvas.height; }
    getContextAttributes() { return this.options; }
    getSupportedExtensions() { return []; }
    getExtension() { return null; }
    isContextLost() { return false; }
    getUniformLocation(program, name) {
      const location = gl('getUniformLocation', name, program);
      return location < 0 ? null : { valueOf: () => location };
    }
    getAttribLocation(program, name) { return gl('getAttribLocation', name, program); }
    shaderSource(shader, source) { gl('shaderSource', source, shader); }
    bufferData(target, data, usage) {
      if (typeof data === 'number') gl('bufferData', '', target, usage, data);
      else gl('bufferData', bytes(data), target, usage);
    }
    bufferSubData(target, offset, data) { gl('bufferSubData', bytes(data), target, offset); }
    pixelStorei(pname, value) {
      if (pname === this.UNPACK_FLIP_Y_WEBGL) this.flip = !!value;
      else if (pname === this.UNPACK_PREMULTIPLY_ALPHA_WEBGL) this.premultiply = !!value;
      else gl('pixelStorei', '', pname, value);
    }
    texImage2D(target, level, internal, ...args) {
      let [w, h, border, format, type, data] = args;
      let source = 0;
      if (args.length === 3) {
        [format, type, data] = args;
        w = data.width;
        h = data.height;
        // Phaser Text uploads a blank canvas before asking for its 2D context.
        if (data.getContext && !data.ctx) data.getContext('2d');
        source = data.idNative;
        data = data.data || null;
        border = 0;
      }
      if (target !== this.TEXTURE_2D || border || format !== this.RGBA ||
          internal !== format || type !== this.UNSIGNED_BYTE) throw Error('Expected RGBA8 2D texture');
      gl('texImage2D', data ? bytes(data) : '', level, w, h, source, this.flip, this.premultiply);
    }
    readPixels(x, y, w, h, format, type, dest) {
      if (format !== this.RGBA || type !== this.UNSIGNED_BYTE || !(dest instanceof Uint8Array))
        throw Error('Expected RGBA8 pixel buffer');
      const data = bytes(dest);
      gl('readPixels', data, x, y, w, h);
      if (data !== dest.buffer) dest.set(new Uint8Array(data));
    }
  }
  const proto = WebGLRenderingContext.prototype;
  Object.assign(proto, constants);
  for (const op of `activeTexture attachShader bindBuffer bindFramebuffer bindRenderbuffer bindTexture
    blendEquation blendFunc blendFuncSeparate checkFramebufferStatus clear clearColor clearStencil
    colorMask compileShader copyTexSubImage2D createBuffer createFramebuffer createProgram
    createRenderbuffer createShader createTexture deleteBuffer deleteFramebuffer deleteProgram
    deleteRenderbuffer deleteShader deleteTexture disable disableVertexAttribArray drawArrays enable
    enableVertexAttribArray framebufferRenderbuffer framebufferTexture2D generateMipmap getActiveUniform
    getError getFramebufferAttachmentParameter getParameter getProgramInfoLog getProgramParameter
    getShaderInfoLog getShaderParameter linkProgram renderbufferStorage scissor stencilFunc stencilOp
    stencilMask texParameteri useProgram vertexAttribPointer viewport`.split(/\s+/)) {
    proto[op] = (...args) => gl(op, '', ...args);
  }
  for (let n = 1; n <= 4; n++) {
    for (const t of ['f', 'i']) {
      const op = 'uniform' + n + t;
      proto[op] = (location, ...args) => location == null ? undefined : gl(op, '', +location, ...args);
      proto[op + 'v'] = (location, values) => {
        if (location == null) return;
        const Type = t === 'f' ? Float32Array : Int32Array;
        gl(op + 'v', bytes(values instanceof Type ? values : new Type(values)), +location);
      };
    }
    if (n > 1) {
      const op = 'uniformMatrix' + n + 'fv';
      proto[op] = (location, transpose, values) => {
        if (transpose) throw Error('WebGL matrices cannot be transposed');
        if (location != null) gl(op, bytes(values instanceof Float32Array ? values : new Float32Array(values)), +location);
      };
    }
  }
  globalThis.WebGLRenderingContext = WebGLRenderingContext;
})();
