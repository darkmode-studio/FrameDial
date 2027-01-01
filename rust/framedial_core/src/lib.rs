use jni::objects::{JClass, JDoubleArray, JIntArray, JLongArray};
use jni::sys::{jboolean, jdouble, jfloat, jfloatArray, jint, jintArray, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use rayon::prelude::*;

const ENGINE_INFO: &str =
    "Rust core v0.2.1 (aarch64 · LTO · rayon · ProEnhance · AutoMetrics · Denoise · dHash · PeakRank)";

#[inline]
fn luma_argb(px: i32) -> i32 {
    let r = (px >> 16) & 0xFF;
    let g = (px >> 8) & 0xFF;
    let b = px & 0xFF;
    (77 * r + 150 * g + 29 * b) >> 8
}

#[inline]
fn clamp_u8(v: i32) -> i32 {
    if v < 0 {
        0
    } else if v > 255 {
        255
    } else {
        v
    }
}

/// Zero-copy lifetime-bounded view over an incoming ARGB_8888 pixel buffer.
/// Proves at compile time that pixel reads never outlive the borrowed slice.
#[derive(Clone, Copy)]
pub struct FrameView<'a> {
    pub pixels: &'a [i32],
    pub width: usize,
    pub height: usize,
}

impl<'a> FrameView<'a> {
    #[inline]
    pub fn new(pixels: &'a [i32], width: usize, height: usize) -> Option<Self> {
        let expected = width.checked_mul(height)?;
        if width == 0 || height == 0 || pixels.len() < expected {
            return None;
        }
        Some(Self {
            pixels: &pixels[..expected],
            width,
            height,
        })
    }

    #[inline]
    pub fn row(&self, y: usize) -> &'a [i32] {
        let start = y * self.width;
        &self.pixels[start..start + self.width]
    }
}

/// Compile-time identity LUT generated via `const fn` with zero startup overhead.
pub const IDENTITY_LUT_F32: [f32; 256] = {
    let mut lut = [0.0_f32; 256];
    let mut i = 0;
    while i < 256 {
        lut[i] = i as f32;
        i += 1;
    }
    lut
};

/// 256-entry precomputed brightness + contrast table (eliminates per-pixel float math).
pub struct ToneLut {
    pub table: [f32; 256],
}

impl ToneLut {
    #[inline]
    pub fn from_tone(brightness: f32, contrast: f32) -> Self {
        let translate = (-0.5_f32 * contrast + 0.5_f32 + brightness) * 255.0_f32;
        let mut table = [0.0_f32; 256];
        let mut i = 0;
        while i < 256 {
            table[i] = contrast * IDENTITY_LUT_F32[i] + translate;
            i += 1;
        }
        Self { table }
    }
}


pub fn tenengrad_score(
    pixels: &[i32],
    width: usize,
    height: usize,
    box_left: i32,
    box_top: i32,
    box_right: i32,
    box_bottom: i32,
) -> f64 {
    if width < 8 || height < 8 || width > i32::MAX as usize || height > i32::MAX as usize || FrameView::new(pixels, width, height).is_none() {
        return 0.0;
    }

    let max_l = (width as i32) - 5;
    let max_t = (height as i32) - 5;
    let left = box_left.clamp(2, max_l) as usize;
    let top = box_top.clamp(2, max_t) as usize;
    let right = box_right.clamp((left as i32) + 2, (width as i32) - 2) as usize;
    let bottom = box_bottom.clamp((top as i32) + 2, (height as i32) - 2) as usize;

    let min_dim = (right - left).min(bottom - top);
    let step = (min_dim / 90).max(1);

    if bottom <= top + step || right <= left + step {
        return 0.0;
    }

    let row_start = top + step;
    let row_end = bottom - step;
    let row_count = row_end.saturating_sub(row_start).div_ceil(step);
    let xs_start = left + step;
    let xs_end = right - step;

    let row_eval = |index: usize| -> (f64, u64) {
        let y = row_start + index * step;
        let row_u = (y - step) * width;
        let row_m = y * width;
        let row_d = (y + step) * width;
        let mut sum_sq = 0.0_f64;
        let mut count = 0_u64;
        let mut x = xs_start;
        while x < xs_end {
            let tl = luma_argb(pixels[row_u + x - step]);
            let tc = luma_argb(pixels[row_u + x]);
            let tr = luma_argb(pixels[row_u + x + step]);
            let ml = luma_argb(pixels[row_m + x - step]);
            let mr = luma_argb(pixels[row_m + x + step]);
            let bl = luma_argb(pixels[row_d + x - step]);
            let bc = luma_argb(pixels[row_d + x]);
            let br = luma_argb(pixels[row_d + x + step]);

            let gx = (-tl + tr - 2 * ml + 2 * mr - bl + br) as f64;
            let gy = (-tl - 2 * tc - tr + bl + 2 * bc + br) as f64;
            sum_sq += gx * gx + gy * gy;
            count += 1;
            x += step;
        }
        (sum_sq, count)
    };

    let (total_sq, total_count) = if row_count >= 16 {
        (0..row_count).into_par_iter()
            .map(row_eval)
            .reduce(|| (0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1))
    } else {
        (0..row_count)
            .map(row_eval)
            .fold((0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1))
    };

    if total_count == 0 {
        0.0
    } else {
        total_sq / (total_count as f64)
    }
}

pub fn mean_motion_diff(a: &[i32], b: &[i32], width: usize, height: usize) -> f32 {
    if FrameView::new(a, width, height).is_none() || FrameView::new(b, width, height).is_none() {
        return 0.0;
    }
    let step_x = (width / 24).max(1);
    let step_y = (height / 24).max(1);
    let mut sum: u64 = 0;
    let mut count: u64 = 0;
    let mut y = 0;
    while y < height {
        let row = y * width;
        let mut x = 0;
        while x < width {
            let l1 = luma_argb(a[row + x]);
            let l2 = luma_argb(b[row + x]);
            sum += (l1 - l2).unsigned_abs() as u64;
            count += 1;
            x += step_x;
        }
        y += step_y;
    }
    if count == 0 {
        0.0
    } else {
        (sum as f32) / (count as f32)
    }
}

