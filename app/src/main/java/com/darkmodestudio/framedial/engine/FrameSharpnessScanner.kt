package com.darkmodestudio.framedial.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.inspector.frame.FrameExtractor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.android.asCoroutineDispatcher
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

    private val extractorThread = HandlerThread("FrameDialExtractor").apply { start() }
    private val extractorDispatcher = Handler(extractorThread.looper).asCoroutineDispatcher("FrameDialExtractor")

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
            val fps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 30f
            val dateStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            val dateMs = parseMediaDate(dateStr)
            VideoMeta(dur, fps, w, h, dateMs)
        } catch (_: Throwable) {
            VideoMeta(0L, 30f, 720, 1280, null)
        } finally {
            runCatching { mmr.release() }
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

    @OptIn(UnstableApi::class)
    suspend fun scanQuickPeaks(
        uri: Uri,
        meta: VideoMeta,
        mode: ScanMode,
        rangeStartMs: Long = 0L,
        rangeEndMs: Long = meta.durationMs,
        maxSamples: Int = 40,
        onProgress: (Float) -> Unit
    ): List<PeakFrame> = withContext(extractorDispatcher) {
        val start = rangeStartMs.coerceIn(0L, meta.durationMs.coerceAtLeast(0L))
        val end = rangeEndMs.coerceIn(start, meta.durationMs.coerceAtLeast(start))
        val span = end - start
        if (span <= 0L) return@withContext emptyList()

        val sampleCount = min(maxSamples, max(8, (span / 350L).toInt()))
        val stepMs = span / sampleCount
        val candidates = mutableListOf<PeakFrame>()

        try {
            FrameExtractor.Builder(context, MediaItem.fromUri(uri))
                .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                .setMediaCodecSelector(MediaCodecSelector.DEFAULT)
                .setEffects(listOf(Presentation.createForHeight(360)))
                .build().use { extractor ->
                    for (i in 0 until sampleCount) {
                        coroutineContext.ensureActive()
                        val tsMs = (start + i * stepMs + stepMs / 2).coerceIn(start, end)
                        val bmp = runCatching { extractor.getFrame(tsMs).get().bitmap }.getOrNull()
                        if (bmp != null) {
                            candidates.add(scoreBitmap(bmp, tsMs, meta.fps, mode))
                            bmp.recycle()
                        }
                        onProgress((i + 1).toFloat() / sampleCount)
                    }
                }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                for (i in 0 until sampleCount) {
                    coroutineContext.ensureActive()
                    val tsMs = (start + i * stepMs + stepMs / 2).coerceIn(start, end)
                    val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        mmr.getScaledFrameAtTime(tsMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 360, 640)
                    } else {
                        mmr.getFrameAtTime(tsMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    if (bmp != null) {
                        candidates.add(scoreBitmap(bmp, tsMs, meta.fps, mode))
                        bmp.recycle()
                    }
                    onProgress((i + 1).toFloat() / sampleCount)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                runCatching { mmr.release() }
            }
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
     * Stillness Pause + Sharpness Pinpoint (+/- 1s):
     * Evaluates both Tenengrad sharpness AND inter-frame motion stillness
     * so it locks onto the crisp pause at the apex of a smile or turn.
     */
    @OptIn(UnstableApi::class)
    suspend fun findBestInLocalWindow(
        uri: Uri,
        centerMs: Long,
        meta: VideoMeta,
        mode: ScanMode
    ): PeakFrame? = withContext(extractorDispatcher) {
        if (meta.durationMs <= 0L) return@withContext null
        val startMs = (centerMs - 900L).coerceAtLeast(0L)
        val endMs = (centerMs + 900L).coerceAtMost(meta.durationMs)
        val stepMs = (1000f / meta.fps * 2f).toLong().coerceAtLeast(50L)

        var best: PeakFrame? = null
        var prevBmp: Bitmap? = null
        try {
            FrameExtractor.Builder(context, MediaItem.fromUri(uri))
                .setSeekParameters(SeekParameters.EXACT)
                .setMediaCodecSelector(MediaCodecSelector.DEFAULT)
                .setEffects(listOf(Presentation.createForHeight(360)))
                .build().use { extractor ->
                    var t = startMs
                    while (t <= endMs) {
                        coroutineContext.ensureActive()
                        val bmp = runCatching { extractor.getFrame(t).get().bitmap }.getOrNull()
                        if (bmp != null) {
                            val scored = scoreBitmap(bmp, t, meta.fps, mode)
                            val motion = prevBmp?.let { computeMeanMotionDiff(it, bmp) } ?: 0f
                            val stillnessWeight = 1.0 / (1.0 + motion * 0.08)
                            val adjusted = scored.copy(sharpnessScore = scored.sharpnessScore * stillnessWeight)

                            prevBmp?.recycle()
                            prevBmp = bmp
                            if (best == null || adjusted.sharpnessScore > best!!.sharpnessScore) {
                                best = adjusted
                            }
                        }
                        t += stepMs
                    }
                }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            prevBmp?.recycle()
        }
        best
    }

    private fun computeMeanMotionDiff(a: Bitmap, b: Bitmap): Float {
        if (a.width != b.width || a.height != b.height) return 0f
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

    @OptIn(UnstableApi::class)
    suspend fun extractFullResFrame(uri: Uri, timestampMs: Long): Bitmap? =
        withContext(extractorDispatcher) {
            val fromExtractor = try {
                FrameExtractor.Builder(context, MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.EXACT)
                    .setMediaCodecSelector(MediaCodecSelector.DEFAULT)
                    .build().use { extractor ->
                        runCatching { extractor.getFrame(timestampMs).get().bitmap }.getOrNull()
                    }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (fromExtractor != null) return@withContext fromExtractor

            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                mmr.getFrameAtTime(timestampMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { mmr.release() }
            }
        }

    /**
     * Extracts full-res frame and applies user's Tone (brightness/contrast) + Crisp Unsharp Mask.
     */
    suspend fun extractProcessedFrame(
        uri: Uri,
        timestampMs: Long,
        brightness: Float, // -0.25f..0.25f
        contrast: Float,   // 0.75f..1.45f
        crispAmount: Float // 0f..1f
    ): Bitmap? {
        var bmp = extractFullResFrame(uri, timestampMs) ?: return null

        // Apply Tone (Brightness + Contrast) if non-default
        if (abs(brightness) > 0.01f || abs(contrast - 1f) > 0.01f) {
            val toned = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(toned)
            val translate = (-0.5f * contrast + 0.5f + brightness) * 255f
            val cm = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(cm)
            }
            canvas.drawBitmap(bmp, 0f, 0f, paint)
            bmp.recycle()
            bmp = toned
        }

        if (crispAmount <= 0.05f || bmp.width < 4 || bmp.height < 4) return bmp

        val w = bmp.width
        val h = bmp.height
        val src = IntArray(w * h)
        bmp.getPixels(src, 0, w, 0, 0, w, h)
        bmp.recycle()

        val dst = src.copyOf()
        val amount = crispAmount * 0.75f
        val threshold = 6

        for (y in 1 until h - 1) {
            val row = y * w
            val up = (y - 1) * w
            val dn = (y + 1) * w
            for (x in 1 until w - 1) {
                val c = src[row + x]
                val u = src[up + x]
                val d = src[dn + x]
                val l = src[row + x - 1]
                val r = src[row + x + 1]

                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF

                val avgR = (((u shr 16) and 0xFF) + ((d shr 16) and 0xFF) + ((l shr 16) and 0xFF) + ((r shr 16) and 0xFF)) shr 2
                val avgG = (((u shr 8) and 0xFF) + ((d shr 8) and 0xFF) + ((l shr 8) and 0xFF) + ((r shr 8) and 0xFF)) shr 2
                val avgB = ((u and 0xFF) + (d and 0xFF) + (l and 0xFF) + (r and 0xFF)) shr 2

                val diffR = cr - avgR
                val diffG = cg - avgG
                val diffB = cb - avgB

                val outR = if (abs(diffR) > threshold) (cr + (diffR * amount).toInt()).coerceIn(0, 255) else cr
                val outG = if (abs(diffG) > threshold) (cg + (diffG * amount).toInt()).coerceIn(0, 255) else cg
                val outB = if (abs(diffB) > threshold) (cb + (diffB * amount).toInt()).coerceIn(0, 255) else cb

                dst[row + x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(dst, 0, w, 0, 0, w, h)
        return out
    }

    private suspend fun scoreBitmap(
        bitmap: Bitmap,
        timestampMs: Long,
        fps: Float,
        mode: ScanMode
    ): PeakFrame {
        val globalTenengrad = computeTenengrad(bitmap, Rect(0, 0, bitmap.width, bitmap.height))
        val faces = runCatching { faceDetector.process(InputImage.fromBitmap(bitmap, 0)).await() }.getOrElse { emptyList() }
        val frameIdx = ((timestampMs / 1000f) * fps).toInt()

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
        if (bitmap.width < 6 || bitmap.height < 6) return 0.0
        val left = box.left.coerceIn(2, bitmap.width - 3)
        val top = box.top.coerceIn(2, bitmap.height - 3)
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
        runCatching { faceDetector.close() }
        runCatching { extractorThread.quitSafely() }
    }
}
