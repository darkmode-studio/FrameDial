use jni::objects::{JClass, JDoubleArray, JIntArray, JLongArray};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use rayon::prelude::*;

const ENGINE_INFO: &str =
    "Rust core v0.1.0 (aarch64 · LTO · rayon · Tenengrad · Fused Tone+Unsharp · Stillness · dHash · PeakRank)";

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

pub fn tenengrad_score(
    pixels: &[i32],
    width: usize,
    height: usize,
    box_left: i32,
    box_top: i32,
    box_right: i32,
    box_bottom: i32,
) -> f64 {
    if width < 8 || height < 8 || pixels.len() < width * height {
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

    let ys: Vec<usize> = ((top + step)..(bottom - step)).step_by(step).collect();
    let xs_start = left + step;
    let xs_end = right - step;

    let row_eval = |&y: &usize| -> (f64, u64) {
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

    let (total_sq, total_count) = if ys.len() >= 16 {
        ys.par_iter()
            .map(row_eval)
            .reduce(|| (0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1))
    } else {
        ys.iter()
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
    if width == 0 || height == 0 || a.len() < width * height || b.len() < width * height {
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
    let expected = width.saturating_mul(height);
    if width == 0 || height == 0 || pixels.len() < expected {
        return pixels.to_vec();
    }
    let src = &pixels[..expected];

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
    let translate = (-0.5_f32 * contrast + 0.5_f32 + brightness) * 255.0_f32;
    let sat = saturation;
    let inv_sat = 1.0_f32 - sat;
    // Android ColorMatrix uses Rec. 709 luminance weights for setSaturation
    let rw = 0.213_f32 * inv_sat;
    let gw = 0.715_f32 * inv_sat;
    let bw = 0.072_f32 * inv_sat;

    let apply_tone = |px: i32| -> i32 {
        let a = (px >> 24) & 0xFF;
        let r0 = ((px >> 16) & 0xFF) as f32;
        let g0 = ((px >> 8) & 0xFF) as f32;
        let b0 = (px & 0xFF) as f32;

        let rt = contrast * r0 + translate;
        let gt = contrast * g0 + translate;
        let bt = contrast * b0 + translate;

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
            .any(|&p| (timestamps_ms[p] - ts).abs() < min_gap_ms);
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
    let mut ba = vec![0_i32; la];
    let mut bb = vec![0_i32; lb];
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
) -> JIntArray<'local> {
    let empty = || env.new_int_array(0).expect("empty int array");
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
            arr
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
        Ok(l) if l >= 72 => l as usize,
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
}
