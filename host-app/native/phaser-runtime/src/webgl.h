// GLES bridge for the pinned Phaser renderer in trusted builds. One EGL
// context per game. A pbuffer keeps programs alive across window changes.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "webgl_budget.h"

typedef struct {
  EGLDisplay display;
  EGLConfig config;
  EGLContext context;
  EGLSurface buffer;
  GLBudget *budget;
  bool rendered;
} PhWebGL;

static void webgl_close(PhWebGL *gl) {
  if (!gl->display) return;
  if (gl->context && eglGetCurrentContext() == gl->context)
    eglMakeCurrent(gl->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  if (gl->buffer) eglDestroySurface(gl->display, gl->buffer);
  if (gl->context) eglDestroyContext(gl->display, gl->context);
  free(gl->budget);
  eglTerminate(gl->display);
  *gl = (PhWebGL){0};
}

static bool webgl_open(PhWebGL *gl, int width, int height) {
  if (gl->display) return false;
  EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  if (!display || !eglInitialize(display, NULL, NULL)) return false;
  gl->display = display;
  gl->budget = calloc(1, sizeof *gl->budget);
  if (!gl->budget) {
    webgl_close(gl);
    return false;
  }
  EGLint surfaces = EGL_PBUFFER_BIT;
#ifdef __ANDROID__
  surfaces |= EGL_WINDOW_BIT;
#endif
  const EGLint config[] = {
      EGL_SURFACE_TYPE, surfaces, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
      EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
      EGL_STENCIL_SIZE, 8, EGL_SAMPLE_BUFFERS, 0, EGL_NONE};
  const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  const EGLint size[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
  EGLint count = 0;
  if (!eglChooseConfig(display, config, &gl->config, 1, &count) || !count) goto failed;
  gl->context = eglCreateContext(display, gl->config, EGL_NO_CONTEXT, version);
  gl->buffer = eglCreatePbufferSurface(display, gl->config, size);
  if (!gl->context || !gl->buffer || !eglMakeCurrent(display, gl->buffer, gl->buffer, gl->context))
    goto failed;
  glPixelStorei(GL_PACK_ALIGNMENT, 1);
  glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
  return true;
failed:
  webgl_close(gl);
  return false;
}

extern bool ph_webgl_source(void *, int, int, int, bool, uint8_t *);

static bool gl_area(int w, int h) {
  return w > 0 && h > 0 && w <= 4096 && h <= 4096;
}

static void flip_rows(uint8_t *data, int w, int h) {
  uint8_t row[4096 * 4];
  for (int y = 0; y < h / 2; ++y) {
    uint8_t *a = data + 4 * w * y, *b = data + 4 * w * (h - 1 - y);
    memcpy(row, a, w * 4);
    memcpy(a, b, w * 4);
    memcpy(b, row, w * 4);
  }
}

static JSValue gl_dispatch(JSContext *ctx, PhWebGL *gl, void *store, const char *op,
                           const char *str, uint8_t *buf, size_t len, const double *v) {
  GLint a = v[0], b = v[1], c = v[2], d = v[3], e = v[4], f = v[5], n = 0;
  GLuint handle = a;
#define IS(name) (!strcmp(op, #name))
#define DO(name, call) if (IS(name)) { call; return JS_UNDEFINED; }
#define INT(name, call) if (IS(name)) { return JS_NewInt32(ctx, (call)); }
  if (!gl->context || eglGetCurrentContext() != gl->context)
    return JS_ThrowInternalError(ctx, "No current WebGL context");
  GLBudget *budget = gl->budget;
#define CHECK_COUNT() if (budget->count >= GL_OBJECT_LIMIT) return budget_error(ctx, "objects")
#define CHECK_STORAGE() do { \
    if (!fits(budget, item, &next)) return budget_error(ctx, "storage"); \
    GLenum prior = glGetError(); \
    if (prior) return JS_ThrowInternalError(ctx, "WebGL error before allocation: 0x%x", prior); \
  } while (0)
  INT(resourceBytes, budget->bytes)
  DO(present, gl->rendered = true)
  INT(getError, glGetError())
  if (IS(getParameter)) {
    switch (a) {
      case GL_MAX_TEXTURE_IMAGE_UNITS: case GL_MAX_TEXTURE_SIZE:
      case GL_TEXTURE_BINDING_2D: case GL_FRAMEBUFFER_BINDING: case GL_ARRAY_BUFFER_BINDING:
        glGetIntegerv(a, &n);
        if (a == GL_MAX_TEXTURE_SIZE && n > 4096) n = 4096;
        return JS_NewInt32(ctx, n);
      default: return JS_NULL;
    }
  }
  if (IS(createProgram)) {
    CHECK_COUNT();
    return track_name(ctx, budget, KindProgram, glCreateProgram());
  }
  if (IS(createShader)) {
    CHECK_COUNT();
    return track_name(ctx, budget, KindShader, glCreateShader(a));
  }
  DO(deleteProgram, glDeleteProgram(a); untrack_name(budget, KindProgram, a))
  DO(deleteShader, glDeleteShader(a); untrack_name(budget, KindShader, a))
  DO(attachShader, glAttachShader(a, b))
  DO(compileShader, glCompileShader(a))
  DO(linkProgram, glLinkProgram(a))
  DO(useProgram, glUseProgram(a))
  if (IS(shaderSource)) {
    GLAllocation *item = allocation(budget, KindShader, a);
    if (!item) goto invalid;
    size_t size = strlen(str);
    if (size > GL_SOURCE_LIMIT) return budget_error(ctx, "shader source");
    GLAllocation next = *item;
    next.level[0] = size;
    CHECK_STORAGE();
    glShaderSource(a, 1, &str, NULL);
    return commit_storage(ctx, budget, item, &next);
  }
  INT(getUniformLocation, glGetUniformLocation(a, str))
  INT(getAttribLocation, glGetAttribLocation(a, str))
  if (IS(getShaderParameter) || IS(getProgramParameter)) {
    if (IS(getShaderParameter)) glGetShaderiv(a, b, &n);
    else if (b == GL_LINK_STATUS || b == GL_ACTIVE_UNIFORMS || b == GL_ACTIVE_ATTRIBUTES)
      glGetProgramiv(a, b, &n);
    else return JS_NULL;
    return JS_NewInt32(ctx, n);
  }
  if (IS(getShaderInfoLog) || IS(getProgramInfoLog)) {
    char log[4096] = {0};
    if (IS(getShaderInfoLog)) glGetShaderInfoLog(a, sizeof log, &n, log);
    else glGetProgramInfoLog(a, sizeof log, &n, log);
    return JS_NewString(ctx, log);
  }
  if (IS(getActiveUniform)) {
    char name[512];
    GLenum type = 0;
    GLint size = 0;
    glGetActiveUniform(a, b, sizeof name, &n, &size, &type, name);
    if (!n) return JS_NULL;
    JSValue info = JS_NewObject(ctx);
    JS_SetPropertyStr(ctx, info, "name", JS_NewStringLen(ctx, name, n));
    JS_SetPropertyStr(ctx, info, "size", JS_NewInt32(ctx, size));
    JS_SetPropertyStr(ctx, info, "type", JS_NewInt32(ctx, type));
    return info;
  }
#define RESOURCE(name) \
  if (IS(create##name)) { \
    CHECK_COUNT(); \
    glGen##name##s(1, &handle); \
    return track_name(ctx, budget, Kind##name, handle); \
  } \
  DO(delete##name, glDelete##name##s(1, &handle); untrack_name(budget, Kind##name, handle)) \
  if (IS(bind##name)) { \
    if (b && !allocation(budget, Kind##name, b)) goto invalid; \
    glBind##name(a, b); \
    return JS_UNDEFINED; \
  }
  if (IS(bindTexture) && a != GL_TEXTURE_2D) goto invalid;
  if (IS(bindBuffer) && a != GL_ARRAY_BUFFER && a != GL_ELEMENT_ARRAY_BUFFER) goto invalid;
  RESOURCE(Buffer)
  RESOURCE(Texture)
  RESOURCE(Renderbuffer)
  RESOURCE(Framebuffer)
#undef RESOURCE
  DO(activeTexture, glActiveTexture(a))
  DO(texParameteri, glTexParameteri(a, b, c))
  if (IS(generateMipmap)) {
    GLAllocation *item = bound_allocation(budget, KindTexture, GL_TEXTURE_BINDING_2D);
    if (a != GL_TEXTURE_2D || !item || !item->width) goto invalid;
    GLAllocation next = *item;
    unsigned w = next.width, h = next.height;
    for (int level = 1; w > 1 || h > 1; ++level) {
      if (w > 1) w >>= 1;
      if (h > 1) h >>= 1;
      next.level[level] = w * h * 4;
    }
    CHECK_STORAGE();
    glGenerateMipmap(a);
    return commit_storage(ctx, budget, item, &next);
  }
  DO(copyTexSubImage2D, glCopyTexSubImage2D(a, b, c, d, e, f, v[6], v[7]))
  DO(framebufferRenderbuffer, glFramebufferRenderbuffer(a, b, c, d))
  DO(framebufferTexture2D, glFramebufferTexture2D(a, b, c, d, e))
  INT(checkFramebufferStatus, glCheckFramebufferStatus(a))
  if (IS(getFramebufferAttachmentParameter)) {
    glGetFramebufferAttachmentParameteriv(a, b, c, &n);
    return JS_NewInt32(ctx, n);
  }
  if (IS(renderbufferStorage)) {
    if (a != GL_RENDERBUFFER || !gl_area(c, d) ||
        (b != GL_DEPTH_STENCIL && b != GL_DEPTH24_STENCIL8 && b != GL_RGBA8)) goto invalid;
    GLAllocation *item = bound_allocation(budget, KindRenderbuffer, GL_RENDERBUFFER_BINDING);
    if (!item) goto invalid;
    GLAllocation next = *item;
    next.level[0] = 4u * c * d;
    CHECK_STORAGE();
    glRenderbufferStorage(a, b == GL_DEPTH_STENCIL ? GL_DEPTH24_STENCIL8 : b, c, d);
    return commit_storage(ctx, budget, item, &next);
  }
  if (IS(pixelStorei)) {
    if (a != GL_UNPACK_ALIGNMENT || (b != 1 && b != 4)) goto invalid;
    glPixelStorei(a, b);
    return JS_UNDEFINED;
  }
  if (IS(texImage2D)) {
    if (!gl_area(b, c) || a < 0 || a >= GL_LEVELS || b > (4096 >> a) || c > (4096 >> a)) goto invalid;
    const size_t bytes = 4u * b * c;
    GLAllocation *item = bound_allocation(budget, KindTexture, GL_TEXTURE_BINDING_2D);
    if (!item) goto invalid;
    GLAllocation next = *item;
    next.level[a] = bytes;
    if (a == 0) {
      next.width = b;
      next.height = c;
    }
    CHECK_STORAGE();
    uint8_t *temp = NULL;
    if (buf && len < bytes) goto invalid;
    if (d || (buf && e)) {
      temp = malloc(bytes);
      if (!temp) return JS_ThrowOutOfMemory(ctx);
      if (d) {
        if (!ph_webgl_source(store, d, b, c, f, temp)) {
          free(temp);
          goto invalid;
        }
      } else memcpy(temp, buf, bytes);
      if (e) flip_rows(temp, b, c);
      buf = temp;
    }
    glTexImage2D(GL_TEXTURE_2D, a, GL_RGBA, b, c, 0, GL_RGBA, GL_UNSIGNED_BYTE, buf);
    free(temp);
    return commit_storage(ctx, budget, item, &next);
  }
  if (IS(readPixels)) {
    if (!buf || !gl_area(c, d) || len < 4u * c * d) goto invalid;
    glReadPixels(a, b, c, d, GL_RGBA, GL_UNSIGNED_BYTE, buf);
    return JS_UNDEFINED;
  }
  if (IS(bufferData) || IS(bufferSubData)) {
    if (a != GL_ARRAY_BUFFER && a != GL_ELEMENT_ARRAY_BUFFER) goto invalid;
    if (IS(bufferData)) {
      if (!buf && c < 0) goto invalid;
      size_t size = buf ? len : (size_t)c;
      if (size > GL_BUFFER_LIMIT) return budget_error(ctx, "buffer");
      GLAllocation *item = bound_allocation(budget, KindBuffer,
          a == GL_ARRAY_BUFFER ? GL_ARRAY_BUFFER_BINDING : GL_ELEMENT_ARRAY_BUFFER_BINDING);
      if (!item) goto invalid;
      GLAllocation next = *item;
      next.level[0] = size;
      CHECK_STORAGE();
      glBufferData(a, size, buf, b);
      return commit_storage(ctx, budget, item, &next);
    } else {
      if (!buf || b < 0) goto invalid;
      glBufferSubData(a, b, len, buf);
    }
    return JS_UNDEFINED;
  }
  DO(enableVertexAttribArray, glEnableVertexAttribArray(a))
  DO(disableVertexAttribArray, glDisableVertexAttribArray(a))
  if (IS(vertexAttribPointer)) {
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &n);
    if (!n || f < 0) goto invalid;
    glVertexAttribPointer(a, b, c, !!d, e, (const void *)(uintptr_t)f);
    return JS_UNDEFINED;
  }
  DO(drawArrays, glDrawArrays(a, b, c))
  DO(clear, glClear(a))
  DO(clearColor, glClearColor(v[0], v[1], v[2], v[3]))
  DO(enable, glEnable(a))
  DO(disable, glDisable(a))
  DO(blendEquation, glBlendEquation(a))
  DO(blendFunc, glBlendFunc(a, b))
  DO(blendFuncSeparate, glBlendFuncSeparate(a, b, c, d))
  DO(scissor, glScissor(a, b, c, d))
  DO(viewport, glViewport(a, b, c, d))
  DO(stencilFunc, glStencilFunc(a, b, c))
  DO(stencilOp, glStencilOp(a, b, c))
  DO(stencilMask, glStencilMask(a))
  DO(clearStencil, glClearStencil(a))
  DO(colorMask, glColorMask(a, b, c, d))
  DO(uniform1i, glUniform1i(a, b))
  DO(uniform2i, glUniform2i(a, b, c))
  DO(uniform3i, glUniform3i(a, b, c, d))
  DO(uniform4i, glUniform4i(a, b, c, d, e))
  DO(uniform1f, glUniform1f(a, v[1]))
  DO(uniform2f, glUniform2f(a, v[1], v[2]))
  DO(uniform3f, glUniform3f(a, v[1], v[2], v[3]))
  DO(uniform4f, glUniform4f(a, v[1], v[2], v[3], v[4]))
  if (!buf || len % 4) goto invalid;
#define VECTOR(k, t, type) DO(uniform##k##t##v, glUniform##k##t##v(a, len / (4 * k), (const type *)buf))
#define VECTORS(k) VECTOR(k,f,GLfloat) VECTOR(k,i,GLint)
  VECTORS(1)
  VECTORS(2)
  VECTORS(3)
  VECTORS(4)
  DO(uniformMatrix2fv, glUniformMatrix2fv(a, len / 16, GL_FALSE, (const GLfloat *)buf))
  DO(uniformMatrix3fv, glUniformMatrix3fv(a, len / 36, GL_FALSE, (const GLfloat *)buf))
  DO(uniformMatrix4fv, glUniformMatrix4fv(a, len / 64, GL_FALSE, (const GLfloat *)buf))
#undef CHECK_STORAGE
#undef CHECK_COUNT
#undef VECTOR
#undef VECTORS
#undef INT
#undef DO
#undef IS
invalid:
  return JS_ThrowTypeError(ctx, "Invalid WebGL arguments for %s", op);
}
