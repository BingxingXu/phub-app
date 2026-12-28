// NativeScript Canvas surfaces, owned by a single QuickJS worker.
#[cfg(target_os = "android")]
mod android_gl;
use canvas_2d::context::{
    compositing::composite_operation_type::CompositeOperationType,
    fill_and_stroke_styles::{
        paint::PaintStyle,
        pattern::{Pattern, Repetition},
    },
    pixel_manipulation::ImageData,
    text_styles::text_direction::TextDirection,
    Context,
};
use canvas_core::context_attributes::ColorSpace;
use skia_safe::{ColorType, Data, Image};
use std::{
    collections::HashMap,
    ffi::{c_char, CStr},
    slice,
    sync::atomic::{AtomicUsize, Ordering},
};
// Not exposed through the public ABI. The offline lifecycle test checks this
// count after each failure and shutdown. A Store owns every graphics handle.
static LIVE_STORES: AtomicUsize = AtomicUsize::new(0);
#[no_mangle]
pub extern "C" fn ph_live_stores() -> usize {
    LIVE_STORES.load(Ordering::Relaxed)
}

#[derive(Default)]
pub struct Store {
    canvases: HashMap<i32, Context>,
    #[cfg(target_os = "android")]
    window: Option<android_gl::Window>,
    pictures: HashMap<i32, Image>,
    paints: HashMap<i32, PaintStyle>,
    repetitions: HashMap<i32, Repetition>,
    image_budget: u64,
    canvas_budget: u64,
}

impl Store {
    fn source(&mut self, id: i32) -> Option<Image> {
        self.pictures
            .get(&id)
            .cloned()
            .or_else(|| self.canvases.get_mut(&id)?.get_image())
    }

    fn release_image(&mut self, id: i32) {
        if let Some(PaintStyle::Pattern(pattern)) = self.paints.remove(&id) {
            self.repetitions.remove(&id);
            self.image_budget += (pattern.image().width() * pattern.image().height() * 4) as u64;
        }
        if let Some(image) = self.pictures.remove(&id) {
            self.image_budget += (image.width() * image.height() * 4) as u64;
        }
    }
    fn release_canvas(&mut self, id: i32) {
        #[cfg(target_os = "android")]
        if let (Some(window), Some(canvas)) = (&mut self.window, self.canvases.get_mut(&id)) {
            window.unbind(canvas, id);
        }
        if let Some(canvas) = self.canvases.remove(&id) {
            let (w, h) = canvas.dimensions();
            self.canvas_budget += (w * h * 4.) as u64;
        }
    }
}

#[no_mangle]
pub extern "C" fn ph_store_new(image_budget: u64, canvas_budget: u64) -> *mut Store {
    LIVE_STORES.fetch_add(1, Ordering::Relaxed);
    Box::into_raw(Box::new(Store {
        image_budget,
        canvas_budget,
        ..Store::default()
    }))
}
#[no_mangle]
pub unsafe extern "C" fn ph_store_drop(s: *mut Store) {
    drop(Box::from_raw(s));
    LIVE_STORES.fetch_sub(1, Ordering::Relaxed);
}

