// Included inside canvas_2d::context via the pinned prepare.py patch. The
// NativeScript public GL constructor owns EGL and a second offscreen buffer.
// Here JNI owns EGL, and the trusted game clears the entire target each frame.
impl Context {
    pub fn phub_swap_target(
        &mut self,
        other: &mut Surface,
        gpu: Option<skia_safe::gpu::DirectContext>,
    ) {
        let matrix = self.surface.canvas().local_to_device();
        std::mem::swap(&mut self.surface, other);
        self.snapshot = None;
        self.surface_state = SurfaceState::None;
        self.surface_data.engine = if gpu.is_some() {
            SurfaceEngine::GL
        } else {
            SurfaceEngine::CPU
        };
        self.direct_context = gpu;
        let canvas = self.surface.canvas();
        canvas.restore_to_count(1);
        recording::apply_state(canvas, &self.state_stack, &self.state, &matrix);
    }
}