/// Applies brightness, contrast, saturation (matching Android ColorMatrix math)
/// and optional luminance-only unsharp mask in parallel across rows using rayon.
pub fn process_tone_and_crisp_impl(
    pixels: &[i32],
    width: usize,
    height: usize,
    brightness: f32,
    contrast: f32,
    crisp_amount: f32,
    saturation: f32,
) -> Vec<i32> {
    let Some(view) = FrameView::new(pixels, width, height) else {
        return pixels.to_vec();
    };
    let expected = view.pixels.len();
    let src = view.pixels;

    let has_tone = (brightness).abs() > 0.01
        || (contrast - 1.0).abs() > 0.01
        || (saturation - 1.0).abs() > 0.01;
    let has_crisp = crisp_amount > 0.05 && width >= 4 && height >= 4;

    if !has_tone && !has_crisp {
        return src.to_vec();
    }

    // Tone + Saturation combined matrix:
    // Matches Android: satCm.setSaturation(sat); satCm.postConcat(toneCm);
    // Applying tone first: c' = contrast * c + translate
    // Then saturation: out_c = (invSat * luma_coeff) dot c' + sat * c'
    let tone_lut = ToneLut::from_tone(brightness, contrast);
    let sat = saturation;
    let inv_sat = 1.0_f32 - sat;
    // Android ColorMatrix uses Rec. 709 luminance weights for setSaturation
    let rw = 0.213_f32 * inv_sat;
    let gw = 0.715_f32 * inv_sat;
    let bw = 0.072_f32 * inv_sat;

    let apply_tone = |px: i32| -> i32 {
        let a = (px >> 24) & 0xFF;
        let rt = tone_lut.table[((px >> 16) & 0xFF) as usize];
        let gt = tone_lut.table[((px >> 8) & 0xFF) as usize];
        let bt = tone_lut.table[(px & 0xFF) as usize];

        let (ro, go, bo) = if (sat - 1.0).abs() > 0.01 {
            let l = rw * rt + gw * gt + bw * bt;
            (l + sat * rt, l + sat * gt, l + sat * bt)
        } else {
            (rt, gt, bt)
        };

        let ri = clamp_u8(ro.round() as i32);
        let gi = clamp_u8(go.round() as i32);
        let bi = clamp_u8(bo.round() as i32);
        (a << 24) | (ri << 16) | (gi << 8) | bi
    };

    let toned: Vec<i32> = if has_tone {
        let mut buf = vec![0_i32; expected];
        if expected >= 16_384 {
            buf.par_chunks_mut(width)
                .enumerate()
                .for_each(|(y, out_row)| {
                    let s_row = &src[y * width..(y + 1) * width];
                    for (dst, &px) in out_row.iter_mut().zip(s_row.iter()) {
                        *dst = apply_tone(px);
                    }
                });
        } else {
            for (dst, &px) in buf.iter_mut().zip(src.iter()) {
                *dst = apply_tone(px);
            }
        }
        buf
    } else {
        Vec::new()
    };

    let base: &[i32] = if has_tone { &toned } else { src };

    if !has_crisp {
        return if has_tone { toned } else { src.to_vec() };
    }

    let amount = crisp_amount * 0.85_f32;
    let threshold = 5_i32;
    let mut out = vec![0_i32; expected];

    let process_row = |y: usize, out_row: &mut [i32]| {
        if y == 0 || y == height - 1 {
            out_row.copy_from_slice(&base[y * width..(y + 1) * width]);
            return;
        }
        let prev = &base[(y - 1) * width..y * width];
        let curr = &base[y * width..(y + 1) * width];
        let next = &base[(y + 1) * width..(y + 2) * width];

        out_row[0] = curr[0];
        out_row[width - 1] = curr[width - 1];

        for x in 1..(width - 1) {
            let c = curr[x];
            let cr = (c >> 16) & 0xFF;
            let cg = (c >> 8) & 0xFF;
            let cb = c & 0xFF;
            let c_luma = (cr * 77 + cg * 150 + cb * 29) >> 8;

            let u_luma = luma_argb(prev[x]);
            let d_luma = luma_argb(next[x]);
            let l_luma = luma_argb(curr[x - 1]);
            let r_luma = luma_argb(curr[x + 1]);

            let diff_l = c_luma - ((u_luma + d_luma + l_luma + r_luma) >> 2);
            if diff_l.abs() > threshold {
                let delta = ((diff_l as f32) * amount) as i32;
                let out_r = clamp_u8(cr + delta);
                let out_g = clamp_u8(cg + delta);
                let out_b = clamp_u8(cb + delta);
                out_row[x] = (0xFF_u32 << 24) as i32 | (out_r << 16) | (out_g << 8) | out_b;
            } else {
                out_row[x] = c;
            }
        }
    };

    if height >= 16 {
        out.par_chunks_mut(width)
            .enumerate()
            .for_each(|(y, out_row)| process_row(y, out_row));
    } else {
        for (y, out_row) in out.chunks_mut(width).enumerate() {
            process_row(y, out_row);
        }
    }

    out
}

pub fn combine_frame_score_impl(
    face_tenengrad: f64,
    global_tenengrad: f64,
    has_face: bool,
    portrait_hero: bool,
    eyes_open: f32,
    smile: f32,
) -> f64 {
    if !has_face {
        return global_tenengrad * 0.4;
    }
    let raw = 0.80 * face_tenengrad + 0.20 * global_tenengrad;
    if portrait_hero {
        let e = eyes_open.clamp(0.0, 1.0) as f64;
        let s = smile.clamp(0.0, 1.0) as f64;
        raw * (0.45 + 0.55 * e) * (0.75 + 0.25 * s)
    } else {
        raw
    }
}

