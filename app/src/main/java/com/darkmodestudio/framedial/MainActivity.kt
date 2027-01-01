package com.darkmodestudio.framedial

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.darkmodestudio.framedial.engine.BloodSharpnessLab
import com.darkmodestudio.framedial.engine.EnhanceParams
import com.darkmodestudio.framedial.engine.FrameDialNative
import com.darkmodestudio.framedial.engine.FrameSharpnessScanner
import com.darkmodestudio.framedial.engine.LookPreset
import com.darkmodestudio.framedial.engine.PeakFrame
import com.darkmodestudio.framedial.engine.ScanMode
import com.darkmodestudio.framedial.engine.VideoMeta
import com.darkmodestudio.framedial.ui.components.NeumorphicDial
import com.darkmodestudio.framedial.ui.theme.NeuColors
import com.darkmodestudio.framedial.ui.theme.neumorphic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong

data class PinnedFrame(val timestampMs: Long, val frameIndex: Int)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = getSharedPreferences("framedial_crash", MODE_PRIVATE)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val trace = android.util.Log.getStackTraceString(throwable).take(3500)
                prefs.edit().putString("last_crash", "${throwable.javaClass.simpleName}: ${throwable.message}\n$trace").commit()
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
        super.onCreate(savedInstanceState)
        val sharedUri = if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("video/") == true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        } else null

        val lastCrash = prefs.getString("last_crash", null)
        if (!lastCrash.isNullOrBlank()) {
            prefs.edit().remove("last_crash").apply()
        }
        setContent {
            var crashText by remember { mutableStateOf(lastCrash) }
            MaterialTheme(colorScheme = lightColorScheme(background = NeuColors.Background)) {
                FrameDialStudioScreen(initialUri = sharedUri)
                if (!crashText.isNullOrBlank()) {
                    AlertDialog(
                        onDismissRequest = { crashText = null },
                        title = { Text("Previous crash log") },
                        text = {
                            Text(
                                text = crashText ?: "",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { crashText = null }) { Text("Close") }
                        }
                    )
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun FrameDialStudioScreen(initialUri: Uri?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scanner = remember { FrameSharpnessScanner(context) }

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = false
            volume = 0f
        }
    }

    var videoUri by remember { mutableStateOf(initialUri) }
    var meta by remember { mutableStateOf(VideoMeta(0L, 30f, 720, 1280, null)) }
    var videoAspect by remember { mutableFloatStateOf(9f / 16f) }
    var currentMs by remember { mutableLongStateOf(0L) }

    var peaks by remember { mutableStateOf<List<PeakFrame>>(emptyList()) }
    var pinnedQueue by remember { mutableStateOf<List<PinnedFrame>>(emptyList()) }

    var isScanning by remember { mutableStateOf(false) }
    var isRefiningLocal by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var scanProgress by remember { mutableFloatStateOf(0f) }
    var scanMode by remember { mutableStateOf(ScanMode.PORTRAIT_HERO) }
    var activeScanJob by remember { mutableStateOf<Job?>(null) }
    var scanGeneration by remember { mutableIntStateOf(0) }

    // Trim Range state
    var trimMode by remember { mutableStateOf(false) }
    var trimStartMs by remember { mutableLongStateOf(0L) }
    var trimEndMs by remember { mutableLongStateOf(0L) }

    // Pre-export Tone & Crisp controls
    var showTonePanel by remember { mutableStateOf(false) }
    var brightness by remember { mutableFloatStateOf(0f) }     // -0.30..+0.30
    var contrast by remember { mutableFloatStateOf(1f) }       // 0.65..1.55
    var saturation by remember { mutableFloatStateOf(1f) }     // 0.0..1.75
    var vibrance by remember { mutableFloatStateOf(0f) }       // -0.5..+0.8
    var warmth by remember { mutableFloatStateOf(0f) }         // -0.4..+0.4
    var shadows by remember { mutableFloatStateOf(0f) }        // -0.5..+0.8
    var highlights by remember { mutableFloatStateOf(0f) }     // -0.8..+0.5
    var denoise by remember { mutableFloatStateOf(0f) }        // 0..1f
    var crispStrength by remember { mutableFloatStateOf(0f) }  // 0..1f
    var activePreset by remember { mutableStateOf(LookPreset.ORIG) }
    var compareOriginal by remember { mutableStateOf(false) }
    var isAutoAnalyzing by remember { mutableStateOf(false) }
    var exportFormat by remember { mutableStateOf(ExportFormat.PNG) }
    var exportScale by remember { mutableIntStateOf(0) }       // 0=Orig, 1080, 2160
    var exportQuality by remember { mutableIntStateOf(95) }    // 85, 92, 98 for JPG/WebP
    var scanDensity by remember { mutableIntStateOf(36) }      // 24, 36, 60
    var maxPeaks by remember { mutableIntStateOf(8) }          // 4, 8, 12, 16
    var uniquePeaksOnly by remember { mutableStateOf(true) }
    var exposureAware by remember { mutableStateOf(true) }

    fun currentEnhanceParams(): EnhanceParams = EnhanceParams(
        brightness = brightness,
        contrast = contrast,
        saturation = saturation,
        vibrance = vibrance,
        warmth = warmth,
        shadows = shadows,
        highlights = highlights,
        denoise = denoise,
        crisp = crispStrength
    )

    fun applyParams(p: EnhanceParams, preset: LookPreset = LookPreset.ORIG) {
        brightness = p.brightness
        contrast = p.contrast
        saturation = p.saturation
        vibrance = p.vibrance
        warmth = p.warmth
        shadows = p.shadows
        highlights = p.highlights
        denoise = p.denoise
        crispStrength = p.crisp
        activePreset = preset
        compareOriginal = false
    }
    var batchProgressText by remember { mutableStateOf<String?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var previewBoxSize by remember { mutableStateOf(IntSize.Zero) }

    var pendingExportAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val writePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingExportAction
        pendingExportAction = null
        if (granted && action != null) {
            action()
        } else if (!granted) {
            Toast.makeText(context, "Storage permission required to save images", Toast.LENGTH_SHORT).show()
        }
    }

    fun runWithStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
        } else {
            pendingExportAction = action
            writePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    fun seekLive(newMs: Long, exact: Boolean) {
        val clamped = newMs.coerceIn(0L, meta.durationMs.coerceAtLeast(0L))
        currentMs = clamped
        runCatching {
            exoPlayer.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            exoPlayer.seekTo(clamped)
        }
    }

    fun launchScan(
        uri: Uri,
        targetMeta: VideoMeta,
        targetMode: ScanMode,
        startMs: Long = 0L,
        endMs: Long = targetMeta.durationMs,
        maxSamples: Int = 40
    ) {
        activeScanJob?.cancel()
        val gen = ++scanGeneration
        activeScanJob = scope.launch {
            isScanning = true
            scanProgress = 0f
            try {
                val found = scanner.scanQuickPeaks(
                    uri = uri,
                    meta = targetMeta,
                    mode = targetMode,
                    rangeStartMs = startMs,
                    rangeEndMs = endMs,
                    maxSamples = if (maxSamples == 36) scanDensity else maxSamples,
                    maxPeaks = maxPeaks,
                    uniquePeaksOnly = uniquePeaksOnly,
                    exposureAware = exposureAware
                ) { p ->
                    if (scanGeneration == gen) scanProgress = p
                }
                if (scanGeneration == gen) {
                    peaks = found
                    val best = found.maxByOrNull { it.sharpnessScore }
                    if (best != null) {
                        seekLive(best.timestampMs, exact = true)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (scanGeneration == gen) {
                    Toast.makeText(context, "Scan error: ${t.localizedMessage ?: "Unknown"}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (scanGeneration == gen) {
                    isScanning = false
                }
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            videoUri = uri
            pinnedQueue = emptyList()
            previewBitmap = null
            scanner.clearPreviewCache()
            zoomScale = 1f; panX = 0f; panY = 0f
        }
    }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.height > 0 && videoSize.width > 0) {
                    videoAspect = videoSize.width.toFloat() / videoSize.height.toFloat()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val exoDur = exoPlayer.duration
                    val exoFps = exoPlayer.videoFormat?.frameRate
                    val uri = videoUri
                    if (exoDur > 0L && meta.durationMs <= 0L && uri != null) {
                        val updatedMeta = meta.copy(
                            durationMs = exoDur,
                            fps = if (exoFps != null && exoFps in 1f..240f) exoFps else meta.fps
                        )
                        meta = updatedMeta
                        trimEndMs = exoDur
                        if (peaks.isEmpty() && !isScanning) {
                            launchScan(uri, updatedMeta, scanMode)
                        }
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            activeScanJob?.cancel()
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            scanner.close()
        }
    }

    LaunchedEffect(videoUri) {
        val uri = videoUri ?: return@LaunchedEffect
        activeScanJob?.cancel()
        peaks = emptyList()
        scanProgress = 0f
        videoAspect = 9f / 16f
        previewBitmap = null
        try {
            val loadedMeta = withContext(Dispatchers.IO) { scanner.readMetadata(uri) }
            meta = loadedMeta
            trimStartMs = 0L
            trimEndMs = loadedMeta.durationMs
            currentMs = 0L

            exoPlayer.setMediaItem(MediaItem.fromUri(uri))
            exoPlayer.prepare()
            exoPlayer.seekTo(0L)

            if (loadedMeta.durationMs > 0L) {
                launchScan(uri, loadedMeta, scanMode)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            isScanning = false
            Toast.makeText(context, "Load error: ${t.localizedMessage ?: "Unknown"}", Toast.LENGTH_LONG).show()
        }
    }

    // Clear preview overlay immediately when scrubbing to another timestamp
    LaunchedEffect(videoUri, currentMs) {
        previewBitmap = null
    }

    val enhanceParams = currentEnhanceParams()
    val hasActiveToneOrCrisp = !enhanceParams.isNeutral
    LaunchedEffect(videoUri, currentMs, enhanceParams, compareOriginal) {
        val uri = videoUri
        if (uri == null || !hasActiveToneOrCrisp || compareOriginal) {
            previewBitmap = null
            return@LaunchedEffect
        }
        // Cached preview means Rust re-renders in milliseconds without re-decoding video
        delay(25L)
        val processed = runCatching {
            scanner.extractProPreviewFrame(uri, currentMs, enhanceParams)
        }.getOrNull()
        if (processed != null) {
            previewBitmap = processed
        }
    }

    val frameDurationMs = (1000f / meta.fps.coerceAtLeast(1f))
    val currentFrame = (currentMs / frameDurationMs).toInt()
    val totalSec = currentMs / 1000
    val mins = totalSec / 60
    val secs = totalSec % 60
    val subMs = (currentMs % 1000) / 10

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NeuColors.Background)
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header: Logo + Mode + Trim + Tone + Video Picker
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .neumorphic(cornerRadius = 11.dp, elevation = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = "FrameDial Logo",
                        modifier = Modifier.size(32.dp)
                    )
                }
                Text("FrameDial", color = NeuColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .neumorphic(cornerRadius = 12.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            val nextMode = if (scanMode == ScanMode.PORTRAIT_HERO) ScanMode.PURE_SHARPNESS else ScanMode.PORTRAIT_HERO
                            scanMode = nextMode
                            val uri = videoUri
                            if (uri != null && meta.durationMs > 0L) {
                                val start = if (trimMode) trimStartMs else 0L
                                val end = if (trimMode) trimEndMs else meta.durationMs
                                launchScan(uri, meta, nextMode, start, end)
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (scanMode == ScanMode.PORTRAIT_HERO) "Portrait" else "Sharp",
                        color = NeuColors.AccentBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .neumorphic(cornerRadius = 11.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .clickable { trimMode = !trimMode },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.Crop,
                        contentDescription = "Trim Range",
                        tint = if (trimMode) NeuColors.AccentBlue else NeuColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .neumorphic(cornerRadius = 11.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .clickable { showTonePanel = !showTonePanel },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.Tune,
                        contentDescription = "Tone & Crisp",
                        tint = if (showTonePanel) NeuColors.AccentBlue else NeuColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .neumorphic(cornerRadius = 11.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .clickable {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.VideoLibrary, contentDescription = "Pick Video", tint = NeuColors.TextPrimary, modifier = Modifier.size(18.dp))
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Preview Canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onSizeChanged { previewBoxSize = it }
                .neumorphic(cornerRadius = 22.dp, elevation = 6.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFFDFE5EE))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            zoomScale = 1f
                            panX = 0f
                            panY = 0f
                        }
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextZoom = (zoomScale * zoom).coerceIn(1f, 4f)
                        zoomScale = nextZoom
                        if (nextZoom > 1f) {
                            val maxPanX = (previewBoxSize.width * (nextZoom - 1f)) / 2f
                            val maxPanY = (previewBoxSize.height * (nextZoom - 1f)) / 2f
                            panX = (panX + pan.x).coerceIn(-maxPanX, maxPanX)
                            panY = (panY + pan.y).coerceIn(-maxPanY, maxPanY)
                        } else {
                            panX = 0f
                            panY = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (videoUri != null) {
                Box(
                    modifier = Modifier
                        .aspectRatio(videoAspect.coerceIn(0.3f, 3f))
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panX,
                            translationY = panY
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).also { tv -> exoPlayer.setVideoTextureView(tv) }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    val processedBmp = previewBitmap
                    if (processedBmp != null) {
                        Image(
                            bitmap = processedBmp.asImageBitmap(),
                            contentDescription = "Tone & Crisp Preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .neumorphic(cornerRadius = 16.dp, elevation = 5.dp, surfaceColor = NeuColors.AccentBlue)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        }
                        .padding(horizontal = 22.dp, vertical = 14.dp)
                ) {
                    Text("Select Video", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }

            if (isScanning || isRefiningLocal) {
                LinearProgressIndicator(
                    progress = { if (isRefiningLocal) 0.5f else scanProgress },
                    color = NeuColors.AccentBlue,
                    trackColor = NeuColors.TrackInset,
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                )
            }
        }

        // Collapsible Rust Pro Enhance, Scan & Export Options Panel
        AnimatedVisibility(visible = showTonePanel) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .padding(top = 8.dp)
                    .neumorphic(cornerRadius = 16.dp, elevation = 4.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                // Opt-in A/B measurement; the app's actual frame ranking stays Rust-backed.
                val labStats by BloodSharpnessLab.stats.collectAsState()
                var labEnabled by remember { mutableStateOf(BloodSharpnessLab.enabled) }
                TextButton(
                    enabled = BloodSharpnessLab.available && FrameDialNative.loaded && !isScanning && !isRefiningLocal,
                    onClick = {
                        BloodSharpnessLab.toggle()
                        labEnabled = BloodSharpnessLab.enabled
                    }
                ) { Text(if (labEnabled) "Blood comparison ON" else "Compare Blood / Rust") }
                if (!BloodSharpnessLab.available) {
                    Text("Blood library unavailable; using Rust", color = NeuColors.TextMuted, fontSize = 11.sp)
                } else if (labEnabled) {
                    val calls = labStats.calls
                    val stats = if (calls == 0L) "Scan a video to compare." else {
                        val rustMs = labStats.rustNs.toDouble() / calls / 1_000_000.0
                        val bloodMs = labStats.bloodNs.toDouble() / calls / 1_000_000.0
                        String.format(java.util.Locale.US, "%d scores · Rust %.2f ms · Blood %.2f ms\n%d mismatches · %d failures",
                            calls, rustMs, bloodMs, labStats.mismatches, labStats.failures)
                    }
                    Text(stats, color = NeuColors.TextPrimary, fontSize = 11.sp)
                }
                // Header: Rust engine pill + Auto + Before/After Compare + Reset
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(NeuColors.TrackInset)
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (FrameDialNative.loaded) "Rust v0.2" else "Kotlin",
                            color = if (FrameDialNative.loaded) NeuColors.AccentBlue else NeuColors.TextMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isAutoAnalyzing) NeuColors.AccentBlue.copy(alpha = 0.5f) else NeuColors.AccentBlue)
                            .clickable(enabled = videoUri != null && !isAutoAnalyzing) {
                                val uri = videoUri ?: return@clickable
                                scope.launch {
                                    isAutoAnalyzing = true
                                    try {
                                        val auto = scanner.analyzeAutoEnhance(uri, currentMs)
                                        if (auto != null) {
                                            applyParams(auto, LookPreset.ORIG)
                                            Toast.makeText(context, "Rust Auto-Enhance applied", Toast.LENGTH_SHORT).show()
                                        }
                                    } finally {
                                        isAutoAnalyzing = false
                                    }
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    ) {
                        Text(if (isAutoAnalyzing) "..." else "Auto", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (compareOriginal) NeuColors.AccentAmber else NeuColors.TrackInset)
                            .clickable(enabled = hasActiveToneOrCrisp) { compareOriginal = !compareOriginal }
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (compareOriginal) "Orig" else "Compare",
                            color = if (compareOriginal) Color.White else NeuColors.TextMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "Reset",
                        color = NeuColors.AccentAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { applyParams(EnhanceParams(), LookPreset.ORIG) }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }

                Spacer(Modifier.height(6.dp))

                // Look presets row
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    LookPreset.entries.forEach { preset ->
                        val active = activePreset == preset && enhanceParams == preset.params
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (active) NeuColors.AccentBlue else NeuColors.TrackInset)
                                .clickable { applyParams(preset.params, preset) }
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = preset.label,
                                color = if (active) Color.White else NeuColors.TextMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))

                @Composable
                fun tuneSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, accent: Boolean = false, onChange: (Float) -> Unit) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            label,
                            color = if (accent) NeuColors.AccentBlue else NeuColors.TextMuted,
                            fontSize = 10.sp,
                            fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.width(56.dp)
                        )
                        Slider(
                            value = value,
                            onValueChange = { onChange(it); compareOriginal = false },
                            valueRange = range,
                            modifier = Modifier.weight(1f).height(24.dp)
                        )
                    }
                }

                tuneSlider("Bright", brightness, -0.30f..0.30f) { brightness = it }
                tuneSlider("Contrast", contrast, 0.65f..1.55f) { contrast = it }
                tuneSlider("Shadows", shadows, -0.50f..0.80f) { shadows = it }
                tuneSlider("Highlts", highlights, -0.80f..0.50f) { highlights = it }
                tuneSlider("Warmth", warmth, -0.40f..0.40f) { warmth = it }
                tuneSlider("Sat", saturation, 0.0f..1.75f) { saturation = it }
                tuneSlider("Vibrance", vibrance, -0.50f..0.80f) { vibrance = it }
                tuneSlider("Denoise", denoise, 0f..1f, accent = true) { denoise = it }
                tuneSlider("Crisp", crispStrength, 0f..1f, accent = true) { crispStrength = it }

                Spacer(Modifier.height(5.dp))

                // Scan options row (density, peak count, dHash unique, exposure-aware)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Scan", color = NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    listOf(24 to "Fast", 36 to "Std", 60 to "Deep").forEach { (n, lbl) ->
                        val active = scanDensity == n
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) NeuColors.AccentBlue else NeuColors.TrackInset)
                                .clickable { scanDensity = n }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(lbl, color = if (active) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    listOf(4, 8, 12, 16).forEach { p ->
                        val active = maxPeaks == p
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) NeuColors.AccentBlue else NeuColors.TrackInset)
                                .clickable { maxPeaks = p }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        ) {
                            Text("${p}p", color = if (active) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (uniquePeaksOnly) NeuColors.AccentAmber else NeuColors.TrackInset)
                            .clickable { uniquePeaksOnly = !uniquePeaksOnly }
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Text("Unique", color = if (uniquePeaksOnly) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (exposureAware) NeuColors.AccentAmber else NeuColors.TrackInset)
                            .clickable { exposureAware = !exposureAware }
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Text("Expo", color = if (exposureAware) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (videoUri != null && meta.durationMs > 0L) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(NeuColors.AccentBlue)
                                .clickable {
                                    val uri = videoUri ?: return@clickable
                                    val s = if (trimMode) trimStartMs else 0L
                                    val e = if (trimMode) trimEndMs else meta.durationMs
                                    launchScan(uri, meta, scanMode, s, e, maxSamples = scanDensity)
                                }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text("Rescan", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(Modifier.height(5.dp))

                // Export options row (format, scale, quality)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ExportFormat.entries.forEach { fmt ->
                        val active = exportFormat == fmt
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (active) NeuColors.AccentBlue else NeuColors.TrackInset)
                                .clickable { exportFormat = fmt }
                                .padding(horizontal = 9.dp, vertical = 3.dp)
                        ) {
                            Text(fmt.label, color = if (active) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    listOf(0 to "Orig", 1080 to "1080p", 2160 to "4K").forEach { (sz, lbl) ->
                        val active = exportScale == sz
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (active) NeuColors.AccentAmber else NeuColors.TrackInset)
                                .clickable { exportScale = sz }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(lbl, color = if (active) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (exportFormat != ExportFormat.PNG) {
                        listOf(85, 92, 98).forEach { q ->
                            val active = exportQuality == q
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (active) NeuColors.AccentBlue else NeuColors.TrackInset)
                                    .clickable { exportQuality = q }
                                    .padding(horizontal = 7.dp, vertical = 3.dp)
                            ) {
                                Text("Q$q", color = if (active) Color.White else NeuColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Timecode + Peak Jump + Pinpoint Stillness + Pin Frame
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .neumorphic(cornerRadius = 19.dp, elevation = 4.dp)
                    .clip(CircleShape)
                    .clickable(enabled = peaks.isNotEmpty()) {
                        val prev = peaks.lastOrNull { it.timestampMs < currentMs - 150L } ?: peaks.last()
                        seekLive(prev.timestampMs, exact = true)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = "Prev Peak", tint = NeuColors.TextPrimary)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = String.format("%02d:%02d.%02d  •  F%d", mins, secs, subMs, currentFrame),
                    color = NeuColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = if (peaks.isNotEmpty()) "${peaks.size} Shake-Free Peaks" else "Ready",
                    color = NeuColors.AccentBlue,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .neumorphic(cornerRadius = 19.dp, elevation = 4.dp)
                        .clip(CircleShape)
                        .clickable(enabled = videoUri != null) {
                            if (pinnedQueue.none { it.frameIndex == currentFrame }) {
                                pinnedQueue = pinnedQueue + PinnedFrame(currentMs, currentFrame)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.BookmarkAdd, contentDescription = "Pin Frame", tint = NeuColors.AccentAmber, modifier = Modifier.size(18.dp))
                }

                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .neumorphic(cornerRadius = 19.dp, elevation = 4.dp)
                        .clip(CircleShape)
                        .clickable(enabled = videoUri != null && !isRefiningLocal) {
                            val uri = videoUri ?: return@clickable
                            scope.launch {
                                isRefiningLocal = true
                                try {
                                    val best = scanner.findBestInLocalWindow(uri, currentMs, meta, scanMode)
                                    if (best != null) {
                                        seekLive(best.timestampMs, exact = true)
                                        Toast.makeText(context, "Stillness peak: F${best.frameIndex}", Toast.LENGTH_SHORT).show()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Toast.makeText(context, "Pinpoint error: ${t.localizedMessage ?: "Failed"}", Toast.LENGTH_SHORT).show()
                                } finally {
                                    isRefiningLocal = false
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = "Stillness Pinpoint", tint = NeuColors.AccentBlue, modifier = Modifier.size(18.dp))
                }

                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .neumorphic(cornerRadius = 19.dp, elevation = 4.dp)
                        .clip(CircleShape)
                        .clickable(enabled = peaks.isNotEmpty()) {
                            val next = peaks.firstOrNull { it.timestampMs > currentMs + 150L } ?: peaks.first()
                            seekLive(next.timestampMs, exact = true)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.ChevronRight, contentDescription = "Next Peak", tint = NeuColors.TextPrimary)
                }
            }
        }

        // Standard Slider or Trim Range Slider
        if (trimMode && meta.durationMs > 0L) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                val safeStart = trimStartMs.coerceIn(0L, meta.durationMs)
                val safeEnd = trimEndMs.coerceIn(safeStart, meta.durationMs)
                RangeSlider(
                    value = safeStart.toFloat()..safeEnd.toFloat(),
                    onValueChange = { r ->
                        val newStart = r.start.roundToLong()
                        val newEnd = r.endInclusive.roundToLong()
                        if (newStart != trimStartMs) {
                            seekLive(newStart, exact = false)
                        } else if (newEnd != trimEndMs) {
                            seekLive(newEnd, exact = false)
                        }
                        trimStartMs = newStart
                        trimEndMs = newEnd
                    },
                    onValueChangeFinished = {
                        seekLive(currentMs, exact = true)
                    },
                    valueRange = 0f..meta.durationMs.toFloat(),
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .neumorphic(cornerRadius = 12.dp, elevation = 4.dp, surfaceColor = NeuColors.AccentBlue)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = videoUri != null) {
                            val uri = videoUri ?: return@clickable
                            launchScan(uri, meta, scanMode, trimStartMs, trimEndMs, maxSamples = 60)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text("Scan", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            Slider(
                value = currentMs.toFloat().coerceIn(0f, meta.durationMs.coerceAtLeast(1L).toFloat()),
                onValueChange = { seekLive(it.roundToLong(), exact = false) },
                onValueChangeFinished = { seekLive(currentMs, exact = true) },
                valueRange = 0f..meta.durationMs.coerceAtLeast(1L).toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = NeuColors.Surface,
                    activeTrackColor = NeuColors.AccentBlue,
                    inactiveTrackColor = NeuColors.TrackInset
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)
            )
        }

        // Pinned Queue Strip
        AnimatedVisibility(visible = pinnedQueue.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(pinnedQueue, key = { it.frameIndex }) { item ->
                    Row(
                        modifier = Modifier
                            .neumorphic(cornerRadius = 12.dp, elevation = 3.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { seekLive(item.timestampMs, exact = true) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("F${item.frameIndex}", color = NeuColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Remove",
                            tint = NeuColors.TextMuted,
                            modifier = Modifier.size(14.dp).clickable {
                                pinnedQueue = pinnedQueue.filterNot { it.frameIndex == item.frameIndex }
                            }
                        )
                    }
                }
                item {
                    Box(
                        modifier = Modifier
                            .neumorphic(cornerRadius = 12.dp, elevation = 3.dp, surfaceColor = NeuColors.AccentAmber)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !isExporting) {
                                val uri = videoUri ?: return@clickable
                                val batch = pinnedQueue.toList()
                                runWithStoragePermission {
                                    scope.launch {
                                        isExporting = true
                                        var savedCount = 0
                                        try {
                                            scanner.extractProProcessedFramesBatch(
                                                uri = uri,
                                                timestampsMs = batch.map { it.timestampMs },
                                                params = currentEnhanceParams(),
                                                maxLongSide = exportScale
                                            ) { idx, bmp ->
                                                batchProgressText = "${idx + 1}/${batch.size}"
                                                val pf = batch[idx]
                                                val saved = try {
                                                    saveFrameToGallery(context, bmp, pf.frameIndex, meta.dateTakenMs, exportFormat, exportQuality)
                                                } finally {
                                                    bmp.recycle()
                                                }
                                                if (saved != null) savedCount++
                                            }
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            Toast.makeText(context, "Export error: ${t.localizedMessage ?: "Failed"}", Toast.LENGTH_SHORT).show()
                                        } finally {
                                            batchProgressText = null
                                            isExporting = false
                                        }
                                        Toast.makeText(context, "Exported $savedCount/${batch.size} ${exportFormat.label}s", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Download, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Text(batchProgressText ?: "All (${pinnedQueue.size})", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                item {
                    Box(
                        modifier = Modifier
                            .neumorphic(cornerRadius = 12.dp, elevation = 3.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !isExporting) { pinnedQueue = emptyList() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("Clear", color = NeuColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Dual Rotary Dials: SECONDS + FRAMES
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            NeumorphicDial(
                title = "SECONDS",
                valueText = String.format("%02d:%02d", mins, secs),
                degreesPerStep = 24f,
                accentColor = NeuColors.AccentBlue,
                dialSize = 136.dp,
                onStepDelta = { secDelta ->
                    seekLive(currentMs + secDelta * 1000L, exact = false)
                },
                onDragFinished = { seekLive(currentMs, exact = true) }
            )

            NeumorphicDial(
                title = "FRAMES",
                valueText = "F$currentFrame",
                degreesPerStep = 12f,
                accentColor = NeuColors.AccentAmber,
                dialSize = 136.dp,
                onStepDelta = { frameDelta ->
                    val deltaMs = (frameDelta * frameDurationMs).roundToLong()
                    seekLive(currentMs + deltaMs, exact = true)
                }
            )
        }

        Spacer(Modifier.height(10.dp))

        // Action Row: Capture PNG + UpscaleStudio Handoff + Share
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .neumorphic(cornerRadius = 15.dp, elevation = 5.dp, surfaceColor = NeuColors.AccentBlue)
                    .clip(RoundedCornerShape(15.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        val targetMs = currentMs
                        val targetFrame = currentFrame
                        runWithStoragePermission {
                            scope.launch {
                                isExporting = true
                                val saved = try {
                                    val bmp = scanner.extractProProcessedFrame(uri, targetMs, currentEnhanceParams(), exportScale)
                                    try {
                                        bmp?.let { saveFrameToGallery(context, it, targetFrame, meta.dateTakenMs, exportFormat, exportQuality) }
                                    } finally {
                                        bmp?.recycle()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                } finally {
                                    isExporting = false
                                }
                                Toast.makeText(
                                    context,
                                    if (saved != null) "Saved F$targetFrame ${exportFormat.label}" else "Capture failed",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isExporting) {
                        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = Color.White, modifier = Modifier.size(19.dp))
                    }
                    Text("Capture ${exportFormat.label}", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }

            // 1-Tap Send to UpscaleStudio
            Box(
                modifier = Modifier
                    .height(48.dp)
                    .neumorphic(cornerRadius = 15.dp, elevation = 5.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        val targetMs = currentMs
                        val targetFrame = currentFrame
                        runWithStoragePermission {
                            scope.launch {
                                isExporting = true
                                val saved = try {
                                    val bmp = scanner.extractProProcessedFrame(uri, targetMs, currentEnhanceParams(), exportScale)
                                    try {
                                        bmp?.let { saveFrameToGallery(context, it, targetFrame, meta.dateTakenMs, exportFormat, exportQuality) }
                                    } finally {
                                        bmp?.recycle()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                } finally {
                                    isExporting = false
                                }
                                if (saved != null) {
                                    val upscaleIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = exportFormat.mimeType
                                        putExtra(Intent.EXTRA_STREAM, saved)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        setPackage("com.sandeep.upscalestudio")
                                    }
                                    runCatching { context.startActivity(upscaleIntent) }.onFailure {
                                        val chooser = Intent.createChooser(
                                            Intent(Intent.ACTION_SEND).apply {
                                                type = exportFormat.mimeType
                                                putExtra(Intent.EXTRA_STREAM, saved)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            },
                                            "Upscale / Edit Still"
                                        )
                                        runCatching { context.startActivity(chooser) }
                                    }
                                } else {
                                    Toast.makeText(context, "Export failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = "UpscaleStudio", tint = NeuColors.AccentBlue, modifier = Modifier.size(18.dp))
                    Text("Upscale", color = NeuColors.AccentBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // 1-Tap Send to Subject Lift Studio
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .neumorphic(cornerRadius = 15.dp, elevation = 5.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        val targetMs = currentMs
                        val targetFrame = currentFrame
                        runWithStoragePermission {
                            scope.launch {
                                isExporting = true
                                val saved = try {
                                    val bmp = scanner.extractProProcessedFrame(uri, targetMs, currentEnhanceParams(), exportScale)
                                    try {
                                        bmp?.let { saveFrameToGallery(context, it, targetFrame, meta.dateTakenMs, exportFormat, exportQuality) }
                                    } finally {
                                        bmp?.recycle()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                } finally {
                                    isExporting = false
                                }
                                if (saved != null) {
                                    val liftIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = exportFormat.mimeType
                                        putExtra(Intent.EXTRA_STREAM, saved)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        setPackage("com.sandeep.subjectlift")
                                    }
                                    runCatching { context.startActivity(liftIntent) }.onFailure {
                                        val chooser = Intent.createChooser(
                                            Intent(Intent.ACTION_SEND).apply {
                                                type = exportFormat.mimeType
                                                putExtra(Intent.EXTRA_STREAM, saved)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            },
                                            "Open in Subject Lift"
                                        )
                                        runCatching { context.startActivity(chooser) }
                                    }
                                } else {
                                    Toast.makeText(context, "Export failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.ContentCut, contentDescription = "Subject Lift", tint = NeuColors.AccentAmber, modifier = Modifier.size(19.dp))
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .neumorphic(cornerRadius = 15.dp, elevation = 5.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        val targetMs = currentMs
                        val targetFrame = currentFrame
                        runWithStoragePermission {
                            scope.launch {
                                isExporting = true
                                val saved = try {
                                    val bmp = scanner.extractProProcessedFrame(uri, targetMs, currentEnhanceParams(), exportScale)
                                    try {
                                        bmp?.let { saveFrameToGallery(context, it, targetFrame, meta.dateTakenMs, exportFormat, exportQuality) }
                                    } finally {
                                        bmp?.recycle()
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                } finally {
                                    isExporting = false
                                }
                                if (saved != null) {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = exportFormat.mimeType
                                        putExtra(Intent.EXTRA_STREAM, saved)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(share, "Share Frame")) }
                                } else {
                                    Toast.makeText(context, "Export failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Share, contentDescription = "Share", tint = NeuColors.TextPrimary, modifier = Modifier.size(19.dp))
            }
        }
    }
}

enum class ExportFormat(
    val label: String,
    val ext: String,
    val mimeType: String,
    val quality: Int
) {
    PNG("PNG", "png", "image/png", 100),
    JPG("JPG", "jpg", "image/jpeg", 95),
    WEBP("WebP", "webp", "image/webp", 92)
}

private suspend fun saveFrameToGallery(
    context: Context,
    bitmap: Bitmap,
    frameIndex: Int,
    dateTakenMs: Long?,
    format: ExportFormat = ExportFormat.PNG,
    qualityOverride: Int? = null
): Uri? = withContext(Dispatchers.IO) {
    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "FrameDial_${stamp}_F${frameIndex}.${format.ext}")
        put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
        if (dateTakenMs != null) {
            put(MediaStore.Images.Media.DATE_TAKEN, dateTakenMs)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FrameDial")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
    val compressFmt = when (format) {
        ExportFormat.PNG -> Bitmap.CompressFormat.PNG
        ExportFormat.JPG -> Bitmap.CompressFormat.JPEG
        ExportFormat.WEBP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
    }
    val ok = runCatching {
        resolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(compressFmt, if (format == ExportFormat.PNG) 100 else (qualityOverride ?: format.quality).coerceIn(50, 100), out)
        } == true
    }.getOrDefault(false)

    if (!ok) {
        runCatching { resolver.delete(uri, null, null) }
        return@withContext null
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val doneValues = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }
        runCatching { resolver.update(uri, doneValues, null, null) }
    }
    uri
}
