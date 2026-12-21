package com.darkmodestudio.framedial.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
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
    val hasFace: Boolean
)

class FrameSharpnessScanner(private val context: Context) {

    @Volatile
    private var isClosed = false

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

    suspend fun scanQuickPeaks(
        uri: Uri,
        meta: VideoMeta,
        mode: ScanMode,
        rangeStartMs: Long = 0L,
        rangeEndMs: Long = meta.durationMs,
        maxSamples: Int = 36,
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
                            candidates.add(scoreBitmap(bmp, tsMs, meta.fps, mode))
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

        val minGapMs = max(800L, span / 10L)
        val sorted = candidates.sortedByDescending { it.sharpnessScore }
        val picked = mutableListOf<PeakFrame>()
        for (c in sorted) {
            if (picked.none { abs(it.timestampMs - c.timestampMs) < minGapMs }) {
                picked.add(c)
                if (picked.size >= 8) break
            }
        }
        picked.sortedBy { it.timestampMs }
    }

    /**
     * Stillness Pause + Sharpness Pinpoint (+/- 0.9s) using MediaMetadataRetriever.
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
        var prevBmp: Bitmap? = null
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
                        val scored = scoreBitmap(bmp, t, meta.fps, mode)
                        val prev = prevBmp
                        if (prev == null) {
                            firstScored = scored
                        } else {
                            val motion = computeMeanMotionDiff(prev, bmp)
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
                            runCatching { prev.recycle() }
                        }
                        prevBmp = bmp
                    }
                }
                t += stepMs
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            prevBmp?.let { runCatching { it.recycle() } }
            runCatching { mmr.release() }
        }
        best ?: firstScored
    }

    private fun computeMeanMotionDiff(a: Bitmap, b: Bitmap): Float {
        if (a.isRecycled || b.isRecycled || a.width != b.width || a.height != b.height) return 0f
        val stepX = max(1, a.width / 24)
        val stepY = max(1, a.height / 24)
        var sum = 0L
        var count = 0L
        var y = 0
        while (y < a.height) {
            var x = 0
            while (x < a.width) {
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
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
     * Single-decoder batch export using MediaMetadataRetriever.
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

    private fun processBitmapToneAndCrisp(
        input: Bitmap,
        brightness: Float,
        contrast: Float,
        crispAmount: Float,
        saturation: Float = 1f
    ): Bitmap {
        var bmp = input

        val hasTone = abs(brightness) > 0.01f || abs(contrast - 1f) > 0.01f || abs(saturation - 1f) > 0.01f
        if (hasTone) {
            val toned = runCatching {
                Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            if (toned != null) {
                val canvas = Canvas(toned)
                val translate = (-0.5f * contrast + 0.5f + brightness) * 255f
                val toneCm = ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                if (abs(saturation - 1f) > 0.01f) {
                    val satCm = ColorMatrix().apply { setSaturation(saturation) }
                    satCm.postConcat(toneCm)
                    toneCm.set(satCm)
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(toneCm)
                }
                canvas.drawBitmap(bmp, 0f, 0f, paint)
                runCatching { bmp.recycle() }
                bmp = toned
            }
        }

        if (crispAmount <= 0.05f || bmp.width < 4 || bmp.height < 4) return bmp

        val w = bmp.width
        val h = bmp.height
        val src = if (bmp.isMutable) {
            bmp
        } else {
            val mut = runCatching { bmp.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()
            if (mut != null) {
                runCatching { bmp.recycle() }
                mut
            } else {
                return bmp
            }
        }

        // Low-memory row-by-row luminance-only unsharp mask (O(w) RAM)
        var prevRow = IntArray(w)
        var currRow = IntArray(w)
        var nextRow = IntArray(w)
        val outRow = IntArray(w)

        src.getPixels(prevRow, 0, w, 0, 0, w, 1)
        src.getPixels(currRow, 0, w, 0, 1, w, 1)
        src.getPixels(nextRow, 0, w, 0, 2, w, 1)

        val amount = crispAmount * 0.85f
        val threshold = 5

        for (y in 1 until h - 1) {
            outRow[0] = currRow[0]
            outRow[w - 1] = currRow[w - 1]
            for (x in 1 until w - 1) {
                val c = currRow[x]
                val u = prevRow[x]
                val d = nextRow[x]
                val l = currRow[x - 1]
                val r = currRow[x + 1]

                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF
                val cLuma = (cr * 77 + cg * 150 + cb * 29) shr 8

                val uLuma = (((u shr 16) and 0xFF) * 77 + ((u shr 8) and 0xFF) * 150 + (u and 0xFF) * 29) shr 8
                val dLuma = (((d shr 16) and 0xFF) * 77 + ((d shr 8) and 0xFF) * 150 + (d and 0xFF) * 29) shr 8
                val lLuma = (((l shr 16) and 0xFF) * 77 + ((l shr 8) and 0xFF) * 150 + (l and 0xFF) * 29) shr 8
                val rLuma = (((r shr 16) and 0xFF) * 77 + ((r shr 8) and 0xFF) * 150 + (r and 0xFF) * 29) shr 8

                val diffL = cLuma - ((uLuma + dLuma + lLuma + rLuma) shr 2)
                if (abs(diffL) > threshold) {
                    val delta = (diffL * amount).toInt()
                    val outR = (cr + delta).coerceIn(0, 255)
                    val outG = (cg + delta).coerceIn(0, 255)
                    val outB = (cb + delta).coerceIn(0, 255)
                    outRow[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                } else {
                    outRow[x] = c
                }
            }
            src.setPixels(outRow, 0, w, 0, y, w, 1)
            if (y + 2 < h) {
                val tmp = prevRow
                prevRow = currRow
                currRow = nextRow
                nextRow = tmp
                src.getPixels(nextRow, 0, w, 0, y + 2, w, 1)
            }
        }

        return src
    }

    private suspend fun scoreBitmap(
        bitmap: Bitmap,
        timestampMs: Long,
        fps: Float,
        mode: ScanMode
    ): PeakFrame {
        val globalTenengrad = computeTenengrad(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
        val frameIdx = ((timestampMs / 1000f) * fps.coerceAtLeast(1f)).toInt()
        if (isClosed) return PeakFrame(timestampMs, frameIdx, globalTenengrad * 0.4, false)

        val faces = runCatching {
            faceDetector.process(InputImage.fromBitmap(bitmap, 0)).await()
        }.getOrElse { emptyList() }

        if (faces.isEmpty()) {
            return PeakFrame(timestampMs, frameIdx, globalTenengrad * 0.4, false)
        }

        val primary = faces.maxBy { it.boundingBox.width() * it.boundingBox.height() }
        val faceTenengrad = computeTenengrad(bitmap, primary.boundingBox)
        val raw = 0.80 * faceTenengrad + 0.20 * globalTenengrad

        val eyesOpen = ((primary.leftEyeOpenProbability ?: 0.5f) + (primary.rightEyeOpenProbability ?: 0.5f)) / 2f
        val smile = primary.smilingProbability ?: 0f
        val finalScore = if (mode == ScanMode.PORTRAIT_HERO) {
            raw * (0.45f + 0.55f * eyesOpen) * (0.75f + 0.25f * smile)
        } else {
            raw
        }
        return PeakFrame(timestampMs, frameIdx, finalScore, true)
    }

    private fun computeTenengrad(bitmap: Bitmap, box: Rect): Double {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return 0.0
        val left = box.left.coerceIn(2, bitmap.width - 5)
        val top = box.top.coerceIn(2, bitmap.height - 5)
        val right = box.right.coerceIn(left + 2, bitmap.width - 2)
        val bottom = box.bottom.coerceIn(top + 2, bitmap.height - 2)
        val step = max(1, min(right - left, bottom - top) / 90)

        fun luma(x: Int, y: Int): Int {
            val px = bitmap.getPixel(x, y)
            return (77 * ((px shr 16) and 0xFF) + 150 * ((px shr 8) and 0xFF) + 29 * (px and 0xFF)) shr 8
        }

        var sumSq = 0.0
        var count = 0L
        var y = top + step
        while (y < bottom - step) {
            var x = left + step
            while (x < right - step) {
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
                sumSq += (gx * gx + gy * gy)
                count++
                x += step
            }
            y += step
        }
        return if (count == 0L) 0.0 else sumSq / count
    }

    fun close() {
        isClosed = true
        runCatching { faceDetector.close() }
    }
}