pub fn select_peaks_impl(
    timestamps_ms: &[i64],
    scores: &[f64],
    min_gap_ms: i64,
    max_peaks: usize,
) -> Vec<i32> {
    let n = timestamps_ms.len().min(scores.len());
    if n == 0 || max_peaks == 0 {
        return Vec::new();
    }

    let mut order: Vec<usize> = (0..n).collect();
    order.sort_by(|&a, &b| {
        scores[b]
            .partial_cmp(&scores[a])
            .unwrap_or(std::cmp::Ordering::Equal)
    });

    let mut picked: Vec<usize> = Vec::with_capacity(max_peaks.min(n));
    for idx in order {
        let ts = timestamps_ms[idx];
        let too_close = picked
            .iter()
            .any(|&p| timestamps_ms[p].abs_diff(ts) < min_gap_ms.max(0) as u64);
        if !too_close {
            picked.push(idx);
            if picked.len() >= max_peaks {
                break;
            }
        }
    }

    picked.sort_by_key(|&idx| timestamps_ms[idx]);
    picked.into_iter().map(|idx| idx as i32).collect()
}

/// Computes a 64-bit difference hash (dHash) from a 9x8 (72-pixel) ARGB_8888 buffer.
pub fn dhash_9x8_impl(pixels: &[i32]) -> i64 {
    if pixels.len() < 72 {
        return 0;
    }
    let mut hash: u64 = 0;
    let mut bit: u32 = 0;
    for y in 0..8 {
        let row = y * 9;
        for x in 0..8 {
            let left = luma_argb(pixels[row + x]);
            let right = luma_argb(pixels[row + x + 1]);
            if left > right {
                hash |= 1_u64 << bit;
            }
            bit += 1;
        }
    }
    hash as i64
}

pub fn hamming_distance_impl(a: i64, b: i64) -> i32 {
    ((a as u64) ^ (b as u64)).count_ones() as i32
}

