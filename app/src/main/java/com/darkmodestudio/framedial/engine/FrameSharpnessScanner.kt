package com.darkmodestudio.framedial.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.frame.FrameExtractor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ScanMode { PURE_SHARPNESS, PORTRAIT_HERO }

data class FrameScore(
    val frameIndex: Int,
    val timestampUs: Long,
    val globalSharpness: Double,
    val faceSharpness: Double,
    val combinedScore: Double,
    val hasFace: Boolean,
    val eyesOpenProb: Float = 0f,
    val smilingProb: Float = 0f
)

data class ScanResult(
    val fps: Float,
    val totalFrames: Int,
    val allNormalizedScores: List<Float>,
    val heroPeaks: List<FrameScore>
)

class FrameSharpnessScanner(private val context: Context) {

    private val faceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.12f)
            .build()
        FaceDetection.getClient(options)
    }

    @OptIn(UnstableApi::class)
    suspend fun scanVideo(
        uri: Uri,
        mode: ScanMode = ScanMode.PORTRAIT_HERO,
        windowSeconds: Float = 1.0f,
        maxPeaks: Int = 6,
        onProgress: (Float) -> Unit = {}
    ): ScanResult = withContext(Dispatchers.Default) {
        val pass1 = runYPlaneLaplacianPass(uri) { p -> onProgress(p * 0.70f) }
        if (pass1.frames.isEmpty()) return@withContext ScanResult(30f, 0, emptyList(), emptyList())

        val candidateWindow = max(1, (pass1.fps * 0.5f).roundToInt())
        val candidates = pass1.frames
            .chunked(candidateWindow)
            .flatMap { chunk -> chunk.sortedByDescending { it.globalSharpness }.take(2) }

        val extractor = FrameExtractor(context, FrameExtractor.Configuration.Builder().build())
        extractor.setMediaItem(MediaItem.fromUri(uri), emptyList())

        val scoredCandidates = mutableListOf<FrameScore>()
        try {
            candidates.forEachIndexed { idx, base ->
                coroutineContext.ensureActive()
                val frame = withContext(Dispatchers.IO) { extractor.getFrame(base.timestampUs).get() }
                val bitmap = frame.bitmap
                scoredCandidates.add(scoreWithFaceRoi(base, bitmap, mode))
                bitmap.recycle()
                onProgress(0.70f + 0.30f * ((idx + 1).toFloat() / candidates.size))
            }
        } finally {
            extractor.release()
        }

        val maxGlobal = pass1.frames.maxOf { it.globalSharpness }.coerceAtLeast(1.0)
        val normalized = pass1.frames.map { (it.globalSharpness / maxGlobal).toFloat().coerceIn(0f, 1f) }

        val nmsWindowUs = (windowSeconds * 1_000_000L).toLong()
        val heroPeaks = scoredCandidates
            .groupBy { it.timestampUs / nmsWindowUs }
            .values
            .map { bucket -> bucket.maxBy { it.combinedScore } }
            .sortedByDescending { it.combinedScore }
            .take(maxPeaks)
            .sortedBy { it.timestampUs }

        ScanResult(pass1.fps, pass1.frames.size, normalized, heroPeaks)
    }

    private data class Pass1Result(val fps: Float, val frames: List<FrameScore>)

    private suspend fun runYPlaneLaplacianPass(uri: Uri, onProgress: (Float) -> Unit): Pass1Result =
        withContext(Dispatchers.IO) {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            var imageReader: ImageReader? = null
            val readerThread = HandlerThread("YuvScanThread").apply { start() }
            try {
                extractor.setDataSource(context, uri, null)
                val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
                    extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: return@withContext Pass1Result(30f, emptyList())

                extractor.selectTrack(trackIndex)
                val format = extractor.getTrackFormat(trackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 1L
                val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() else 30f

                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                imageReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
                codec = MediaCodec.createDecoderByType(mime).apply {
                    configure(format, imageReader.surface, null, 0)
                    start()
                }

                val results = mutableListOf<FrameScore>()
                val bufferInfo = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var frameIndex = 0
                val downsampleStep = max(1, min(width, height) / 360)

                while (!outputDone) {
                    coroutineContext.ensureActive()
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outIdx >= 0) {
                        val render = bufferInfo.size > 0
                        codec.releaseOutputBuffer(outIdx, render)
                        if (render) {
                            val image = imageReader.acquireLatestImage()
                            if (image != null) {
                                val score = computeYPlaneLaplacian(image, downsampleStep)
                                image.close()
                                results.add(FrameScore(frameIndex++, bufferInfo.presentationTimeUs, score, 0.0, score, false))
                                onProgress((bufferInfo.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
                Pass1Result(fps, results)
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { imageReader?.close() }
                runCatching { extractor.release() }
                readerThread.quitSafely()
            }
        }

    private fun computeYPlaneLaplacian(image: Image, step: Int): Double {
        val yPlane = image.planes[0]
        val buffer: ByteBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val w = image.width
        val h = image.height
        var count = 0L; var sum = 0.0; var sumSq = 0.0
        var y = step
        while (y < h - step) {
            val rowOffset = y * rowStride; val upOffset = (y - step) * rowStride; val downOffset = (y + step) * rowStride
            var x = step
            while (x < w - step) {
                val c = buffer.get(rowOffset + x * pixelStride).toInt() and 0xFF
                val u = buffer.get(upOffset + x * pixelStride).toInt() and 0xFF
                val d = buffer.get(downOffset + x * pixelStride).toInt() and 0xFF
                val l = buffer.get(rowOffset + (x - step) * pixelStride).toInt() and 0xFF
                val r = buffer.get(rowOffset + (x + step) * pixelStride).toInt() and 0xFF
                val lap = (4 * c - u - d - l - r).toDouble()
                sum += lap; sumSq += lap * lap; count++; x += step
            }
            y += step
        }
        if (count == 0L) return 0.0
        val mean = sum / count
        return (sumSq / count) - (mean * mean)
    }

    private suspend fun scoreWithFaceRoi(base: FrameScore, bitmap: Bitmap, mode: ScanMode): FrameScore {
        val faces = faceDetector.process(InputImage.fromBitmap(bitmap, 0)).await()
        if (faces.isEmpty()) return base.copy(combinedScore = base.globalSharpness * 0.35)
        val primary = faces.maxBy { it.boundingBox.width() * it.boundingBox.height() }
        val faceLap = computeBitmapRoiLaplacian(bitmap, primary.boundingBox)
        val rawCombined = 0.75 * faceLap + 0.25 * base.globalSharpness
        val eyesOpen = ((primary.leftEyeOpenProbability ?: 0.5f) + (primary.rightEyeOpenProbability ?: 0.5f)) / 2f
        val smile = primary.smilingProbability ?: 0f
        val finalScore = if (mode == ScanMode.PORTRAIT_HERO) rawCombined * (0.4f + 0.6f * eyesOpen) * (0.75f + 0.25f * smile) else rawCombined
        return base.copy(faceSharpness = faceLap, combinedScore = finalScore, hasFace = true, eyesOpenProb = eyesOpen, smilingProb = smile)
    }

    private fun computeBitmapRoiLaplacian(bitmap: Bitmap, box: Rect): Double {
        val left = box.left.coerceIn(1, bitmap.width - 2)
        val top = box.top.coerceIn(1, bitmap.height - 2)
        val right = box.right.coerceIn(left + 1, bitmap.width - 1)
        val bottom = box.bottom.coerceIn(top + 1, bitmap.height - 1)
        val step = max(1, min(right - left, bottom - top) / 120)
        var count = 0L; var sum = 0.0; var sumSq = 0.0
        fun luma(px: Int) = (77 * ((px shr 16) and 0xFF) + 150 * ((px shr 8) and 0xFF) + 29 * (px and 0xFF)) shr 8
        var y = top + step
        while (y < bottom - step) {
            var x = left + step
            while (x < right - step) {
                val lap = (4 * luma(bitmap.getPixel(x, y)) - luma(bitmap.getPixel(x, y - step)) - luma(bitmap.getPixel(x, y + step)) - luma(bitmap.getPixel(x - step, y)) - luma(bitmap.getPixel(x + step, y))).toDouble()
                sum += lap; sumSq += lap * lap; count++; x += step
            }
            y += step
        }
        if (count == 0L) return 0.0
        val mean = sum / count
        return (sumSq / count) - (mean * mean)
    }

    fun close() = faceDetector.close()
}
