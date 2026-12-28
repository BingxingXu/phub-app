#pragma once

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <android/native_window.h>

#include "phub_phaser.h"

extern "C" bool ph_webgl_target(PhGame *, void **, void **, void **, void **);

// Confined to the same worker as QuickJS. A Surface may be replaced without
// replacing the game. Skia must give up all GL objects before unbinding EGL.
class EglTarget {
 public:
  EglTarget() = default;
  EglTarget(const EglTarget &) = delete;
  EglTarget &operator=(const EglTarget &) = delete;
  ~EglTarget() { reset(); }

  bool attach(PhGame *game, ANativeWindow *window, int width, int height) {
    EGLConfig borrowed = nullptr;
    if (ph_webgl_target(game, &display_, &borrowed, &context_, &parking_)) {
      surface_ = eglCreateWindowSurface(display_, borrowed, window, nullptr);
      if (!surface_ || !eglMakeCurrent(display_, surface_, surface_, context_) || !ph_gl_attach(game)) {
        reset();
        return false;
      }
      game_ = game;
      __android_log_print(ANDROID_LOG_INFO, "PhaserRender", "Phaser WebGL %dx%d %s",
                          width, height, glGetString(GL_RENDERER));
      return true;
    }
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !eglInitialize(display, nullptr, nullptr))
      return unavailable("display");
    display_ = display;
    constexpr EGLint attrs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_STENCIL_SIZE, 8, EGL_DEPTH_SIZE, 0, EGL_SAMPLE_BUFFERS, 0, EGL_NONE};
    EGLint count;
    EGLConfig config;
    if (!eglChooseConfig(display_, attrs, &config, 1, &count) || count != 1)
      return unavailable("config");
    EGLint samples, stencil;
    if (!eglGetConfigAttrib(display_, config, EGL_SAMPLES, &samples) || samples != 0 ||
        !eglGetConfigAttrib(display_, config, EGL_STENCIL_SIZE, &stencil) || stencil != 8)
      return unavailable("framebuffer");
    constexpr EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, version);
    if (context_ == EGL_NO_CONTEXT) return unavailable("context");
    surface_ = eglCreateWindowSurface(display_, config, window, nullptr);
    if (surface_ == EGL_NO_SURFACE) return unavailable("window");
    if (!eglMakeCurrent(display_, surface_, surface_, context_)) return unavailable("bind");
    EGLint w, h;
    if (!eglQuerySurface(display_, surface_, EGL_WIDTH, &w) ||
        !eglQuerySurface(display_, surface_, EGL_HEIGHT, &h) || w != width || h != height)
      return unavailable("size");
    if (!ph_gl_attach(game)) return unavailable("Skia");
    game_ = game;
    __android_log_print(ANDROID_LOG_INFO, "PhaserRender", "GLES3 FBO 0 %dx%d %s",
                        w, h, glGetString(GL_RENDERER));
    return true;
  }

  static bool requiresWebGL(PhGame *game) {
    void *display, *config, *context, *buffer;
    return ph_webgl_target(game, &display, &config, &context, &buffer);
  }

  bool active() const { return game_ != nullptr; }
  bool swap() { return eglSwapBuffers(display_, surface_) == EGL_TRUE; }

  void reset() {
    if (display_ == EGL_NO_DISPLAY) return;
    if (game_) ph_gl_detach(game_);
    game_ = nullptr;
    if (parking_ != EGL_NO_SURFACE) {
      eglMakeCurrent(display_, parking_, parking_, context_);
      if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
      display_ = EGL_NO_DISPLAY;
      context_ = EGL_NO_CONTEXT;
      surface_ = parking_ = EGL_NO_SURFACE;
      return;
    }
    if (context_ != EGL_NO_CONTEXT && eglGetCurrentContext() == context_)
      eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
    eglTerminate(display_);
    surface_ = EGL_NO_SURFACE;
    context_ = EGL_NO_CONTEXT;
    display_ = EGL_NO_DISPLAY;
  }

 private:
  bool unavailable(const char *stage) {
    __android_log_print(ANDROID_LOG_WARN, "PhaserRender", "CPU fallback at %s (EGL %x)",
                        stage, eglGetError());
    reset();
    return false;
  }
  EGLDisplay display_ = EGL_NO_DISPLAY;
  EGLContext context_ = EGL_NO_CONTEXT;
  EGLSurface surface_ = EGL_NO_SURFACE;
  EGLSurface parking_ = EGL_NO_SURFACE;
  PhGame *game_ = nullptr;
};