/// Validate JNI image geometry before any native allocation or array copy.
fn image_len(width: jint, height: jint, array_len: usize) -> Option<usize> {
    if width <= 0 || height <= 0 { return None; }
    let len = (width as usize).checked_mul(height as usize)?;
    (len <= array_len).then_some(len)
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_engineInfo(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    env.new_string(ENGINE_INFO)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_computeTenengrad(
    env: JNIEnv,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
    left: jint,
    top: jint,
    right: jint,
    bottom: jint,
) -> jdouble {
    if width <= 0 || height <= 0 {
        return 0.0;
    }
    let len = match env.get_array_length(&pixels) {
        Ok(l) if l > 0 => l as usize,
        _ => return 0.0,
    };
    let Some(len) = image_len(width, height, len) else { return 0.0; };
    let mut buf = vec![0_i32; len];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return 0.0;
    }
    tenengrad_score(&buf, width as usize, height as usize, left, top, right, bottom)
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_computeMeanMotionDiff(
    env: JNIEnv,
    _class: JClass,
    a: JIntArray,
    b: JIntArray,
    width: jint,
    height: jint,
) -> jfloat {
    if width <= 0 || height <= 0 {
        return 0.0;
    }
    let la = match env.get_array_length(&a) {
        Ok(l) if l > 0 => l as usize,
        _ => return 0.0,
    };
    let lb = match env.get_array_length(&b) {
        Ok(l) if l > 0 => l as usize,
        _ => return 0.0,
    };
    let Some(len) = image_len(width, height, la.min(lb)) else { return 0.0; };
    let mut ba = vec![0_i32; len];
    let mut bb = vec![0_i32; len];
    if env.get_int_array_region(&a, 0, &mut ba).is_err()
        || env.get_int_array_region(&b, 0, &mut bb).is_err()
    {
        return 0.0;
    }
    mean_motion_diff(&ba, &bb, width as usize, height as usize)
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_processToneAndCrisp<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    pixels: JIntArray<'local>,
    width: jint,
    height: jint,
    brightness: jfloat,
    contrast: jfloat,
    crisp_amount: jfloat,
    saturation: jfloat,
) -> JIntArray<'local> {
    if width <= 0 || height <= 0 {
        return pixels;
    }
    let len = match env.get_array_length(&pixels) {
        Ok(l) if l > 0 => l as usize,
        _ => return pixels,
    };
    let Some(len) = image_len(width, height, len) else { return pixels; };
    let mut buf = vec![0_i32; len];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return pixels;
    }
    let result = process_tone_and_crisp_impl(
        &buf,
        width as usize,
        height as usize,
        brightness,
        contrast,
        crisp_amount,
        saturation,
    );
    match env.new_int_array(result.len() as i32) {
        Ok(arr) => {
            if env.set_int_array_region(&arr, 0, &result).is_ok() {
                arr
            } else {
                pixels
            }
        }
        Err(_) => pixels,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_combineFrameScore(
    _env: JNIEnv,
    _class: JClass,
    face_tenengrad: jdouble,
    global_tenengrad: jdouble,
    has_face: jboolean,
    portrait_hero: jboolean,
    eyes_open: jfloat,
    smile: jfloat,
) -> jdouble {
    combine_frame_score_impl(
        face_tenengrad,
        global_tenengrad,
        has_face == JNI_TRUE,
        portrait_hero == JNI_TRUE,
        eyes_open,
        smile,
    )
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_selectPeaks<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    timestamps_ms: JLongArray<'local>,
    scores: JDoubleArray<'local>,
    min_gap_ms: jlong,
    max_peaks: jint,
) -> jintArray {
    let empty = || env.new_int_array(0).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut());
    if max_peaks <= 0 {
        return empty();
    }
    let lt = match env.get_array_length(&timestamps_ms) {
        Ok(l) if l > 0 => l as usize,
        _ => return empty(),
    };
    let ls = match env.get_array_length(&scores) {
        Ok(l) if l > 0 => l as usize,
        _ => return empty(),
    };
    let mut ts = vec![0_i64; lt];
    let mut sc = vec![0.0_f64; ls];
    if env.get_long_array_region(&timestamps_ms, 0, &mut ts).is_err()
        || env.get_double_array_region(&scores, 0, &mut sc).is_err()
    {
        return empty();
    }
    let selected = select_peaks_impl(&ts, &sc, min_gap_ms, max_peaks as usize);
    match env.new_int_array(selected.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &selected);
            arr.into_raw()
        }
        Err(_) => empty(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_dHashFrom9x8(
    env: JNIEnv,
    _class: JClass,
    pixels: JIntArray,
) -> jlong {
    let len = match env.get_array_length(&pixels) {
        Ok(l) if l >= 72 => 72,
        _ => return 0,
    };
    let mut buf = vec![0_i32; len];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return 0;
    }
    dhash_9x8_impl(&buf)
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_hammingDistance(
    _env: JNIEnv,
    _class: JClass,
    a: jlong,
    b: jlong,
) -> jint {
    hamming_distance_impl(a, b)
}


// ---------------------------------------------------------------------------
// FrameDial Rust Core v0.2.0 — Pro Enhance, Auto Metrics & dHash Dedupe
// ---------------------------------------------------------------------------

#[inline]
fn clamp_f32(v: f32, lo: f32, hi: f32) -> f32 {
    if v < lo { lo } else if v > hi { hi } else { v }
}

/// Fused parallel image enhancer:
/// 1) Optional edge-preserving 3x3 luma denoise (run BEFORE sharpening so ISO noise isn't amplified)
/// 2) Brightness, contrast, shadow lift, highlight recovery, warmth/WB, saturation & skin-safe vibrance
/// 3) Optional luminance-only unsharp mask ("Crisp")
///
/// Allocates a single buffer when no spatial filter (denoise/crisp) is active.
#[allow(clippy::too_many_arguments)]
pub fn process_pro_enhance_impl(
    pixels: &[i32],
    width: usize,
    height: usize,
    brightness: f32,
    contrast: f32,
    saturation: f32,
    vibrance: f32,
    warmth: f32,
    shadows: f32,
    highlights: f32,
    denoise: f32,
    crisp_amount: f32,
) -> Vec<i32> {
    let Some(view) = FrameView::new(pixels, width, height) else {
        return pixels.to_vec();
    };
    let expected = view.pixels.len();
    let src = view.pixels;

    let has_brightness = brightness.abs() > 0.005;
    let has_contrast = (contrast - 1.0).abs() > 0.005;
    let has_sat = (saturation - 1.0).abs() > 0.005;
    let has_vib = vibrance.abs() > 0.005;
    let has_warmth = warmth.abs() > 0.005;
    let has_sh = shadows.abs() > 0.005;
    let has_hl = highlights.abs() > 0.005;
    let has_point = has_brightness || has_contrast || has_sat || has_vib || has_warmth || has_sh || has_hl;
    let has_denoise = denoise > 0.02 && width >= 4 && height >= 4;
    let has_crisp = crisp_amount > 0.02 && width >= 4 && height >= 4;

    if !has_point && !has_denoise && !has_crisp {
        return src.to_vec();
    }

    // Step 1: optional edge-preserving 3x3 luma denoise (only blends similar-luma neighbors)
    let denoised: Vec<i32> = if has_denoise {
        let strength = clamp_f32(denoise, 0.0, 1.0);
        // Range threshold grows smoothly with denoise slider (10..38 luma units)
        let range_thresh = 10.0_f32 + strength * 28.0_f32;
        let inv_range_sq = 1.0_f32 / (range_thresh * range_thresh * 2.0_f32);
        let blend = 0.25_f32 + strength * 0.55_f32;

        let mut buf = vec![0_i32; expected];
        let denoise_row = |y: usize, out_row: &mut [i32]| {
            if y == 0 || y == height - 1 {
                out_row.copy_from_slice(&src[y * width..(y + 1) * width]);
                return;
            }
            let prev = &src[(y - 1) * width..y * width];
            let curr = &src[y * width..(y + 1) * width];
            let next = &src[(y + 1) * width..(y + 2) * width];
            out_row[0] = curr[0];
            out_row[width - 1] = curr[width - 1];
            for x in 1..(width - 1) {
                let c = curr[x];
                let a = (c >> 24) & 0xFF;
                let cr = ((c >> 16) & 0xFF) as f32;
                let cg = ((c >> 8) & 0xFF) as f32;
                let cb = (c & 0xFF) as f32;
                let cl = 0.299 * cr + 0.587 * cg + 0.114 * cb;

                let mut sr = cr * 1.5;
                let mut sg = cg * 1.5;
                let mut sb = cb * 1.5;
                let mut sw = 1.5_f32;

                let neighbors = [
                    prev[x - 1], prev[x], prev[x + 1],
                    curr[x - 1],          curr[x + 1],
                    next[x - 1], next[x], next[x + 1],
                ];
                for n in neighbors {
                    let nr = ((n >> 16) & 0xFF) as f32;
                    let ng = ((n >> 8) & 0xFF) as f32;
                    let nb = (n & 0xFF) as f32;
                    let nl = 0.299 * nr + 0.587 * ng + 0.114 * nb;
                    let dl = nl - cl;
                    let w = (-dl * dl * inv_range_sq).exp();
                    sr += nr * w;
                    sg += ng * w;
                    sb += nb * w;
                    sw += w;
                }
                let avg_r = sr / sw;
                let avg_g = sg / sw;
                let avg_b = sb / sw;
                let rr = clamp_u8((cr + (avg_r - cr) * blend).round() as i32);
                let gg = clamp_u8((cg + (avg_g - cg) * blend).round() as i32);
                let bb = clamp_u8((cb + (avg_b - cb) * blend).round() as i32);
                out_row[x] = (a << 24) | (rr << 16) | (gg << 8) | bb;
            }
        };
        if height >= 16 {
            buf.par_chunks_mut(width).enumerate().for_each(|(y, row)| denoise_row(y, row));
        } else {
            for (y, row) in buf.chunks_mut(width).enumerate() {
                denoise_row(y, row);
            }
        }
        buf
    } else {
        Vec::new()
    };

    let tone_src: &[i32] = if has_denoise { &denoised } else { src };

    // Step 2: fused tone, shadow/highlight recovery, warmth, saturation & vibrance
    let tone_lut = ToneLut::from_tone(brightness, contrast);
    let warmth_r = 1.0_f32 + warmth * 0.22_f32;
    let warmth_g = 1.0_f32 + warmth * 0.03_f32;
    let warmth_b = 1.0_f32 - warmth * 0.24_f32;
    let sh = clamp_f32(shadows, -0.6, 0.9);
    let hl = clamp_f32(highlights, -0.9, 0.6);
    let sat = clamp_f32(saturation, 0.0, 2.0);
    let vib = clamp_f32(vibrance, -0.6, 1.0);

    let apply_point = |px: i32| -> i32 {
        let a = (px >> 24) & 0xFF;
        let mut r = tone_lut.table[((px >> 16) & 0xFF) as usize];
        let mut g = tone_lut.table[((px >> 8) & 0xFF) as usize];
        let mut b = tone_lut.table[(px & 0xFF) as usize];

        if has_sh || has_hl {
            let l_raw = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0;
            let l = clamp_f32(l_raw, 0.0, 1.0);
            let mut delta = 0.0_f32;
            if has_sh {
                // Smooth quadratic weight peaking in dark tones
                let w = (1.0 - l) * (1.0 - l);
                delta += sh * w * 96.0;
            }
            if has_hl {
                // Smooth quadratic weight peaking in bright tones
                let w = l * l;
                delta += hl * w * 96.0;
            }
            r += delta;
            g += delta;
            b += delta;
        }

        if has_warmth {
            r *= warmth_r;
            g *= warmth_g;
            b *= warmth_b;
        }

        if has_sat || has_vib {
            let luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
            let mut eff_sat = sat;
            if has_vib {
                let mx = r.max(g).max(b);
                let mn = r.min(g).min(b);
                let px_sat = clamp_f32((mx - mn) / (mx.max(1.0)), 0.0, 1.0);
                // Protect already-saturated regions (e.g., skin tones) when boosting vibrance
                let vib_boost = vib * (1.0 - px_sat);
                eff_sat = (eff_sat + vib_boost).max(0.0);
            }
            r = luma + (r - luma) * eff_sat;
            g = luma + (g - luma) * eff_sat;
            b = luma + (b - luma) * eff_sat;
        }

        let ri = clamp_u8(r.round() as i32);
        let gi = clamp_u8(g.round() as i32);
        let bi = clamp_u8(b.round() as i32);
        (a << 24) | (ri << 16) | (gi << 8) | bi
    };

    let toned: Vec<i32> = if has_point {
        if has_denoise && !has_crisp {
            // Reuse denoised buffer in-place when no unsharp pass follows
            let mut reused = denoised;
            if expected >= 16_384 {
                reused.par_chunks_mut(width).for_each(|row| {
                    for px in row.iter_mut() {
                        *px = apply_point(*px);
                    }
                });
            } else {
                for px in reused.iter_mut() {
                    *px = apply_point(*px);
                }
            }
            return reused;
        }
        let mut buf = vec![0_i32; expected];
        if expected >= 16_384 {
            buf.par_chunks_mut(width).enumerate().for_each(|(y, out_row)| {
                let s_row = &tone_src[y * width..(y + 1) * width];
                for (dst, &px) in out_row.iter_mut().zip(s_row.iter()) {
                    *dst = apply_point(px);
                }
            });
        } else {
            for (dst, &px) in buf.iter_mut().zip(tone_src.iter()) {
                *dst = apply_point(px);
            }
        }
        buf
    } else {
        Vec::new()
    };

    let base: &[i32] = if has_point {
        &toned
    } else if has_denoise {
        &denoised
    } else {
        src
    };

    if !has_crisp {
        return if has_point {
            toned
        } else if has_denoise {
            denoised
        } else {
            src.to_vec()
        };
    }

    // Step 3: luminance-only unsharp mask ("Crisp")
    let amount = clamp_f32(crisp_amount, 0.0, 1.5) * 0.85_f32;
    let threshold = 5_i32;
    let mut out = vec![0_i32; expected];
    let crisp_row = |y: usize, out_row: &mut [i32]| {
        if y == 0 || y == height - 1 {
            out_row.copy_from_slice(&base[y * width..(y + 1) * width]);
            return;
        }
        let prev = &base[(y - 1) * width..y * width];
        let curr = &base[y * width..(y + 1) * width];
        let next = &base[(y + 1) * width..(y + 2) * width];
        out_row[0] = curr[0];
        out_row[width - 1] = curr[width - 1];
        for x in 1..(width - 1) {
            let c = curr[x];
            let a = (c >> 24) & 0xFF;
            let cr = (c >> 16) & 0xFF;
            let cg = (c >> 8) & 0xFF;
            let cb = c & 0xFF;
            let c_luma = (cr * 77 + cg * 150 + cb * 29) >> 8;
            let avg_luma = (luma_argb(prev[x]) + luma_argb(next[x]) + luma_argb(curr[x - 1]) + luma_argb(curr[x + 1])) >> 2;
            let diff_l = c_luma - avg_luma;
            if diff_l.abs() > threshold {
                let delta = ((diff_l as f32) * amount) as i32;
                let rr = clamp_u8(cr + delta);
                let gg = clamp_u8(cg + delta);
                let bb = clamp_u8(cb + delta);
                out_row[x] = (a << 24) | (rr << 16) | (gg << 8) | bb;
            } else {
                out_row[x] = c;
            }
        }
    };
    if height >= 16 {
        out.par_chunks_mut(width).enumerate().for_each(|(y, row)| crisp_row(y, row));
    } else {
        for (y, row) in out.chunks_mut(width).enumerate() {
            crisp_row(y, row);
        }
    }
    out
}

/// Computes exposure, clipping, noise & suggested Auto-Enhance parameters.
/// Returns `[mean_luma, shadow_clip, highlight_clip, noise_est, sug_brightness, sug_contrast, sug_shadows, sug_highlights]`.
pub fn analyze_frame_metrics_impl(pixels: &[i32], width: usize, height: usize) -> [f32; 8] {
    if width < 4 || height < 4 || FrameView::new(pixels, width, height).is_none() {
        return [0.5, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0];
    }
    let step_x = (width / 64).max(1);
    let step_y = (height / 64).max(1);
    let mut hist = [0_u32; 256];
    let mut total = 0_u64;
    let mut sum_luma = 0_u64;
    let mut shadow_clip = 0_u64;
    let mut highlight_clip = 0_u64;
    let mut noise_sum = 0_u64;
    let mut noise_cnt = 0_u64;

    let mut y = step_y;
    while y + step_y < height {
        let mut x = step_x;
        while x + step_x < width {
            let l = luma_argb(pixels[y * width + x]).clamp(0, 255) as usize;
            hist[l] += 1;
            total += 1;
            sum_luma += l as u64;
            if l <= 12 {
                shadow_clip += 1;
            } else if l >= 244 {
                highlight_clip += 1;
            }
            // High-frequency residual estimate (smooth regions vs grainy ISO noise)
            let lx = luma_argb(pixels[y * width + x + step_x]);
            let ly = luma_argb(pixels[(y + step_y) * width + x]);
            let grad = (l as i32 - lx).abs() + (l as i32 - ly).abs();
            if grad < 40 {
                noise_sum += grad as u64;
                noise_cnt += 1;
            }
            x += step_x;
        }
        y += step_y;
    }

    if total == 0 {
        return [0.5, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0];
    }

    let mean_luma = (sum_luma as f32 / total as f32) / 255.0;
    let sh_pct = shadow_clip as f32 / total as f32;
    let hl_pct = highlight_clip as f32 / total as f32;
    let noise_est = if noise_cnt == 0 {
        0.0
    } else {
        clamp_f32((noise_sum as f32 / noise_cnt as f32) / 16.0, 0.0, 1.0)
    };

    // Percentiles (2nd and 98th) for adaptive contrast suggestion
    let p2_target = (total * 2).div_ceil(100);
    let p98_target = (total * 98).div_ceil(100);
    let mut acc = 0_u64;
    let mut p2 = None;
    let mut p98 = 255_i32;
    for (bin, &cnt) in hist.iter().enumerate() {
        acc += cnt as u64;
        if p2.is_none() && acc >= p2_target {
            p2 = Some(bin as i32);
        }
        if acc >= p98_target {
            p98 = bin as i32;
            break;
        }
    }
    let spread = (p98 - p2.unwrap_or(0)).max(32) as f32 / 255.0;
    let sug_brightness = clamp_f32((0.48 - mean_luma) * 0.55, -0.18, 0.18);
    let sug_contrast = clamp_f32(1.0 + (0.76 - spread) * 0.55, 0.92, 1.30);
    let sug_shadows = clamp_f32(sh_pct * 1.8, 0.0, 0.55);
    let sug_highlights = clamp_f32(-hl_pct * 1.8, -0.55, 0.0);

    [mean_luma, sh_pct, hl_pct, noise_est, sug_brightness, sug_contrast, sug_shadows, sug_highlights]
}

/// Selects visually distinct peak frames by combining temporal gap (`min_gap_ms`)
/// with perceptual `dHash` Hamming distance (`min_hamming`), sorted chronologically.
pub fn select_unique_peaks_impl(
    timestamps_ms: &[i64],
    scores: &[f64],
    dhashes: &[i64],
    min_gap_ms: i64,
    min_hamming: i32,
    max_peaks: usize,
) -> Vec<i32> {
    let n = timestamps_ms.len().min(scores.len()).min(dhashes.len());
    if n == 0 || max_peaks == 0 {
        return Vec::new();
    }
    let mut order: Vec<usize> = (0..n).collect();
    order.sort_by(|&a, &b| scores[b].partial_cmp(&scores[a]).unwrap_or(std::cmp::Ordering::Equal));

    let mut picked: Vec<usize> = Vec::with_capacity(max_peaks.min(n));
    for idx in order {
        let ts = timestamps_ms[idx];
        let h = dhashes[idx];
        let too_close = picked.iter().any(|&p| timestamps_ms[p].abs_diff(ts) < min_gap_ms.max(0) as u64);
        if too_close {
            continue;
        }
        let too_similar = min_hamming > 0
            && picked.iter().any(|&p| hamming_distance_impl(dhashes[p], h) < min_hamming);
        if too_similar {
            continue;
        }
        picked.push(idx);
        if picked.len() >= max_peaks {
            break;
        }
    }
    picked.sort_by_key(|&i| timestamps_ms[i]);
    picked.into_iter().map(|i| i as i32).collect()
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_processProEnhance<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    pixels: JIntArray<'local>,
    width: jint,
    height: jint,
    brightness: jfloat,
    contrast: jfloat,
    saturation: jfloat,
    vibrance: jfloat,
    warmth: jfloat,
    shadows: jfloat,
    highlights: jfloat,
    denoise: jfloat,
    crisp_amount: jfloat,
) -> jintArray {
    let len = match env.get_array_length(&pixels) {
        Ok(l) if l > 0 => l as usize,
        _ => return env.new_int_array(0).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut()),
    };
    let Some(len) = image_len(width, height, len) else { return pixels.into_raw(); };
    let mut input = vec![0_i32; len];
    if env.get_int_array_region(&pixels, 0, &mut input).is_err() {
        return pixels.into_raw();
    }
    let w = width.max(0) as usize;
    let h = height.max(0) as usize;
    let output = process_pro_enhance_impl(
        &input,
        w,
        h,
        brightness,
        contrast,
        saturation,
        vibrance,
        warmth,
        shadows,
        highlights,
        denoise,
        crisp_amount,
    );
    match env.new_int_array(output.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &output);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_analyzeFrameMetrics<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    pixels: JIntArray<'local>,
    width: jint,
    height: jint,
) -> jfloatArray {
    let len = match env.get_array_length(&pixels) {
        Ok(l) if l > 0 => l as usize,
        _ => return std::ptr::null_mut(),
    };
    let Some(len) = image_len(width, height, len) else { return std::ptr::null_mut(); };
    let mut input = vec![0_i32; len];
    if env.get_int_array_region(&pixels, 0, &mut input).is_err() {
        return std::ptr::null_mut();
    }
    let metrics = analyze_frame_metrics_impl(&input, width.max(0) as usize, height.max(0) as usize);
    match env.new_float_array(metrics.len() as i32) {
        Ok(arr) => {
            let _ = env.set_float_array_region(&arr, 0, &metrics);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_darkmodestudio_framedial_engine_FrameDialNative_selectUniquePeaks<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    timestamps_ms: JLongArray<'local>,
    scores: JDoubleArray<'local>,
    dhashes: JLongArray<'local>,
    min_gap_ms: jlong,
    min_hamming: jint,
    max_peaks: jint,
) -> jintArray {
    let empty = || env.new_int_array(0).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut());
    let ts_len = match env.get_array_length(&timestamps_ms) { Ok(l) if l > 0 => l as usize, _ => return empty() };
    let sc_len = match env.get_array_length(&scores) { Ok(l) if l > 0 => l as usize, _ => return empty() };
    let dh_len = match env.get_array_length(&dhashes) { Ok(l) if l > 0 => l as usize, _ => return empty() };
    let n = ts_len.min(sc_len).min(dh_len);
    let mut ts_buf = vec![0_i64; n];
    let mut sc_buf = vec![0_f64; n];
    let mut dh_buf = vec![0_i64; n];
    if env.get_long_array_region(&timestamps_ms, 0, &mut ts_buf).is_err()
        || env.get_double_array_region(&scores, 0, &mut sc_buf).is_err()
        || env.get_long_array_region(&dhashes, 0, &mut dh_buf).is_err()
    {
        return empty();
    }
    let out = select_unique_peaks_impl(&ts_buf, &sc_buf, &dh_buf, min_gap_ms, min_hamming, max_peaks.max(0) as usize);
    match env.new_int_array(out.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &out);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pack(r: i32, g: i32, b: i32) -> i32 {
        (0xFF_u32 << 24) as i32 | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
    }

    #[test]
    fn tenengrad_flat_vs_checkerboard() {
        let w = 32;
        let h = 32;
        let flat = vec![pack(128, 128, 128); w * h];
        let mut sharp = vec![0_i32; w * h];
        for y in 0..h {
            for x in 0..w {
                let v = if ((x / 2) + (y / 2)) % 2 == 0 { 255 } else { 0 };
                sharp[y * w + x] = pack(v, v, v);
            }
        }
        let s_flat = tenengrad_score(&flat, w, h, 0, 0, w as i32, h as i32);
        let s_sharp = tenengrad_score(&sharp, w, h, 0, 0, w as i32, h as i32);
        assert_eq!(s_flat, 0.0);
        assert!(s_sharp > 1000.0);
    }

    #[test]
    fn motion_diff_identical_vs_shifted() {
        let w = 48;
        let h = 48;
        let a = vec![pack(20, 20, 20); w * h];
        let b = vec![pack(120, 120, 120); w * h];
        assert_eq!(mean_motion_diff(&a, &a, w, h), 0.0);
        let diff = mean_motion_diff(&a, &b, w, h);
        assert!((diff - 100.0).abs() < 2.0);
    }

    #[test]
    fn fused_tone_and_crisp_increases_contrast_on_edge() {
        let w = 16;
        let h = 16;
        let mut img = vec![pack(100, 100, 100); w * h];
        for y in 0..h {
            for x in 8..w {
                img[y * w + x] = pack(180, 180, 180);
            }
        }
        let out = process_tone_and_crisp_impl(&img, w, h, 0.05, 1.15, 0.8, 1.1);
        assert_eq!(out.len(), img.len());
        let left_luma = luma_argb(out[8 * w + 6]);
        let right_luma = luma_argb(out[8 * w + 9]);
        assert!(right_luma > left_luma + 80);
    }

    #[test]
    fn combine_score_portrait_hero_prefers_open_eyes_smile() {
        let closed = combine_frame_score_impl(1000.0, 500.0, true, true, 0.0, 0.0);
        let open = combine_frame_score_impl(1000.0, 500.0, true, true, 1.0, 1.0);
        let no_face = combine_frame_score_impl(1000.0, 500.0, false, true, 1.0, 1.0);
        assert!(open > closed * 2.0);
        assert!((no_face - 200.0).abs() < 1e-6);
    }

    #[test]
    fn select_peaks_respects_min_gap_and_sorts_chronologically() {
        let ts = [1000, 1200, 3000, 3100, 6000];
        let scores = [50.0, 90.0, 80.0, 40.0, 70.0];
        let picked = select_peaks_impl(&ts, &scores, 800, 8);
        assert_eq!(picked, vec![1, 2, 4]);
    }

    #[test]
    fn dhash_identical_is_zero_and_inverted_is_64() {
        let mut a = vec![0_i32; 72];
        let mut b = vec![0_i32; 72];
        for y in 0..8 {
            for x in 0..9 {
                let v = (x * 25) as i32;
                a[y * 9 + x] = pack(v, v, v);
                b[y * 9 + x] = pack(255 - v, 255 - v, 255 - v);
            }
        }
        let ha = dhash_9x8_impl(&a);
        let hb = dhash_9x8_impl(&b);
        assert_eq!(hamming_distance_impl(ha, ha), 0);
        assert_eq!(hamming_distance_impl(ha, hb), 64);
    }

    #[test]
    fn pro_enhance_warmth_shadows_highlights_and_bw() {
        let mut px = vec![pack(40, 40, 40); 16 * 16];
        // Bright pixel for highlight test
        px[0] = pack(240, 240, 240);
        // Warm + shadow lift raises red > blue and lifts dark pixel
        let out_warm = process_pro_enhance_impl(&px, 16, 16, 0.0, 1.0, 1.0, 0.0, 0.4, 0.6, -0.5, 0.0, 0.0);
        let dark = out_warm[100];
        let r = (dark >> 16) & 0xFF;
        let b = dark & 0xFF;
        assert!(r > 40 && r > b, "expected lifted warm pixel, got r={} b={}", r, b);
        let bright = (out_warm[0] >> 16) & 0xFF;
        assert!(bright < 240, "expected recovered highlight < 240, got {}", bright);

        // B&W mode (saturation = 0) produces equal channels
        let colored = vec![pack(200, 80, 40); 8 * 8];
        let bw = process_pro_enhance_impl(&colored, 8, 8, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        let p = bw[0];
        assert_eq!((p >> 16) & 0xFF, (p >> 8) & 0xFF);
        assert_eq!((p >> 8) & 0xFF, p & 0xFF);
    }

    #[test]
    fn pro_enhance_denoise_smooths_grain_and_preserves_edges() {
        let w = 16usize;
        let h = 16usize;
        let mut px = vec![pack(120, 120, 120); w * h];
        // Add mild checkerboard grain around 120 +/- 8
        for y in 0..h {
            for x in 0..w {
                let d = if (x + y) % 2 == 0 { 8 } else { -8 };
                px[y * w + x] = pack(120 + d, 120 + d, 120 + d);
            }
        }
        let smoothed = process_pro_enhance_impl(&px, w, h, 0.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.8, 0.0);
        let orig_diff = (((px[5 * w + 5] >> 16) & 0xFF) - ((px[5 * w + 6] >> 16) & 0xFF)).abs();
        let sm_diff = (((smoothed[5 * w + 5] >> 16) & 0xFF) - ((smoothed[5 * w + 6] >> 16) & 0xFF)).abs();
        assert!(sm_diff < orig_diff, "expected denoise to reduce grain diff {} < {}", sm_diff, orig_diff);
    }

    #[test]
    fn analyze_frame_metrics_detects_dark_and_bright_frames() {
        let dark = vec![pack(10, 10, 10); 32 * 32];
        let dm = analyze_frame_metrics_impl(&dark, 32, 32);
        assert!(dm[0] < 0.1 && dm[1] > 0.9 && dm[4] > 0.0 && dm[6] > 0.3);

        let bright = vec![pack(250, 250, 250); 32 * 32];
        let bm = analyze_frame_metrics_impl(&bright, 32, 32);
        assert!(bm[0] > 0.9 && bm[2] > 0.9 && bm[4] < 0.0 && bm[7] < -0.3);
    }

    #[test]
    fn select_unique_peaks_drops_visual_duplicates() {
        let ts = [0_i64, 2000, 4000, 6000];
        let sc = [100.0, 95.0, 90.0, 80.0];
        // Frame 0 and 1 are identical dHash; frame 2 is very different; frame 3 differs by 1 bit from 0
        let dh = [0_i64, 0_i64, -1_i64, 1_i64];
        let picked = select_unique_peaks_impl(&ts, &sc, &dh, 500, 6, 4);
        assert_eq!(picked, vec![0, 2], "expected only visually distinct frames 0 and 2, got {:?}", picked);
    }

    #[test]
    fn rejects_invalid_geometry_before_native_copy() {
        assert_eq!(image_len(4, 5, 25), Some(20));
        assert_eq!(image_len(4, 5, 19), None);
        assert_eq!(image_len(-1, 5, 25), None);
        assert_eq!(image_len(i32::MAX, i32::MAX, 72), None);
        assert_eq!(tenengrad_score(&[], usize::MAX, 8, 0, 0, 8, 8), 0.0);
        assert_eq!(mean_motion_diff(&[], &[], usize::MAX, 8), 0.0);
    }

    #[test]
    fn black_percentile_is_not_overwritten() {
        let mut img = vec![pack(0, 0, 0); 32 * 32];
        for row in img.chunks_mut(32) {
            for px in &mut row[4..] { *px = pack(240, 240, 240); }
        }
        let metrics = analyze_frame_metrics_impl(&img, 32, 32);
        assert!(metrics[5] < 1.0, "wide dynamic range should not boost contrast: {:?}", metrics);
    }

    #[test]
    fn tenengrad_matches_scalar_reference_across_rois() {
        let (w, h) = (207usize, 143usize);
        let pixels: Vec<i32> = (0..w*h).map(|i| pack((i*13%256) as i32,(i*19%256) as i32,(i*31%256) as i32)).collect();
        for (left,top,right,bottom) in [(2,2,205,141),(10,20,40,55),(15,10,180,130),(2,2,4,4)] {
            let step = (((right-left).min(bottom-top) / 90).max(1)) as usize;
            let mut sum = 0_u64;
            let mut count = 0_u64;
            let get = |x:usize,y:usize| luma_argb(pixels[y*w+x]);
            for y in (top as usize + step..bottom as usize-step).step_by(step) {
                for x in (left as usize+step..right as usize-step).step_by(step) {
                    let gx = -get(x-step,y-step)+get(x+step,y-step)-2*get(x-step,y)+2*get(x+step,y)-get(x-step,y+step)+get(x+step,y+step);
                    let gy = -get(x-step,y-step)-2*get(x,y-step)-get(x+step,y-step)+get(x-step,y+step)+2*get(x,y+step)+get(x+step,y+step);
                    sum += (gx*gx+gy*gy) as u64;
                    count += 1;
                }
            }
            let expected = if count == 0 { 0.0 } else { sum as f64/count as f64 };
            assert_eq!(tenengrad_score(&pixels,w,h,left,top,right,bottom),expected);
        }
    }

    #[test]
    fn frame_view_and_tone_lut_match_reference() {
        let data = vec![pack(64, 128, 220); 4 * 4];
        let view = FrameView::new(&data, 4, 4).expect("valid frame view");
        assert_eq!(view.row(2).len(), 4);
        assert!(FrameView::new(&data, 8, 8).is_none());

        let lut = ToneLut::from_tone(0.1, 1.2);
        let translate = (-0.5_f32 * 1.2 + 0.5_f32 + 0.1) * 255.0_f32;
        assert!((lut.table[128] - (1.2 * 128.0 + translate)).abs() < 1e-4);
    }
}
