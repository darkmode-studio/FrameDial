package com.darkmodestudio.framedial.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Complete enhancement parameters processed in parallel by the Rust core. */
data class EnhanceParams(
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val vibrance: Float = 0f,
    val warmth: Float = 0f,
    val shadows: Float = 0f,
    val highlights: Float = 0f,
    val denoise: Float = 0f,
    val crisp: Float = 0f
) {
    val isNeutral: Boolean
        get() = abs(brightness) <= 0.005f &&
            abs(contrast - 1f) <= 0.005f &&
            abs(saturation - 1f) <= 0.005f &&
            abs(vibrance) <= 0.005f &&
            abs(warmth) <= 0.005f &&
            abs(shadows) <= 0.005f &&
            abs(highlights) <= 0.005f &&
            denoise <= 0.02f &&
            crisp <= 0.02f
}

/** One-tap photo look presets backed by the Rust Pro Enhance pipeline. */
enum class LookPreset(val label: String, val params: EnhanceParams) {
    ORIG("Orig", EnhanceParams()),
    NATURAL("Natural", EnhanceParams(contrast = 1.06f, shadows = 0.14f, highlights = -0.10f, vibrance = 0.18f, crisp = 0.22f)),
    CRISP("Crisp", EnhanceParams(contrast = 1.12f, shadows = 0.08f, highlights = -0.06f, denoise = 0.18f, crisp = 0.65f)),
    WARM("Warm", EnhanceParams(brightness = 0.02f, contrast = 1.05f, warmth = 0.26f, shadows = 0.10f, vibrance = 0.15f, crisp = 0.18f)),
    VIVID("Vivid", EnhanceParams(contrast = 1.15f, saturation = 1.12f, vibrance = 0.35f, highlights = -0.12f, crisp = 0.30f)),
    BW("B&W", EnhanceParams(contrast = 1.24f, saturation = 0f, shadows = 0.10f, highlights = -0.12f, crisp = 0.45f))
}

/** Frame exposure/clipping/noise diagnostics & suggested auto-enhance values from Rust. */
data class FrameMetrics(
    val meanLuma: Float,
    val shadowClip: Float,
    val highlightClip: Float,
    val noiseEst: Float,
    val suggestedBrightness: Float,
    val suggestedContrast: Float,
    val suggestedShadows: Float,
    val suggestedHighlights: Float
)

/**
 * JNI bridge to the Rust native imaging & scoring core (`libframedial_core.so`).
 * All heavy pixel math runs in parallel via `rayon` with fat LTO on arm64-v8a.
 * Safe Kotlin fallbacks are provided only if the native library is unavailable.
 */
object FrameDialNative {

    val loaded: Boolean = try {
        System.loadLibrary("framedial_core")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: Throwable) {
        false
    }

    @JvmStatic external fun engineInfo(): String

    @JvmStatic external fun computeTenengrad(
        pixels: IntArray, width: Int, height: Int,
        left: Int, top: Int, right: Int, bottom: Int
    ): Double

    @JvmStatic external fun computeMeanMotionDiff(
        a: IntArray, b: IntArray, width: Int, height: Int
    ): Float

    @JvmStatic external fun processToneAndCrisp(
        pixels: IntArray, width: Int, height: Int,
        brightness: Float, contrast: Float, crispAmount: Float, saturation: Float
    ): IntArray

    @JvmStatic external fun processProEnhance(
        pixels: IntArray, width: Int, height: Int,
        brightness: Float, contrast: Float, saturation: Float,
        vibrance: Float, warmth: Float, shadows: Float,
        highlights: Float, denoise: Float, crispAmount: Float
    ): IntArray

    @JvmStatic external fun analyzeFrameMetrics(
        pixels: IntArray, width: Int, height: Int
    ): FloatArray?

    @JvmStatic external fun combineFrameScore(
        faceTenengrad: Double, globalTenengrad: Double,
        hasFace: Boolean, portraitHero: Boolean, eyesOpen: Float, smile: Float
    ): Double

    @JvmStatic external fun selectPeaks(
        timestampsMs: LongArray, scores: DoubleArray, minGapMs: Long, maxPeaks: Int
    ): IntArray

    @JvmStatic external fun selectUniquePeaks(
        timestampsMs: LongArray, scores: DoubleArray, dhashes: LongArray,
        minGapMs: Long, minHamming: Int, maxPeaks: Int
    ): IntArray

