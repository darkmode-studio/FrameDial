package com.darkmodestudio.framedial.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * JNI bridge to the Rust native imaging & scoring core (`libframedial_core.so`).
 * All heavy pixel math runs in parallel via `rayon` with fat LTO on arm64-v8a.
 * Safe Kotlin fallbacks are provided only if the native library is unavailable
 * (for example in host JVM unit tests).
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

    @JvmStatic
    external fun engineInfo(): String

    @JvmStatic
    external fun computeTenengrad(
        pixels: IntArray,
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Double

    @JvmStatic
    external fun computeMeanMotionDiff(
        a: IntArray,
        b: IntArray,
        width: Int,
        height: Int
    ): Float

    @JvmStatic
    external fun processToneAndCrisp(
        pixels: IntArray,
        width: Int,
        height: Int,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float
    ): IntArray

    @JvmStatic
    external fun combineFrameScore(
        faceTenengrad: Double,
        globalTenengrad: Double,
        hasFace: Boolean,
        portraitHero: Boolean,
        eyesOpen: Float,
        smile: Float
    ): Double

    @JvmStatic
    external fun selectPeaks(
        timestampsMs: LongArray,
        scores: DoubleArray,
        minGapMs: Long,
        maxPeaks: Int
    ): IntArray

    @JvmStatic
    external fun dHashFrom9x8(pixels: IntArray): Long

    @JvmStatic
    external fun hammingDistance(a: Long, b: Long): Int

    fun engineInfoSafe(): String =
        if (loaded) runCatching { engineInfo() }.getOrDefault("Rust core loaded") else "Kotlin fallback"

    fun computeTenengradSafe(
        pixels: IntArray,
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Double {
        if (loaded) {
            return computeTenengrad(pixels, width, height, left, top, right, bottom)
        }
        if (width < 8 || height < 8 || pixels.size < width * height) return 0.0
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
                val tl = luma(x - step, y - step)
                val tc = luma(x, y - step)
                val tr = luma(x + step, y - step)
                val ml = luma(x - step, y)
                val mr = luma(x + step, y)
                val bl = luma(x - step, y + step)
                val bc = luma(x, y + step)
                val br = luma(x + step, y + step)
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
        if (width <= 0 || height <= 0 || a.size < width * height || b.size < width * height) return 0f
        val stepX = max(1, width / 24)
        val stepY = max(1, height / 24)
        var sum = 0L
        var count = 0L
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val p1 = a[y * width + x]
                val p2 = b[y * width + x]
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
        pixels: IntArray,
        width: Int,
        height: Int,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float
    ): IntArray =
        if (loaded) {
            processToneAndCrisp(pixels, width, height, brightness, contrast, crispAmount, saturation)
        } else {
            pixels
        }

    fun combineFrameScoreSafe(
        faceTenengrad: Double,
        globalTenengrad: Double,
        hasFace: Boolean,
        portraitHero: Boolean,
        eyesOpen: Float,
        smile: Float
    ): Double {
        if (loaded) {
            return combineFrameScore(faceTenengrad, globalTenengrad, hasFace, portraitHero, eyesOpen, smile)
        }
        if (!hasFace) return globalTenengrad * 0.4
        val raw = 0.80 * faceTenengrad + 0.20 * globalTenengrad
        return if (portraitHero) {
            raw * (0.45f + 0.55f * eyesOpen.coerceIn(0f, 1f)) * (0.75f + 0.25f * smile.coerceIn(0f, 1f))
        } else {
            raw
        }
    }

    fun selectPeaksSafe(
        timestampsMs: LongArray,
        scores: DoubleArray,
        minGapMs: Long,
        maxPeaks: Int
    ): IntArray {
        if (loaded) return selectPeaks(timestampsMs, scores, minGapMs, maxPeaks)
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
}
