package com.darkmodestudio.framedial

import android.content.ContentValues
import android.content.Intent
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.darkmodestudio.framedial.engine.FrameSharpnessScanner
import com.darkmodestudio.framedial.engine.PeakFrame
import com.darkmodestudio.framedial.engine.ScanMode
import com.darkmodestudio.framedial.engine.VideoMeta
import com.darkmodestudio.framedial.ui.components.NeumorphicDial
import com.darkmodestudio.framedial.ui.theme.NeuColors
import com.darkmodestudio.framedial.ui.theme.neumorphic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sharedUri = if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("video/") == true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        } else null

        setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = NeuColors.Background)) {
                FrameDialStudioScreen(initialUri = sharedUri)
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
    var meta by remember { mutableStateOf(VideoMeta(0L, 30f, 720, 1280)) }
    var videoAspect by remember { mutableFloatStateOf(9f / 16f) }
    var currentMs by remember { mutableLongStateOf(0L) }

    var peaks by remember { mutableStateOf<List<PeakFrame>>(emptyList()) }
    var isScanning by remember { mutableStateOf(false) }
    var isRefiningLocal by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var scanProgress by remember { mutableFloatStateOf(0f) }
    var scanMode by remember { mutableStateOf(ScanMode.PORTRAIT_HERO) }
    var crispStackEnabled by remember { mutableStateOf(true) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            videoUri = uri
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
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            scanner.close()
        }
    }

    LaunchedEffect(videoUri, scanMode) {
        val uri = videoUri ?: return@LaunchedEffect
        try {
            val loadedMeta = withContext(Dispatchers.IO) { scanner.readMetadata(uri) }
            meta = loadedMeta
            currentMs = 0L

            exoPlayer.setMediaItem(MediaItem.fromUri(uri))
            exoPlayer.prepare()
            exoPlayer.seekTo(0L)

            isScanning = true
            scanProgress = 0f
            val found = scanner.scanQuickPeaks(uri, loadedMeta, scanMode) { p -> scanProgress = p }
            peaks = found
            isScanning = false

            val best = found.maxByOrNull { it.sharpnessScore }
            if (best != null) {
                currentMs = best.timestampMs
                exoPlayer.setSeekParameters(SeekParameters.EXACT)
                exoPlayer.seekTo(best.timestampMs)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            isScanning = false
            Toast.makeText(context, "Load error: ${t.localizedMessage ?: "Unknown"}", Toast.LENGTH_LONG).show()
        }
    }

    fun seekLive(newMs: Long, exact: Boolean) {
        val clamped = newMs.coerceIn(0L, meta.durationMs.coerceAtLeast(0L))
        currentMs = clamped
        exoPlayer.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        exoPlayer.seekTo(clamped)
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
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .neumorphic(cornerRadius = 12.dp, elevation = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = "FrameDial Logo",
                        modifier = Modifier.size(34.dp)
                    )
                }
                Text("FrameDial", color = NeuColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .neumorphic(cornerRadius = 14.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            scanMode = if (scanMode == ScanMode.PORTRAIT_HERO) ScanMode.PURE_SHARPNESS else ScanMode.PORTRAIT_HERO
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp)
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
                        .size(38.dp)
                        .neumorphic(cornerRadius = 12.dp, elevation = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.VideoLibrary, contentDescription = "Pick Video", tint = NeuColors.TextPrimary, modifier = Modifier.size(20.dp))
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .neumorphic(cornerRadius = 22.dp, elevation = 6.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFFDFE5EE))
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        zoomScale = (zoomScale * zoom).coerceIn(1f, 4f)
                        if (zoomScale > 1f) {
                            panX += pan.x; panY += pan.y
                        } else {
                            panX = 0f; panY = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (videoUri != null) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { tv -> exoPlayer.setVideoTextureView(tv) }
                    },
                    modifier = Modifier
                        .aspectRatio(videoAspect.coerceIn(0.3f, 3f))
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panX,
                            translationY = panY
                        )
                )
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

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .neumorphic(cornerRadius = 20.dp, elevation = 4.dp)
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
                        .size(40.dp)
                        .neumorphic(cornerRadius = 20.dp, elevation = 4.dp)
                        .clip(CircleShape)
                        .clickable(enabled = videoUri != null && !isRefiningLocal) {
                            val uri = videoUri ?: return@clickable
                            scope.launch {
                                isRefiningLocal = true
                                val best = scanner.findBestInLocalWindow(uri, currentMs, meta, scanMode)
                                isRefiningLocal = false
                                if (best != null) {
                                    seekLive(best.timestampMs, exact = true)
                                    Toast.makeText(context, "Locked sharpest frame F${best.frameIndex}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = "Pinpoint ±1s", tint = NeuColors.AccentBlue, modifier = Modifier.size(18.dp))
                }

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .neumorphic(cornerRadius = 20.dp, elevation = 4.dp)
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

        Slider(
            value = currentMs.toFloat(),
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
                onStepDelta = { frameDelta ->
                    val deltaMs = (frameDelta * frameDurationMs).roundToLong()
                    seekLive(currentMs + deltaMs, exact = true)
                }
            )
        }

        Spacer(Modifier.height(12.dp))

        // Action Row: Crisp Stack Toggle + Capture PNG + Share
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .height(50.dp)
                    .neumorphic(
                        cornerRadius = 16.dp,
                        elevation = 5.dp,
                        surfaceColor = if (crispStackEnabled) NeuColors.Surface else NeuColors.Background
                    )
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { crispStackEnabled = !crispStackEnabled }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(
                        Icons.Rounded.Layers,
                        contentDescription = "Crisp Stack",
                        tint = if (crispStackEnabled) NeuColors.AccentBlue else NeuColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (crispStackEnabled) "Crisp ON" else "Single",
                        color = if (crispStackEnabled) NeuColors.AccentBlue else NeuColors.TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp)
                    .neumorphic(cornerRadius = 16.dp, elevation = 5.dp, surfaceColor = NeuColors.AccentBlue)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        scope.launch {
                            isExporting = true
                            val (bmp, stackedCount) = if (crispStackEnabled) {
                                scanner.extractCrispStackFrame(uri, currentMs, meta)
                            } else {
                                Pair(scanner.extractFullResFrame(uri, currentMs), 1)
                            }
                            val saved = bmp?.let { savePngToGallery(context, it, currentFrame, stackedCount > 1) }
                            bmp?.recycle()
                            isExporting = false
                            val msg = when {
                                saved == null -> "Capture failed"
                                stackedCount > 1 -> "Saved Crisp F$currentFrame (${stackedCount}-frame stack)"
                                else -> "Saved F$currentFrame PNG"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isExporting) {
                        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                    Text("Capture PNG", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            }

            Box(
                modifier = Modifier
                    .size(50.dp)
                    .neumorphic(cornerRadius = 16.dp, elevation = 5.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = videoUri != null && !isExporting) {
                        val uri = videoUri ?: return@clickable
                        scope.launch {
                            isExporting = true
                            val (bmp, stackedCount) = if (crispStackEnabled) {
                                scanner.extractCrispStackFrame(uri, currentMs, meta)
                            } else {
                                Pair(scanner.extractFullResFrame(uri, currentMs), 1)
                            }
                            val saved = bmp?.let { savePngToGallery(context, it, currentFrame, stackedCount > 1) }
                            bmp?.recycle()
                            isExporting = false
                            if (saved != null) {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/png"
                                    putExtra(Intent.EXTRA_STREAM, saved)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(share, "Send to Studio"))
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Share, contentDescription = "Share", tint = NeuColors.TextPrimary, modifier = Modifier.size(20.dp))
            }
        }
    }
}

private suspend fun savePngToGallery(
    context: android.content.Context,
    bitmap: Bitmap,
    frameIndex: Int,
    isCrisp: Boolean
): Uri? = withContext(Dispatchers.IO) {
    val prefix = if (isCrisp) "FrameDial_Crisp_F" else "FrameDial_F"
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}${frameIndex}_${System.currentTimeMillis()}.png")
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FrameDial")
        }
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
    runCatching {
        resolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        uri
    }.getOrNull()
}