    @JvmStatic external fun dHashFrom9x8(pixels: IntArray): Long

    @JvmStatic external fun hammingDistance(a: Long, b: Long): Int

    fun engineInfoSafe(): String =
        if (loaded) runCatching { engineInfo() }.getOrDefault("Rust core loaded") else "Kotlin fallback"

    fun computeTenengradSafe(
        pixels: IntArray, width: Int, height: Int,
        left: Int, top: Int, right: Int, bottom: Int
    ): Double {
        if (loaded) return computeTenengrad(pixels, width, height, left, top, right, bottom)
        if (width < 8 || height < 8 || pixels.size.toLong() < width.toLong() * height) return 0.0
        val l = left.coerceIn(2, width - 5)
        val t = top.coerceIn(2, height - 5)
        val r = right.coerceIn(l + 2, width - 2)
        val b = bottom.coerceIn(t + 2, height - 2)
        val step = max(1, min(r - l, b - t) / 90)
        fun luma(x: Int, y: Int): Int {
            val px = pixels[y * width + x]
            return (77 * ((px shr 16) and 0xFF) + 150 * ((px shr 8) and 0xFF) + 29 * (px and 0xFF)) shr 8
        }
        var sumSq = 0.0
        var count = 0L
        var y = t + step
        while (y < b - step) {
            var x = l + step
            while (x < r - step) {
                val tl = luma(x - step, y - step); val tc = luma(x, y - step); val tr = luma(x + step, y - step)
                val ml = luma(x - step, y); val mr = luma(x + step, y)
                val bl = luma(x - step, y + step); val bc = luma(x, y + step); val br = luma(x + step, y + step)
                val gx = (-tl + tr - 2 * ml + 2 * mr - bl + br).toDouble()
                val gy = (-tl - 2 * tc - tr + bl + 2 * bc + br).toDouble()
                sumSq += gx * gx + gy * gy
                count++
                x += step
            }
            y += step
        }
        return if (count == 0L) 0.0 else sumSq / count
    }

