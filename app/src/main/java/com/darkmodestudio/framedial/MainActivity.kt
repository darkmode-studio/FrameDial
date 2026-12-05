package com.darkmodestudio.framedial

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Share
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.frame.FrameExtractor
import com.darkmodestudio.framedial.engine.FrameSharpnessScanner
import com.darkmodestudio.framedial.engine.ScanMode
import com.darkmodestudio.framedial.engine.ScanResult
import com.darkmodestudio.framedial.ui.components.RotaryFrameDial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
            MaterialTheme(colorScheme = darkColorScheme()) {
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

    var videoUri by remember { mutableStateOf(initialUri) }
    var scanResult by remember { mutableStateOf<ScanResult?>(null) }
    var scanProgress by remember { mutableFloatStateOf(0f) }
    var isScanning by remember { mutableStateOf(false) }
    var scanMode by remember { mutableStateOf(ScanMode.PORTRAIT_HERO) }

    var currentFrame by remember { mutableIntStateOf(0) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    val frameCache = remember { LruCache<Int, Bitmap>(30) }
    var extractor by remember { mutableStateOf<FrameExtractor?>(null) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            videoUri = uri
            zoomScale = 1f; panX = 0f; panY = 0f
        }
    }

    LaunchedEffect(videoUri, scanMode) {
        val uri = videoUri ?: return@LaunchedEffect
        frameCache.evictAll()
        extractor?.release()
        extractor = FrameExtractor(context, FrameExtractor.Configuration.Builder().build()).apply {
            setMediaItem(MediaItem.fromUri(uri), emptyList())
        }

        isScanning = true
        scanProgress = 0f
        val res = scanner.scanVideo(uri, mode = scanMode) { p -> scanProgress = p }
        scanResult = res
        isScanning = false

        val bestFrame = res.heroPeaks.maxByOrNull { it.combinedScore }?.frameIndex ?: 0
        currentFrame = bestFrame
    }

    LaunchedEffect(currentFrame, videoUri, scanResult) {
        val ext = extractor ?: return@LaunchedEffect
        val fps = scanResult?.fps ?: 30f
        val cached = frameCache.get(currentFrame)
        if (cached != null) {
            previewBitmap = cached
            return@LaunchedEffect
        }
        val tsUs = ((currentFrame / fps) * 1_000_000L).toLong()
        val bmp = withContext(Dispatchers.IO) {
            runCatching { ext.getFrame(tsUs).get().bitmap }.getOrNull()
        }
        if (bmp != null) {
            frameCache.put(currentFrame, bmp)
            previewBitmap = bmp
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            extractor?.release()
            scanner.close()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF14161A))
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("FrameDial", color = Color(0xFFF0F4F8), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = scanMode == ScanMode.PORTRAIT_HERO,
                    onClick = {
                        scanMode = if (scanMode == ScanMode.PORTRAIT_HERO) ScanMode.PURE_SHARPNESS else ScanMode.PORTRAIT_HERO
                    },
                    label = { Text(if (scanMode == ScanMode.PORTRAIT_HERO) "Portrait Hero" else "Pure Sharp") }
                )
                IconButton(onClick = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                }) {
                    Icon(Icons.Rounded.VideoLibrary, contentDescription = "Pick Video", tint = Color(0xFF4CC9F0))
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF0B0D10))
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        zoomScale = (zoomScale * zoom).coerceIn(1f, 4f)
                        if (zoomScale > 1f) {
                            panX += pan.x
                            panY += pan.y
                        } else {
                            panX = 0f; panY = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            val bmp = previewBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Video Frame",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panX,
                            translationY = panY
                        )
                )
            } else if (videoUri == null) {
                FilledTonalButton(onClick = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                }) {
                    Text("Select Video to Scan")
                }
            }

            if (isScanning) {
                LinearProgressIndicator(
                    progress = { scanProgress },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        val peaks = scanResult?.heroPeaks.orEmpty()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                enabled = peaks.isNotEmpty(),
                onClick = {
                    val prev = peaks.lastOrNull { it.frameIndex < currentFrame } ?: peaks.last()
                    currentFrame = prev.frameIndex
                }
            ) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = null)
                Text("Prev Peak")
            }

            Text(
                text = if (peaks.isNotEmpty()) "${peaks.size} Blur-Free Peaks" else "Ready",
                color = Color(0xFFFFBE3C),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )

            OutlinedButton(
                enabled = peaks.isNotEmpty(),
                onClick = {
                    val next = peaks.firstOrNull { it.frameIndex > currentFrame } ?: peaks.first()
                    currentFrame = next.frameIndex
                }
            ) {
                Text("Next Peak")
                Icon(Icons.Rounded.ChevronRight, contentDescription = null)
            }
        }

        Spacer(Modifier.height(8.dp))

        RotaryFrameDial(
            currentFrame = currentFrame,
            totalFrames = scanResult?.totalFrames ?: 1,
            fps = scanResult?.fps ?: 30f,
            normalizedScores = scanResult?.allNormalizedScores.orEmpty(),
            onFrameChanged = { currentFrame = it }
        )

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(
                modifier = Modifier.weight(1f).height(52.dp),
                enabled = previewBitmap != null,
                onClick = {
                    val bmp = previewBitmap ?: return@Button
                    scope.launch {
                        val savedUri = savePngToGallery(context, bmp, currentFrame)
                        Toast.makeText(
                            context,
                            if (savedUri != null) "Saved F$currentFrame PNG" else "Save failed",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            ) {
                Icon(Icons.Rounded.CameraAlt, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Capture PNG")
            }

            FilledTonalButton(
                modifier = Modifier.height(52.dp),
                enabled = previewBitmap != null,
                onClick = {
                    val bmp = previewBitmap ?: return@FilledTonalButton
                    scope.launch {
                        val savedUri = savePngToGallery(context, bmp, currentFrame) ?: return@launch
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, savedUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(share, "Send to Studio"))
                    }
                }
            ) {
                Icon(Icons.Rounded.Share, contentDescription = "Share")
            }
        }
    }
}

private suspend fun savePngToGallery(
    context: android.content.Context,
    bitmap: Bitmap,
    frameIndex: Int
): Uri? = withContext(Dispatchers.IO) {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "FrameDial_F${frameIndex}_${System.currentTimeMillis()}.png")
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
