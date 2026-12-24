package com.darkmodestudio.framedial.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class ScanMode { PURE_SHARPNESS, PORTRAIT_HERO }

data class VideoMeta(
    val durationMs: Long,
    val fps: Float,
    val width: Int,
    val height: Int,
    val dateTakenMs: Long? = null
)

data class PeakFrame(
    val timestampMs: Long,
    val frameIndex: Int,
    val sharpnessScore: Double,
    val hasFace: Boolean,
    val dHash: Long = 0L
)

class FrameSharpnessScanner(private val context: Context) {

    @Volatile
    private var isClosed = false

    val nativeEngineInfo: String
        get() = FrameDialNative.engineInfoSafe()

    private val faceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.12f)
            .build()
        FaceDetection.getClient(options)
    }

    fun readMetadata(uri: Uri): VideoMeta {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1280
            val fps = extractVideoFps(uri)
                ?: mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                    ?.takeIf { it in 1f..240f }
                ?: 30f
            val dateStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            val dateMs = parseMediaDate(dateStr)
            VideoMeta(dur, fps, w, h, dateMs)
        } catch (_: Throwable) {
            VideoMeta(0L, 30f, 720, 1280, null)
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun extractVideoFps(uri: Uri): Float? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    val floatFps = runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                    if (floatFps != null && floatFps in 1f..240f) return floatFps
                    val intFps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull()
                    if (intFps != null && intFps in 1f..240f) return intFps
                }
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun parseMediaDate(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val patterns = listOf("yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyyMMdd'T'HHmmss")
        for (p in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun ensureSoftwareArgb8888(bitmap: Bitmap): Bitmap? {
        if (bitmap.isRecycled) return null
        if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        runCatching { bitmap.recycle() }
        return copy
    }

    private fun retrieveScaledFrame(mmr: MediaMetadataRetriever, tsMs: Long, option: Int, maxDim: Int): Bitmap? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(tsMs * 1000L, option, maxDim, maxDim)
            } else {
                mmr.getFrameAtTime(tsMs * 1000L, option)
            }
        }.getOrNull()
    }

    private var cachedPreviewKey: Pair<String, Long>? = null
    private var cachedPreviewPixels: IntArray? = null
    private var cachedPreviewW: Int = 0
    private var cachedPreviewH: Int = 0

    suspend fun scanQuickPeaks(
        uri: Uri,
        meta: VideoMeta,
        mode: ScanMode,
        rangeStartMs: Long = 0L,
        rangeEndMs: Long = meta.durationMs,
        maxSamples: Int = 36,
        maxPeaks: Int = 8,
        uniquePeaksOnly: Boolean = true,
        exposureAware: Boolean = true,
        onProgress: (Float) -> Unit
    ): List<PeakFrame> = withContext(Dispatchers.Default) {
        val start = rangeStartMs.coerceIn(0L, meta.durationMs.coerceAtLeast(0L))
        val end = rangeEndMs.coerceIn(start, meta.durationMs.coerceAtLeast(start))
        val span = end - start
        if (span <= 0L || isClosed) return@withContext emptyList()

        val sampleCount = min(maxSamples, max(8, (span / 400L).toInt()))
        val stepMs = max(1L, span / sampleCount)
        val candidates = mutableListOf<PeakFrame>()

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            for (i in 0 until sampleCount) {
                coroutineContext.ensureActive()
                if (isClosed) break
                val tsMs = (start + i * stepMs + stepMs / 2).coerceIn(start, end)
                val rawBmp = retrieveScaledFrame(mmr, tsMs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480)
                if (rawBmp != null) {
                    val bmp = ensureSoftwareArgb8888(rawBmp)
                    if (bmp != null) {
                        try {
                            val w = bmp.width
                            val h = bmp.height
                            val px = IntArray(w * h)
                            bmp.getPixels(px, 0, w, 0, 0, w, h)
                            var scored = scoreBitmapWithPixels(bmp, px, w, h, tsMs, meta.fps, mode)
                            val dh = FrameDialNative.computeDHash9x8FromFrame(px, w, h)
                            if (exposureAware) {
                                val m = FrameDialNative.analyzeFrameMetricsSafe(px, w, h)
                                if (m != null) {
                                    // Gently penalize severely clipped/underexposed frames so clean sharp frames win
                                    val clipPenalty = (m.shadowClip + m.highlightClip).coerceIn(0f, 0.85f)
                                    val expFactor = (1.0 - clipPenalty * 0.55).coerceAtLeast(0.45)
                                    scored = scored.copy(sharpnessScore = scored.sharpnessScore * expFactor)
                                }
                            }
                            candidates.add(scored.copy(dHash = dh))
                        } finally {
                            runCatching { bmp.recycle() }
                        }
                    }
                }
                val p = (i + 1).toFloat() / sampleCount
                withContext(Dispatchers.Main) {
                    onProgress(p)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }

        if (candidates.isEmpty()) return@withContext emptyList()
        val targetPeaks = maxPeaks.coerceIn(1, 20)
        val minGapMs = max(600L, span / (targetPeaks * 2L).coerceAtLeast(8L))
        val tsArr = LongArray(candidates.size) { candidates[it].timestampMs }
        val scoreArr = DoubleArray(candidates.size) { candidates[it].sharpnessScore }
        val selectedIndices = if (uniquePeaksOnly) {
            val hashArr = LongArray(candidates.size) { candidates[it].dHash }
            FrameDialNative.selectUniquePeaksSafe(tsArr, scoreArr, hashArr, minGapMs, 6, targetPeaks)
        } else {
            FrameDialNative.selectPeaksSafe(tsArr, scoreArr, minGapMs, targetPeaks)
        }
        selectedIndices.map { candidates[it] }
    }

    /**
     * Stillness Pause + Sharpness Pinpoint (+/- 0.9s) backed by Rust motion diffing & Tenengrad.
     */
    suspend fun findBestInLocalWindow(
        uri: Uri,
        centerMs: Long,
        meta: VideoMeta,
        mode: ScanMode
    ): PeakFrame? = withContext(Dispatchers.Default) {
        if (meta.durationMs <= 0L || isClosed) return@withContext null
        val startMs = (centerMs - 900L).coerceAtLeast(0L)
        val endMs = (centerMs + 900L).coerceAtMost(meta.durationMs)
        val stepMs = (1000f / meta.fps.coerceAtLeast(1f) * 2f).toLong().coerceAtLeast(60L)

        var best: PeakFrame? = null
        var prevPixels: IntArray? = null
        var prevW = 0
        var prevH = 0
        var firstScored: PeakFrame? = null
        var appliedFirstMotion = false

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            var t = startMs
            while (t <= endMs) {
                coroutineContext.ensureActive()
                if (isClosed) break
                val rawBmp = retrieveScaledFrame(mmr, t, MediaMetadataRetriever.OPTION_CLOSEST, 480)
                if (rawBmp != null) {
                    val bmp = ensureSoftwareArgb8888(rawBmp)
                    if (bmp != null) {
                        try {
                            val w = bmp.width
                            val h = bmp.height
                            val currPixels = IntArray(w * h)
                            bmp.getPixels(currPixels, 0, w, 0, 0, w, h)

                            val scored = scoreBitmapWithPixels(bmp, currPixels, w, h, t, meta.fps, mode)
                            val prev = prevPixels
                            if (prev == null) {
                                firstScored = scored
                            } else {
                                val motion = if (prevW == w && prevH == h) {
                                    FrameDialNative.computeMeanMotionDiffSafe(prev, currPixels, w, h)
                                } else {
                                    0f
                                }
                                val stillnessWeight = 1.0 / (1.0 + motion * 0.08)
                                if (!appliedFirstMotion) {
                                    appliedFirstMotion = true
                                    val fs = firstScored
                                    if (fs != null) {
                                        val firstAdjusted = fs.copy(sharpnessScore = fs.sharpnessScore * stillnessWeight)
                                        val curBest = best
                                        if (curBest == null || firstAdjusted.sharpnessScore > curBest.sharpnessScore) {
                                            best = firstAdjusted
                                        }
                                    }
                                }
                                val adjusted = scored.copy(sharpnessScore = scored.sharpnessScore * stillnessWeight)
                                val curBest = best
                                if (curBest == null || adjusted.sharpnessScore > curBest.sharpnessScore) {
                                    best = adjusted
                                }
                            }
                            prevPixels = currPixels
                            prevW = w
                            prevH = h
                        } finally {
                            runCatching { bmp.recycle() }
                        }
                    }
                }
                t += stepMs
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }
        best ?: firstScored
    }

    private suspend fun extractFrame(uri: Uri, timestampMs: Long, maxHeight: Int? = null): Bitmap? =
        withContext(Dispatchers.Default) {
            if (isClosed) return@withContext null
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                val raw = if (maxHeight != null) {
                    retrieveScaledFrame(mmr, timestampMs, MediaMetadataRetriever.OPTION_CLOSEST, maxHeight)
                } else {
                    runCatching {
                        mmr.getFrameAtTime(timestampMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    }.getOrNull()
                }
                raw?.let { ensureSoftwareArgb8888(it) }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { mmr.release() }
            }
        }

    suspend fun extractFullResFrame(uri: Uri, timestampMs: Long): Bitmap? =
        extractFrame(uri, timestampMs, maxHeight = null)

    suspend fun extractProcessedFrame(
        uri: Uri,
        timestampMs: Long,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float = 1f
    ): Bitmap? {
        val raw = extractFullResFrame(uri, timestampMs) ?: return null
        return withContext(Dispatchers.Default) {
            processBitmapToneAndCrisp(raw, brightness, contrast, crispAmount, saturation)
        }
    }

    /**
     * Single-decoder batch export using MediaMetadataRetriever + Rust fused tone/unsharp pipeline.
     */
    suspend fun extractProcessedFramesBatch(
        uri: Uri,
        timestampsMs: List<Long>,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float = 1f,
        onEach: suspend (index: Int, bitmap: Bitmap) -> Unit
    ) {
        if (timestampsMs.isEmpty() || isClosed) return
        withContext(Dispatchers.Default) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                for ((idx, tsMs) in timestampsMs.withIndex()) {
                    coroutineContext.ensureActive()
                    if (isClosed) break
                    val rawBmp = runCatching {
                        mmr.getFrameAtTime(tsMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    }.getOrNull() ?: continue
                    val sw = ensureSoftwareArgb8888(rawBmp) ?: continue
                    val processed = processBitmapToneAndCrisp(sw, brightness, contrast, crispAmount, saturation)
                    withContext(Dispatchers.Main) {
                        onEach(idx, processed)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                runCatching { mmr.release() }
            }
        }
    }

    suspend fun extractPreviewProcessedFrame(
        uri: Uri,
        timestampMs: Long,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float = 1f
    ): Bitmap? {
        val raw = extractFrame(uri, timestampMs, maxHeight = 720) ?: return null
        return withContext(Dispatchers.Default) {
            processBitmapToneAndCrisp(raw, brightness, contrast, crispAmount, saturation)
        }
    }

    suspend fun analyzeAutoEnhance(uri: Uri, timestampMs: Long): EnhanceParams? = withContext(Dispatchers.Default) {
        val key = uri.toString() to timestampMs
        val cachedPx = cachedPreviewPixels
        val metrics = if (cachedPreviewKey == key && cachedPx != null && cachedPreviewW > 0 && cachedPreviewH > 0) {
            FrameDialNative.analyzeFrameMetricsSafe(cachedPx, cachedPreviewW, cachedPreviewH)
        } else {
            val raw = extractFrame(uri, timestampMs, maxHeight = 480) ?: return@withContext null
            try {
                val w = raw.width; val h = raw.height
                val px = IntArray(w * h)
                raw.getPixels(px, 0, w, 0, 0, w, h)
                FrameDialNative.analyzeFrameMetricsSafe(px, w, h)
            } finally {
                runCatching { raw.recycle() }
            }
        } ?: return@withContext null
        EnhanceParams(
            brightness = metrics.suggestedBrightness,
            contrast = metrics.suggestedContrast,
            saturation = 1.0f,
            vibrance = 0.16f,
            warmth = 0f,
            shadows = metrics.suggestedShadows,
            highlights = metrics.suggestedHighlights,
            denoise = (metrics.noiseEst * 0.45f).coerceIn(0f, 0.5f),
            crisp = (0.28f - metrics.noiseEst * 0.12f).coerceIn(0.12f, 0.35f)
        )
    }

    suspend fun extractProPreviewFrame(
        uri: Uri,
        timestampMs: Long,
        params: EnhanceParams
    ): Bitmap? = withContext(Dispatchers.Default) {
        val key = uri.toString() to timestampMs
        var px = cachedPreviewPixels
        var w = cachedPreviewW
        var h = cachedPreviewH
        if (cachedPreviewKey != key || px == null || w <= 0 || h <= 0) {
            val raw = extractFrame(uri, timestampMs, maxHeight = 720) ?: return@withContext null
            try {
                w = raw.width
                h = raw.height
                px = IntArray(w * h)
                raw.getPixels(px, 0, w, 0, 0, w, h)
                cachedPreviewKey = key
                cachedPreviewW = w
                cachedPreviewH = h
                cachedPreviewPixels = px
            } finally {
                runCatching { raw.recycle() }
            }
        }
        val outPixels = FrameDialNative.processProEnhanceSafe(px, w, h, params)
        val outBmp = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return@withContext null
        outBmp.setPixels(outPixels, 0, w, 0, 0, w, h)
        outBmp
    }

    suspend fun extractProProcessedFrame(
        uri: Uri,
        timestampMs: Long,
        params: EnhanceParams,
        maxLongSide: Int = 0
    ): Bitmap? {
        val raw = extractFullResFrame(uri, timestampMs) ?: return null
        return withContext(Dispatchers.Default) {
            val scaled = scaleBitmapIfNeeded(raw, maxLongSide)
            processBitmapProEnhance(scaled, params)
        }
    }

    suspend fun extractProProcessedFramesBatch(
        uri: Uri,
        timestampsMs: List<Long>,
        params: EnhanceParams,
        maxLongSide: Int = 0,
        onEach: suspend (index: Int, bitmap: Bitmap) -> Unit
    ) {
        if (timestampsMs.isEmpty() || isClosed) return
        withContext(Dispatchers.Default) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                for ((idx, tsMs) in timestampsMs.withIndex()) {
                    coroutineContext.ensureActive()
                    if (isClosed) break
                    val rawBmp = runCatching {
                        mmr.getFrameAtTime(tsMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    }.getOrNull() ?: continue
                    val sw = ensureSoftwareArgb8888(rawBmp) ?: continue
                    val scaled = scaleBitmapIfNeeded(sw, maxLongSide)
                    val processed = processBitmapProEnhance(scaled, params)
                    withContext(Dispatchers.Main) {
                        onEach(idx, processed)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                runCatching { mmr.release() }
            }
        }
    }

    private fun scaleBitmapIfNeeded(input: Bitmap, maxLongSide: Int): Bitmap {
        if (maxLongSide <= 0) return input
        val longest = max(input.width, input.height)
        if (longest <= maxLongSide) return input
        val ratio = maxLongSide.toFloat() / longest.toFloat()
        val nw = (input.width * ratio).toInt().coerceAtLeast(1)
        val nh = (input.height * ratio).toInt().coerceAtLeast(1)
        val scaled = runCatching { Bitmap.createScaledBitmap(input, nw, nh, true) }.getOrNull() ?: return input
        if (scaled !== input) runCatching { input.recycle() }
        return scaled
    }

    private fun processBitmapProEnhance(input: Bitmap, params: EnhanceParams): Bitmap {
        if (params.isNeutral) return input
        val w = input.width
        val h = input.height
        val pixels = IntArray(w * h)
        input.getPixels(pixels, 0, w, 0, 0, w, h)
        val outPixels = FrameDialNative.processProEnhanceSafe(pixels, w, h, params)
        val target = if (input.isMutable && input.config == Bitmap.Config.ARGB_8888) {
            input
        } else {
            val fresh = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return input
            runCatching { input.recycle() }
            fresh
        }
        target.setPixels(outPixels, 0, w, 0, 0, w, h)
        return target
    }

    fun clearPreviewCache() {
        cachedPreviewKey = null
        cachedPreviewPixels = null
        cachedPreviewW = 0
        cachedPreviewH = 0
    }

    private fun processBitmapToneAndCrisp(
        input: Bitmap,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float = 1f
    ): Bitmap {
        val hasTone = abs(brightness) > 0.01f || abs(contrast - 1f) > 0.01f || abs(saturation - 1f) > 0.01f
        val hasCrisp = crispAmount > 0.05f && input.width >= 4 && input.height >= 4
        if (!hasTone && !hasCrisp) return input

        val w = input.width
        val h = input.height
        val pixels = IntArray(w * h)
        input.getPixels(pixels, 0, w, 0, 0, w, h)

        val outPixels = FrameDialNative.processToneAndCrispSafe(
            pixels, w, h, brightness, contrast, crispAmount, saturation
        )

        val mutableTarget = if (input.isMutable && input.config == Bitmap.Config.ARGB_8888) {
            input
        } else {
            val fresh = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (fresh != null) {
                runCatching { input.recycle() }
                fresh
            } else {
                return input
            }
        }
        mutableTarget.setPixels(outPixels, 0, w, 0, 0, w, h)
        return mutableTarget
    }

    private suspend fun scoreBitmap(
        bitmap: Bitmap,
        timestampMs: Long,
        fps: Float,
        mode: ScanMode
    ): PeakFrame {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return scoreBitmapWithPixels(bitmap, pixels, w, h, timestampMs, fps, mode)
    }

    private suspend fun scoreBitmapWithPixels(
        bitmap: Bitmap,
        pixels: IntArray,
        w: Int,
        h: Int,
        timestampMs: Long,
        fps: Float,
        mode: ScanMode
    ): PeakFrame {
        val globalTenengrad = FrameDialNative.computeTenengradSafe(pixels, w, h, 0, 0, w, h)
        val frameIdx = ((timestampMs / 1000f) * fps.coerceAtLeast(1f)).toInt()
        if (isClosed) {
            return PeakFrame(
                timestampMs,
                frameIdx,
                FrameDialNative.combineFrameScoreSafe(0.0, globalTenengrad, false, mode == ScanMode.PORTRAIT_HERO, 0.5f, 0f),
                false
            )
        }

        val faces = runCatching {
            faceDetector.process(InputImage.fromBitmap(bitmap, 0)).await()
        }.getOrElse { emptyList() }

        if (faces.isEmpty()) {
            return PeakFrame(
                timestampMs,
                frameIdx,
                FrameDialNative.combineFrameScoreSafe(0.0, globalTenengrad, false, mode == ScanMode.PORTRAIT_HERO, 0.5f, 0f),
                false
            )
        }

        val primary = faces.maxBy { it.boundingBox.width() * it.boundingBox.height() }
        val box: Rect = primary.boundingBox
        val faceTenengrad = FrameDialNative.computeTenengradSafe(
            pixels, w, h, box.left, box.top, box.right, box.bottom
        )

        val eyesOpen = ((primary.leftEyeOpenProbability ?: 0.5f) + (primary.rightEyeOpenProbability ?: 0.5f)) / 2f
        val smile = primary.smilingProbability ?: 0f
        val finalScore = FrameDialNative.combineFrameScoreSafe(
            faceTenengrad,
            globalTenengrad,
            hasFace = true,
            portraitHero = mode == ScanMode.PORTRAIT_HERO,
            eyesOpen = eyesOpen,
            smile = smile
        )
        return PeakFrame(timestampMs, frameIdx, finalScore, true)
    }

    fun close() {
        isClosed = true
        runCatching { faceDetector.close() }
    }
}
