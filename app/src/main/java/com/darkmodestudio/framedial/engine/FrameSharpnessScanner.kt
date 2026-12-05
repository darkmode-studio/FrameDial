package com.darkmodestudio.framedial.engine

import android.content.Context
import android.graphics.Bitmap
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
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

enum class ScanMode { PURE_SHARPNESS, PORTRAIT_HERO }

data class VideoMeta(
    val durationMs: Long,
    val fps: Float,
    val width: Int,
    val height: Int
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
            VideoMeta(dur, fps, w, h)
        } catch (_: Throwable) {
            VideoMeta(0L, 30f, 720, 1280)
        } finally {
            runCatching { mmr.release() }
        }
    }

    @OptIn(UnstableApi::class)
    suspend fun scanQuickPeaks(
        uri: Uri,
        meta: VideoMeta,
        mode: ScanMode,
        maxSamples: Int = 40,
        onProgress: (Float) -> Unit
    ): List<PeakFrame> = withContext(extractorDispatcher) {
        if (meta.durationMs <= 0L) return@withContext emptyList()

        val sampleCount = min(maxSamples, max(8, (meta.durationMs / 400L).toInt()))
        val stepMs = meta.durationMs / sampleCount
        val candidates = mutableListOf<PeakFrame>()

        try {
            FrameExtractor.Builder(context, MediaItem.fromUri(uri))
                .setSeekParameters(SeekParameters.CLOSEST_SYNC)
                .setMediaCodecSelector(MediaCodecSelector.DEFAULT)
                .setEffects(listOf(Presentation.createForHeight(360)))
                .build().use { extractor ->
                    for (i in 0 until sampleCount) {
                        coroutineContext.ensureActive()
                        val tsMs = (i * stepMs + stepMs / 2).coerceIn(0L, meta.durationMs)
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
                    val tsMs = (i * stepMs + stepMs / 2).coerceIn(0L, meta.durationMs)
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

        val minGapMs = max(1200L, meta.durationMs / 12L)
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
                            bmp.recycle()
                            if (best == null || scored.sharpnessScore > best!!.sharpnessScore) {
                                best = scored
                            }
                        }
                        t += stepMs
                    }
                }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
        best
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
     * Multi-Frame Crisp Stack Denoise:
     * Extracts up to 5 adjacent frames around centerMs, rejects motion-shifted neighbors
     * to prevent ghosting, and blends aligned frames with 2x center-frame weight.
     */
    @OptIn(UnstableApi::class)
    suspend fun extractCrispStackFrame(
        uri: Uri,
        centerMs: Long,
        meta: VideoMeta
    ): Pair<Bitmap?, Int> = withContext(extractorDispatcher) {
        val frameMs = (1000f / meta.fps.coerceAtLeast(1f)).roundToLong().coerceAtLeast(16L)
        val offsets = listOf(0L, -frameMs, frameMs, -2L * frameMs, 2L * frameMs)
        val timestamps = offsets
            .map { (centerMs + it).coerceIn(0L, meta.durationMs.coerceAtLeast(0L)) }
            .distinct()

        val frames = mutableListOf<Bitmap>()
        try {
            FrameExtractor.Builder(context, MediaItem.fromUri(uri))
                .setSeekParameters(SeekParameters.EXACT)
                .setMediaCodecSelector(MediaCodecSelector.DEFAULT)
                .build().use { extractor ->
                    for (ts in timestamps) {
                        coroutineContext.ensureActive()
                        val bmp = runCatching { extractor.getFrame(ts).get().bitmap }.getOrNull()
                        if (bmp != null) frames.add(bmp)
                    }
                }
        } catch (ce: CancellationException) {
            frames.forEach { it.recycle() }
            throw ce
        } catch (_: Throwable) {
        }

        if (frames.isEmpty()) {
            val fallback = extractFullResFrame(uri, centerMs)
            return@withContext Pair(fallback, if (fallback != null) 1 else 0)
        }

        val anchor = frames[0]
        if (frames.size == 1) return@withContext Pair(anchor, 1)

        val w = anchor.width
        val h = anchor.height
        val totalPixels = w * h
        val anchorPx = IntArray(totalPixels)
        anchor.getPixels(anchorPx, 0, w, 0, 0, w, h)

        // Center-weighted accumulator (anchor weight = 2)
        val accR = IntArray(totalPixels)
        val accG = IntArray(totalPixels)
        val accB = IntArray(totalPixels)
        for (i in 0 until totalPixels) {
            val px = anchorPx[i]
            accR[i] = ((px shr 16) and 0xFF) * 2
            accG[i] = ((px shr 8) and 0xFF) * 2
            accB[i] = (px and 0xFF) * 2
        }
        var totalWeight = 2
        var usedFrames = 1
        val neighborPx = IntArray(totalPixels)

        for (idx in 1 until frames.size) {
            val nb = frames[idx]
            if (nb.width == w && nb.height == h) {
                nb.getPixels(neighborPx, 0, w, 0, 0, w, h)
                if (isAlignedEnough(anchorPx, neighborPx, w, h)) {
                    for (i in 0 until totalPixels) {
                        val px = neighborPx[i]
                        accR[i] += (px shr 16) and 0xFF
                        accG[i] += (px shr 8) and 0xFF
                        accB[i] += px and 0xFF
                    }
                    totalWeight += 1
                    usedFrames++
                }
            }
            nb.recycle()
        }
        anchor.recycle()

        val outPx = IntArray(totalPixels)
        for (i in 0 until totalPixels) {
            val r = (accR[i] / totalWeight).coerceIn(0, 255)
            val g = (accG[i] / totalWeight).coerceIn(0, 255)
            val b = (accB[i] / totalWeight).coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBmp.setPixels(outPx, 0, w, 0, 0, w, h)
        Pair(outBmp, usedFrames)
    }

    /**
     * Fast 32x32 grid check to reject neighbor frames with noticeable camera pan or subject motion.
     */
    private fun isAlignedEnough(anchor: IntArray, neighbor: IntArray, w: Int, h: Int): Boolean {
        val stepX = max(1, w / 32)
        val stepY = max(1, h / 32)
        var diffSum = 0L
        var count = 0L
        var y = 0
        while (y < h) {
            val row = y * w
            var x = 0
            while (x < w) {
                val p1 = anchor[row + x]
                val p2 = neighbor[row + x]
                val l1 = (77 * ((p1 shr 16) and 0xFF) + 150 * ((p1 shr 8) and 0xFF) + 29 * (p1 and 0xFF)) shr 8
                val l2 = (77 * ((p2 shr 16) and 0xFF) + 150 * ((p2 shr 8) and 0xFF) + 29 * (p2 and 0xFF)) shr 8
                diffSum += abs(l1 - l2)
                count++
                x += stepX
            }
            y += stepY
        }
        return count > 0 && (diffSum.toFloat() / count) < 18f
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
