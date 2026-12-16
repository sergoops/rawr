package com.rawr.camera.vendorvideo

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Separate Vendor Video screen (outside CaptureMode); entered from the mode selector of the main camera screen. */
class VendorVideoActivity : ComponentActivity() {
    private lateinit var viewModel: VendorVideoViewModel

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> viewModel.onCameraPermission(granted) }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.toggleRecording(currentRotationDegrees())
        else viewModel.reportError("Microphone permission required")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        viewModel = ViewModelProvider(this)[VendorVideoViewModel::class.java]
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.onCameraPermission(true)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
        viewModel.updateDisplayRotation(currentRotationDegrees())
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VendorVideoScreen(
                    viewModel = viewModel,
                    rotationDegrees = ::currentRotationDegrees,
                    requestAudioPermission = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onClose = { finish() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.updateDisplayRotation(currentRotationDegrees())
        viewModel.onHostStart()
    }

    override fun onResume() {
        super.onResume()
        viewModel.updateDisplayRotation(currentRotationDegrees())
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        viewModel.updateDisplayRotation(currentRotationDegrees())
    }

    override fun onStop() {
        viewModel.onHostStop()
        super.onStop()
    }

    private fun currentRotationDegrees(): Int = when (display?.rotation ?: Surface.ROTATION_0) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
}

@Composable
private fun VendorVideoScreen(
    viewModel: VendorVideoViewModel,
    rotationDegrees: () -> Int,
    requestAudioPermission: () -> Unit,
    onClose: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    BackHandler { onClose() }
    LaunchedEffect(state.savedMessage) {
        state.savedMessage?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearSavedMessage()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            viewModel.onPreviewAvailable(st)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit
                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            viewModel.onPreviewDestroyed()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                    addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                        (view as? TextureView)?.setTransform(
                            previewTransform(view.width, view.height, state.previewRotationDegrees, state.mirror)
                        )
                    }
                }
            },
            update = { view ->
                if (view.width > 0 && view.height > 0) {
                    view.setTransform(previewTransform(view.width, view.height, state.previewRotationDegrees, state.mirror))
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onClose, modifier = Modifier.testTag("vendor_video_close")) {
                    Text("Close", color = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text("Vendor Video", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    Text(
                        state.lens?.let { lens -> "${lens.label} · ${state.mode?.label ?: ""}" } ?: "No profile",
                        color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp
                    )
                }
                Text("HEVC · 8-bit", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            if (!state.profileAvailable) {
                Column(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.8f)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Vendor Video is not available on this device", color = Color.White, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onClose) { Text("Close") }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.68f)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Available base lenses from the vendor catalog (high-res RAW lenses never appear here).
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        state.lenses.forEach { lens ->
                            val selected = state.lens?.id == lens.id
                            val enabled = !state.recording && !state.busy && !state.busy
                            Box(
                                Modifier.testTag("vendor_video_lens_${lens.id}")
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (selected) Color.White else Color.White.copy(alpha = 0.14f))
                                    .clickable(enabled = enabled) { viewModel.selectLens(lens.id) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    lens.label,
                                    color = if (selected) Color.Black else Color.White,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        state.modes.forEach { mode ->
                            val selected = state.mode?.id == mode.id
                            val enabled = !state.recording && !state.busy
                            Box(
                                Modifier.testTag("vendor_video_mode_${mode.id}")
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) Color(0xFFE53935) else Color.White.copy(alpha = 0.14f))
                                    .clickable(enabled = enabled) { viewModel.selectMode(mode.id) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    mode.label,
                                    color = Color.White,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                    val mode = state.mode
                    if (mode != null) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Bitrate", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                            Slider(
                                value = state.bitrateMbps.toFloat(),
                                onValueChange = { viewModel.setBitrateMbps(it.roundToInt()) },
                                valueRange = state.bitrateRange.first.toFloat()..state.bitrateRange.last.toFloat(),
                                enabled = !state.recording && !state.busy,
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                            )
                            Text("${state.bitrateMbps} Mbps", color = Color.White, fontSize = 12.sp)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (state.audioLabel.isEmpty()) "Audio: shared video settings" else "Audio: ${state.audioLabel}",
                            color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp, modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(1.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            if (state.recording || state.busy) {
                                Text(
                                    if (state.recording) formatElapsed(state.elapsedMs)
                                    else state.status.ifEmpty { "Please wait" },
                                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium
                                )
                            }
                        }
                        Box(
                            Modifier.testTag("vendor_video_record")
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(
                                    if (state.busy) Color.Gray
                                    else if (state.recording) Color(0xFFE53935)
                                    else Color.White
                                )
                                .clickable(enabled = !state.busy) {
                                    if (state.recording || state.busy) {
                                        viewModel.toggleRecording(rotationDegrees())
                                    } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        viewModel.toggleRecording(rotationDegrees())
                                    } else {
                                        requestAudioPermission()
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (state.recording) {
                                Box(Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)).background(Color.White))
                            } else {
                                Box(Modifier.size(56.dp).clip(CircleShape).background(Color(0xFFE53935)))
                            }
                        }
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
        state.error?.let { message ->
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                Card(Modifier.padding(24.dp)) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Vendor Video", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        Spacer(Modifier.height(10.dp))
                        Text(message, modifier = Modifier.testTag("vendor_video_error"), textAlign = TextAlign.Center)
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick = { viewModel.retryPreview() }) { Text("Retry") }
                            Button(onClick = onClose) { Text("Close") }
                        }
                    }
                }
            }
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
}

/** Center-crop preview transform for a 1920x1080 TextureView buffer with display rotation and front mirror. */
private fun previewTransform(viewWidth: Int, viewHeight: Int, rotationDegrees: Int, mirror: Boolean): Matrix {
    val matrix = Matrix()
    if (viewWidth <= 0 || viewHeight <= 0) return matrix
    val bufferWidth = 1920f
    val bufferHeight = 1080f
    val cx = viewWidth / 2f
    val cy = viewHeight / 2f
    // Undo TextureView's default stretch of the buffer to the view bounds.
    matrix.postScale(bufferWidth / viewWidth, bufferHeight / viewHeight, cx, cy)
    matrix.postRotate(rotationDegrees.toFloat(), cx, cy)
    val rotated = rotationDegrees == 90 || rotationDegrees == 270
    val shownWidth = if (rotated) bufferHeight else bufferWidth
    val shownHeight = if (rotated) bufferWidth else bufferHeight
    val scale = max(viewWidth / shownWidth, viewHeight / shownHeight)
    matrix.postScale(scale, scale, cx, cy)
    if (mirror) matrix.postScale(-1f, 1f, cx, cy)
    return matrix
}