    fun computeMeanMotionDiffSafe(a: IntArray, b: IntArray, width: Int, height: Int): Float {
        if (loaded) return computeMeanMotionDiff(a, b, width, height)
        if (width <= 0 || height <= 0 || a.size.toLong() < width.toLong() * height || b.size.toLong() < width.toLong() * height) return 0f
        val stepX = max(1, width / 24)
        val stepY = max(1, height / 24)
        var sum = 0L
        var count = 0L
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val p1 = a[y * width + x]; val p2 = b[y * width + x]
                val l1 = (77 * ((p1 shr 16) and 0xFF) + 150 * ((p1 shr 8) and 0xFF) + 29 * (p1 and 0xFF)) shr 8
                val l2 = (77 * ((p2 shr 16) and 0xFF) + 150 * ((p2 shr 8) and 0xFF) + 29 * (p2 and 0xFF)) shr 8
                sum += abs(l1 - l2)
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count == 0L) 0f else sum.toFloat() / count
    }

    fun processToneAndCrispSafe(
        pixels: IntArray, width: Int, height: Int,
        brightness: Float, contrast: Float, crispAmount: Float, saturation: Float
    ): IntArray =
        if (loaded) processToneAndCrisp(pixels, width, height, brightness, contrast, crispAmount, saturation)
        else pixels

    fun processProEnhanceSafe(
        pixels: IntArray, width: Int, height: Int, params: EnhanceParams
    ): IntArray {
        if (params.isNeutral) return pixels
        if (loaded) {
            return runCatching {
                processProEnhance(
                    pixels, width, height,
                    params.brightness, params.contrast, params.saturation,
                    params.vibrance, params.warmth, params.shadows,
                    params.highlights, params.denoise, params.crisp
                ).takeIf { it.size == pixels.size } ?: pixels
            }.getOrDefault(pixels)
        }
        return pixels
    }

    fun analyzeFrameMetricsSafe(pixels: IntArray, width: Int, height: Int): FrameMetrics? {
        if (width < 4 || height < 4 || pixels.size.toLong() < width.toLong() * height) return null
        if (loaded) {
            val arr = runCatching { analyzeFrameMetrics(pixels, width, height) }.getOrNull()
            if (arr != null && arr.size >= 8) {
                return FrameMetrics(
                    meanLuma = arr[0], shadowClip = arr[1], highlightClip = arr[2], noiseEst = arr[3],
                    suggestedBrightness = arr[4], suggestedContrast = arr[5],
                    suggestedShadows = arr[6], suggestedHighlights = arr[7]
                )
            }
        }
        return null
    }

    fun computeDHash9x8FromFrame(pixels: IntArray, width: Int, height: Int): Long {
        if (width < 9 || height < 8 || pixels.size.toLong() < width.toLong() * height) return 0L
        val sample = IntArray(72)
        for (sy in 0 until 8) {
            val y = ((sy + 0.5f) * height / 8f).toInt().coerceIn(0, height - 1)
            for (sx in 0 until 9) {
                val x = ((sx + 0.5f) * width / 9f).toInt().coerceIn(0, width - 1)
                sample[sy * 9 + sx] = pixels[y * width + x]
            }
        }
        return if (loaded) runCatching { dHashFrom9x8(sample) }.getOrDefault(0L) else dHash9x8Jvm(sample)
    }

    internal fun dHash9x8Jvm(pixels: IntArray): Long {
        var h = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val p1 = pixels[y * 9 + x]; val p2 = pixels[y * 9 + x + 1]
                val l1 = (77 * ((p1 shr 16) and 0xFF) + 150 * ((p1 shr 8) and 0xFF) + 29 * (p1 and 0xFF)) shr 8
                val l2 = (77 * ((p2 shr 16) and 0xFF) + 150 * ((p2 shr 8) and 0xFF) + 29 * (p2 and 0xFF)) shr 8
                if (l1 > l2) h = h or (1L shl bit)
                bit++
            }
        }
        return h
    }

    fun combineFrameScoreSafe(
        faceTenengrad: Double, globalTenengrad: Double,
        hasFace: Boolean, portraitHero: Boolean, eyesOpen: Float, smile: Float
    ): Double {
        if (loaded) return combineFrameScore(faceTenengrad, globalTenengrad, hasFace, portraitHero, eyesOpen, smile)
        if (!hasFace) return globalTenengrad * 0.4
        val raw = 0.80 * faceTenengrad + 0.20 * globalTenengrad
        return if (portraitHero) {
            raw * (0.45f + 0.55f * eyesOpen.coerceIn(0f, 1f)) * (0.75f + 0.25f * smile.coerceIn(0f, 1f))
        } else raw
    }

    fun selectPeaksSafe(
        timestampsMs: LongArray, scores: DoubleArray, minGapMs: Long, maxPeaks: Int
    ): IntArray {
        if (loaded) return selectPeaks(timestampsMs, scores, minGapMs, maxPeaks)
        if (maxPeaks <= 0) return IntArray(0)
        val n = min(timestampsMs.size, scores.size)
        val order = (0 until n).sortedByDescending { scores[it] }
        val picked = mutableListOf<Int>()
        for (idx in order) {
            val ts = timestampsMs[idx]
            if (picked.none { abs(timestampsMs[it] - ts) < minGapMs }) {
                picked.add(idx)
                if (picked.size >= maxPeaks) break
            }
        }
        return picked.sortedBy { timestampsMs[it] }.toIntArray()
    }

    fun selectUniquePeaksSafe(
        timestampsMs: LongArray, scores: DoubleArray, dhashes: LongArray,
        minGapMs: Long, minHamming: Int, maxPeaks: Int
    ): IntArray {
        if (loaded) {
            return runCatching {
                selectUniquePeaks(timestampsMs, scores, dhashes, minGapMs, minHamming, maxPeaks)
            }.getOrElse { selectPeaksSafe(timestampsMs, scores, minGapMs, maxPeaks) }
        }
        if (maxPeaks <= 0) return IntArray(0)
        val n = min(timestampsMs.size, min(scores.size, dhashes.size))
        val order = (0 until n).sortedByDescending { scores[it] }
        val picked = mutableListOf<Int>()
        for (idx in order) {
            val ts = timestampsMs[idx]
            val dh = dhashes[idx]
            if (picked.any { abs(timestampsMs[it] - ts) < minGapMs }) continue
            if (minHamming > 0 && picked.any { java.lang.Long.bitCount(dhashes[it] xor dh) < minHamming }) continue
            picked.add(idx)
            if (picked.size >= maxPeaks) break
        }
        return picked.sortedBy { timestampsMs[it] }.toIntArray()
    }
}
