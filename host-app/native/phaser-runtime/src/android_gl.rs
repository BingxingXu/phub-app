// The rendering worker owns all references and keeps the EGL context current
// until detach returns. Never share a Ganesh context across game sessions.
use super::Store;
use skia_safe::{gpu, ColorType, Surface};

pub(super) struct Window {
    // Before binding, this is the window surface. Once bound, it holds the
    // previous raster backing so we can detach without resetting Canvas state.
    other: Surface,
    gpu: gpu::DirectContext,
    canvas: Option<i32>,
    cleared: bool,
}

impl Window {
    fn new(width: i32, height: i32) -> Option<Self> {
        let interface = gpu::gl::Interface::new_native()?;
        let mut gpu = gpu::direct_contexts::make_gl(interface, None)?;
        let mut fb = gpu::gl::FramebufferInfo::from_fboid(0);
        fb.format = 0x8058; // GL_RGBA8, EGL config chosen by JNI.
        let target = gpu::backend_render_targets::make_gl((width, height), Some(0), 8, fb);
        let other = gpu::surfaces::wrap_backend_render_target(
            &mut gpu,
            &target,
            gpu::SurfaceOrigin::BottomLeft,
            ColorType::RGBA8888,
            None,
            None,
        )?;
        Some(Self {
            other,
            gpu,
            canvas: None,
            cleared: false,
        })
    }

    pub(super) fn clear(&mut self, id: i32) {
        if self.canvas == Some(id) {
            self.cleared = true;
        }
    }

    pub(super) fn unbind(&mut self, canvas: &mut canvas_2d::context::Context, id: i32) {
        if self.canvas == Some(id) {
            canvas.phub_swap_target(&mut self.other, None);
            self.canvas = None;
            self.cleared = false;
        }
    }
}

#[no_mangle]
pub extern "C" fn ph_store_gl_attach(store: &mut Store, width: i32, height: i32) -> bool {
    if store.window.is_some() {
        return false;
    }
    store.window = Window::new(width, height);
    store.window.is_some()
}

#[no_mangle]
pub extern "C" fn ph_store_gl_detach(store: &mut Store) {
    if let Some(mut window) = store.window.take() {
        if let Some(id) = window.canvas {
            if let Some(canvas) = store.canvases.get_mut(&id) {
                window.unbind(canvas, id);
            }
        }
    }
}

// 0 pending, 1 ready for eglSwapBuffers, -1 invalid surface.
#[no_mangle]
pub extern "C" fn ph_store_gl_present(store: &mut Store, id: i32, width: i32, height: i32) -> i32 {
    let (Some(win), Some(ctx)) = (store.window.as_mut(), store.canvases.get_mut(&id)) else {
        return -1;
    };
    if ctx.dimensions() != (width as f32, height as f32) {
        return -1;
    }
    if win.canvas.is_none() {
        // POST_RENDER identifies the actual screen (never guess from the size
        // of feature-probe or text canvases). Start with its next full redraw.
        ctx.phub_swap_target(&mut win.other, Some(win.gpu.clone()));
        win.canvas = Some(id);
        return 0;
    }
    if win.canvas != Some(id) || win.gpu.abandoned() {
        return -1;
    }
    // advance() may return the same canvas when Phaser did not render. The
    // next EGL buffer has undefined contents, so do not swap it in that case.
    if !std::mem::take(&mut win.cleared) {
        return 0;
    }
    ctx.flush_surface();
    1
}