#[no_mangle]
pub unsafe extern "C" fn ph_load_image(
    s: &mut Store,
    key: i32,
    data: *const u8,
    len: usize,
) -> i32 {
    let raw = slice::from_raw_parts(data, len);
    let decoded;
    let inline = [
        "data:image/png;base64,",
        "data:image/jpeg;base64,",
        "data:image/webp;base64,",
    ]
    .iter()
    .find_map(|prefix| raw.strip_prefix(prefix.as_bytes()));
    let raw = if let Some(encoded) = inline {
        use base64::Engine;
        let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(encoded) else {
            return 0;
        };
        decoded = bytes;
        &decoded[..]
    } else {
        raw
    };
    if !(raw.starts_with(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
        || raw.starts_with(b"\xff\xd8\xff")
        || (raw.starts_with(b"RIFF") && raw.get(8..12) == Some(b"WEBP")))
    {
        return 0;
    }
    s.release_image(key);
    let image = if raw.starts_with(b"RIFF") {
        // The pinned Skia archives do not include a WebP codec. Validate
        // dimensions before allocating either RGB or decoded RGBA storage.
        let Ok(mut codec) = image_webp::WebPDecoder::new(std::io::Cursor::new(raw)) else {
            return 0;
        };
        let (w, h) = codec.dimensions();
        if !(1..=4096).contains(&w)
            || !(1..=4096).contains(&h)
            || (w * h * 4) as u64 > s.image_budget
        {
            return -1;
        }
        codec.set_memory_limit(s.image_budget as usize);
        let Some(size) = codec.output_buffer_size() else {
            return 0;
        };
        let mut pixels = vec![0; size];
        if codec.read_image(&mut pixels).is_err() {
            return 0;
        }
        if !codec.has_alpha() {
            pixels.resize((w * h * 4) as usize, 255);
            for p in (0..(w * h) as usize).rev() {
                pixels.copy_within(p * 3..p * 3 + 3, p * 4);
                pixels[p * 4 + 3] = 255;
            }
        }
        let info = skia_safe::ImageInfo::new(
            (w as i32, h as i32),
            ColorType::RGBA8888,
            skia_safe::AlphaType::Unpremul,
            None,
        );
        skia_safe::images::raster_from_data(&info, Data::new_copy(&pixels), w as usize * 4)
    } else {
        // Skia defers PNG and JPEG decoding until draw time.
        Image::from_encoded(Data::new_copy(raw))
    };
    let Some(image) = image else {
        return 0;
    };
    let (w, h) = (image.width(), image.height());
    if !(1..=4096).contains(&w) || !(1..=4096).contains(&h) || (w * h * 4) as u64 > s.image_budget {
        return -1;
    }
    s.image_budget -= (w * h * 4) as u64;
    let dimensions = image.width() * 65536 + image.height();
    s.pictures.insert(key, image);
    dimensions
}

#[no_mangle]
pub unsafe extern "C" fn ph_pixels(
    s: &mut Store,
    id: i32,
    write: bool,
    x: i32,
    y: i32,
    w: i32,
    h: i32,
    data: *mut u8,
) {
    let Some(ctx) = s.canvases.get_mut(&id) else {
        return;
    };
    let buf = slice::from_raw_parts_mut(data, (w * h * 4) as usize);
    if write {
        let src = ImageData::new_with_data(w, h, buf);
        ctx.put_image_data(&src, x as f32, y as f32, 0., 0., w as f32, h as f32);
    } else {
        ctx.get_pixels(buf, (x, y), (w, h));
    }
}
#[no_mangle]
pub unsafe extern "C" fn ph_present(
    s: &mut Store,
    id: i32,
    out: *mut u8,
    bgra: bool,
    width: i32,
    height: i32,
    stride: usize,
) -> bool {
    let Some(ctx) = s.canvases.get_mut(&id) else {
        return false;
    };
    if ctx.dimensions() != (width as f32, height as f32) {
        return false;
    }
    let Some(img) = ctx.get_image() else {
        return false;
    };
    let info = skia_safe::ImageInfo::new(
        (width, height),
        if bgra {
            ColorType::BGRA8888
        } else {
            ColorType::RGBA8888
        },
        skia_safe::AlphaType::Premul,
        None,
    );
    img.read_pixels(
        &info,
        slice::from_raw_parts_mut(out, stride * height as usize),
        stride,
        (0, 0),
        skia_safe::image::CachingHint::Allow,
    )
}
// The JS texture overload passes a verified image or an offscreen Canvas.
#[no_mangle]
pub unsafe extern "C" fn ph_webgl_source(
    s: &mut Store,
    id: i32,
    width: i32,
    height: i32,
    premultiply: bool,
    data: *mut u8,
) -> bool {
    let Some(img) = s.source(id) else {
        return false;
    };
    if width != img.width() || height != img.height() {
        return false;
    }
    let alpha = if premultiply {
        skia_safe::AlphaType::Premul
    } else {
        skia_safe::AlphaType::Unpremul
    };
    let info = skia_safe::ImageInfo::new((width, height), ColorType::RGBA8888, alpha, None);
    img.read_pixels(
        &info,
        slice::from_raw_parts_mut(data, (width * height * 4) as usize),
        width as usize * 4,
        (0, 0),
        skia_safe::image::CachingHint::Allow,
    )
}

#[no_mangle]
pub unsafe extern "C" fn ph_metrics(
    s: &mut Store,
    id: i32,
    text: *const c_char,
    out: *mut [f32; 12],
) {
    if let Some(c) = s.canvases.get_mut(&id) {
        let m = c.measure_text(CStr::from_ptr(text).to_str().unwrap_or(""));
        *out = [
            m.width(),
            m.actual_bounding_box_left(),
            m.actual_bounding_box_right(),
            m.actual_bounding_box_ascent(),
            m.actual_bounding_box_descent(),
            m.font_bounding_box_ascent(),
            m.font_bounding_box_descent(),
            m.em_height_ascent(),
            m.em_height_descent(),
            m.hanging_baseline(),
            m.alphabetic_baseline(),
            m.ideographic_baseline(),
        ];
    }
}

#[no_mangle]
pub unsafe extern "C" fn ph_draw(
    s: &mut Store,
    id: i32,
    op: *const c_char,
    txt: *const c_char,
    a: *const f32,
) -> f64 {
    let op = CStr::from_ptr(op).to_bytes();
    let text = CStr::from_ptr(txt).to_str().unwrap_or("");
    let &[x, y, w, h, e, f, g, i, j] = &*(a as *const [f32; 9]);
    if op == b"release" {
        s.release_image(id);
        s.release_canvas(id);
        return 0.;
    }
    if op == b"resize" {
        s.release_canvas(id);
        if x > 4096. || y > 4096. || x < 0. || y < 0. || x.fract() != 0. || y.fract() != 0. {
            return -1.;
        }
        let bytes = (x * y * 4.) as u64;
        if bytes > s.canvas_budget {
            return -1.;
        }
        s.canvas_budget -= bytes;
        if x >= 1. && y >= 1. && x <= 4096. && y <= 4096. {
            s.canvases.insert(
                id,
                Context::new(x, y, 1., true, 0, 96., TextDirection::LTR, ColorSpace::Srgb),
            );
        }
        return 0.;
    }
    if op == b"pattern" {
        let Some(image) = s.source(x as i32) else {
            return 0.;
        };
        let Ok(mode) = Repetition::try_from(text) else {
            return 0.;
        };
        // A pattern retains the snapshot even if its originating canvas is resized.
        let bytes = (image.width() * image.height() * 4) as u64;
        if bytes > s.image_budget || s.paints.contains_key(&id) {
            return -1.;
        }
        s.image_budget -= bytes;
        s.repetitions.insert(id, mode);
        s.paints
            .insert(id, PaintStyle::Pattern(Pattern::new(image, mode)));
        return 1.;
    }
    if op == b"patternTransform" {
        let Some(PaintStyle::Pattern(pattern)) = s.paints.get_mut(&id) else {
            return -1.;
        };
        // NativeScript concatenates transforms. CanvasPattern.setTransform replaces them.
        let matrix = skia_safe::Matrix::new_all(x, w, e, y, h, f, 0., 0., 1.);
        let Some(&mode) = s.repetitions.get(&id) else {
            return -1.;
        };
        *pattern = Pattern::new(pattern.image().clone(), mode);
        pattern.set_pattern_transform(&matrix.into());
        return 0.;
    }
    if op == b"colorStop" {
        let Some(PaintStyle::Gradient(gradient)) = s.paints.get_mut(&id) else {
            return -1.;
        };
        let Some(PaintStyle::Color(color)) = PaintStyle::new_color_str(text) else {
            return -1.;
        };
        gradient.add_color_stop(x, color);
        return 0.;
    }
    let image = if op == b"drawImage" {
        s.source(x as i32)
    } else {
        None
    };
    let Some(c) = s.canvases.get_mut(&id) else {
        return 0.;
    };
    match op {
        b"save" => c.save(),
        b"restore" => c.restore(),
        b"translate" => c.translate(x, y),
        b"scale" => c.scale(x, y),
        b"rotate" => c.rotate(x),
        b"transform" => c.transform(x, y, w, h, e, f),
        b"setTransform" => c.set_transform(x, y, w, h, e, f),
        b"beginPath" => c.begin_path(),
        b"closePath" => c.close_path(),
        b"moveTo" => c.move_to(x, y),
        b"lineTo" => c.line_to(x, y),
        b"arc" => c.arc(x, y, w, h, e, f != 0.),
        b"ellipse" => c.ellipse(x, y, w, h, e, f, g, i != 0.),
        b"arcTo" => c.arc_to(x, y, w, h, e),
        b"bezierCurveTo" => c.bezier_curve_to(x, y, w, h, e, f),
        b"quadraticCurveTo" => c.quadratic_curve_to(x, y, w, h),
        b"rect" => c.rect(x, y, w, h),
        b"fill" => c.fill(None),
        b"stroke" => c.stroke(None),
        b"clip" => c.clip(None, None),
        b"clearRect" => {
            #[cfg(target_os = "android")]
            if let Some(window) = &mut s.window {
                if x == 0. && y == 0. && (w, h) == c.dimensions() {
                    window.clear(id);
                }
            }
            c.clear_rect(x, y, w, h)
        }
        b"fillRect" => c.fill_rect_xywh(x, y, w, h),
        b"strokeRect" => c.stroke_rect_xywh(x, y, w, h),
        b"linear" | b"radial" | b"conic" => {
            let gradient = match op {
                b"linear" => c.create_linear_gradient(y, w, h, e),
                b"radial" => c.create_radial_gradient(y, w, h, e, f, g),
                _ => c.create_conic_gradient(y, w, h),
            };
            s.paints.insert(x as i32, PaintStyle::Gradient(gradient));
        }
        b"fillStyle" | b"strokeStyle" => {
            let style = if x > 0. {
                s.paints.get(&(x as i32)).cloned()
            } else {
                PaintStyle::new_color_str(text)
            };
            let Some(style) = style else { return -1. };
            if op == b"fillStyle" {
                c.set_fill_style(style);
            } else {
                c.set_stroke_style(style);
            }
        }
        b"lineDash" => {
            let dash = text
                .split(',')
                .filter_map(|s| s.parse().ok())
                .collect::<Vec<f32>>();
            c.set_line_dash(&dash);
        }
        b"lineDashOffset" => c.set_line_dash_offset(x),
        b"miterLimit" => c.set_miter_limit(x),
        b"shadowColor" => c.set_shadow_color_str(text),
        b"shadowBlur" => c.set_shadow_blur(x),
        b"shadowOffsetX" => c.set_shadow_offset_x(x),
        b"shadowOffsetY" => c.set_shadow_offset_y(x),
        b"imageSmoothingEnabled" => c.set_image_smoothing_enabled(x != 0.),
        b"letterSpacing" => c.set_letter_spacing(text),
        b"wordSpacing" => c.set_word_spacing(text),
        b"direction" => {
            if let Ok(v) = text.try_into() {
                c.set_direction(v)
            } else {
                return -1.;
            }
        }
        b"lineJoin" => {
            if let Ok(v) = text.try_into() {
                c.set_line_join(v)
            } else {
                return -1.;
            }
        }
        b"lineCap" => {
            if let Ok(v) = text.try_into() {
                c.set_line_cap(v)
            } else {
                return -1.;
            }
        }
        b"textBaseline" => {
            if let Ok(v) = text.try_into() {
                c.set_text_baseline(v)
            } else {
                return -1.;
            }
        }
        b"textAlign" => {
            if let Ok(v) = text.try_into() {
                c.set_text_align(v)
            } else {
                return -1.;
            }
        }
        b"imageSmoothingQuality" => {
            if let Ok(v) = text.try_into() {
                c.set_image_smoothing_quality(v)
            } else {
                return -1.;
            }
        }
        b"globalAlpha" => c.set_global_alpha(x),
        b"globalCompositeOperation" => {
            if let Some(mode) = CompositeOperationType::from_str(text) {
                c.set_global_composite_operation(mode)
            }
        }
        b"lineWidth" => c.set_line_width(x),
        b"font" => {
            c.set_font(text);
        }
        b"fillText" => c.fill_text(text, x, y, (w > 0.).then_some(w)),
        b"strokeText" => c.stroke_text(text, x, y, (w > 0.).then_some(w)),
        b"drawImage" => {
            if let Some(img) = image {
                c.draw_image_src_xywh_dst_xywh(&img, y, w, h, e, f, g, i, j)
            }
        }
        _ => return -1.,
    }
    0.
}
