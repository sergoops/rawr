package com.rawr.camera.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rawr.camera.model.Orientation
import com.rawr.camera.vendorvideo.VendorVideoUiState
import java.util.Locale
import kotlin.math.max

/** Actions the shared capture screen sends to the activity-scoped vendor video controller. */
class VendorVideoCallbacks(
    val onEnterMode: () -> Unit = {},
    val onExitMode: () -> Unit = {},
    val onPreviewAvailable: (SurfaceTexture) -> Unit = {},
    val onPreviewDestroyed: () -> Unit = {},
    val onSelectLens: (String) -> Unit = {},
    val onSelectMode: (String) -> Unit = {},
    val onToggleRecording: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onDeviceRotationChanged: (Int) -> Unit = {}
)

internal fun formatVendorElapsed(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
}

/** Vendor camera preview dropped into the rawr viewfinder frame; the same TextureView crop math as the old screen. */
@Composable
internal fun VendorVideoPreview(
    vendor: VendorVideoUiState,
    callbacks: VendorVideoCallbacks,
    modifier: Modifier = Modifier
) {
    val currentVendor = rememberUpdatedState(vendor)
    val currentCallbacks = rememberUpdatedState(callbacks)
    val lifecycleOwner = LocalLifecycleOwner.current
    var surfaceEpoch by remember { mutableIntStateOf(0) }
    var recreateOnStart by remember { mutableStateOf(false) }
    // TextureView resets its SurfaceTexture default buffer size to the view dimensions when it reattaches to a
    // window after onStop. A new TextureView on the next start delivers onSurfaceTextureAvailable again, letting
    // the controller set the 1920x1080 stream size before the vendor camera session is configured.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> recreateOnStart = true
                Lifecycle.Event.ON_START -> if (recreateOnStart) {
                    recreateOnStart = false
                    surfaceEpoch++
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    key(surfaceEpoch) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                TextureView(context).apply {
                    val view = this
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                            android.util.Log.i("RawrVendorPreview", "AVAILABLE ${width}x$height rotation=${currentVendor.value.previewRotationDegrees}")
                            currentCallbacks.value.onPreviewAvailable(surface)
                            updatePreviewTransform(view, currentVendor.value.previewRotationDegrees, currentVendor.value.mirror)
                        }

                        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                            android.util.Log.i("RawrVendorPreview", "SIZE_CHANGED ${width}x$height rotation=${currentVendor.value.previewRotationDegrees}")
                            updatePreviewTransform(view, currentVendor.value.previewRotationDegrees, currentVendor.value.mirror)
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            android.util.Log.i("RawrVendorPreview", "DESTROYED ${view.width}x${view.height}")
                            currentCallbacks.value.onPreviewDestroyed()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        updatePreviewTransform(view, currentVendor.value.previewRotationDegrees, currentVendor.value.mirror)
                    }
                }
            },
            update = { view ->
                updatePreviewTransform(view, vendor.previewRotationDegrees, vendor.mirror)
            }
        )
    }
    DisposableEffect(Unit) {
        onDispose { currentCallbacks.value.onPreviewDestroyed() }
    }
}

private fun updatePreviewTransform(view: TextureView, rotationDegrees: Int, mirror: Boolean) {
    val width = view.width
    val height = view.height
    if (width <= 0 || height <= 0) return
    val signature = "${width}x${height} rot=$rotationDegrees mirror=$mirror"
    if (signature != lastPreviewTransformSignature) {
        lastPreviewTransformSignature = signature
        android.util.Log.i("RawrVendorPreview", "TRANSFORM $signature")
    }
    view.setTransform(previewTransform(width, height, rotationDegrees, mirror))
}
private var lastPreviewTransformSignature = ""

/** Center-crop preview transform for a 1920x1080 TextureView buffer with display rotation and front mirror. */
private fun previewTransform(viewWidth: Int, viewHeight: Int, rotationDegrees: Int, mirror: Boolean): Matrix {
    val matrix = Matrix()
    if (viewWidth <= 0 || viewHeight <= 0) return matrix
    val bufferWidth = 1920f
    val bufferHeight = 1080f
    val cx = viewWidth / 2f
    val cy = viewHeight / 2f
    // Camera2 bakes the sensor orientation into the buffer transform, so TextureView already sees the preview
    // turned upright: its default bounds are the oriented dimensions, not the raw 1920x1080 stream size.
    val rotated = rotationDegrees % 180 != 0
    val shownWidth = if (rotated) bufferHeight else bufferWidth
    val shownHeight = if (rotated) bufferWidth else bufferHeight
    matrix.postScale(shownWidth / viewWidth, shownHeight / viewHeight, cx, cy)
    val contentRotation = ((rotationDegrees + 270) % 360).toFloat()
    matrix.postRotate(contentRotation, cx, cy)
    val scale = max(viewWidth / shownWidth, viewHeight / shownHeight)
    matrix.postScale(scale, scale, cx, cy)
    if (mirror) matrix.postScale(-1f, 1f, cx, cy)
    return matrix
}

/** Error dialog in the rawr surface style: retry the preview, keep editing, or leave Vendor mode. */
@Composable
internal fun VendorErrorOverlay(
    message: String,
    callbacks: VendorVideoCallbacks,
    modifier: Modifier = Modifier
) {
    Box(
        modifier
            .background(Color.Black.copy(alpha = 0.55f))
            .captureClickable(shape = RectangleShape, onClick = {})
            .zIndex(10f),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier.padding(24.dp).widthIn(max = 340.dp),
            colors = CardDefaults.cardColors(containerColor = CaptureColors.Panel),
            border = BorderStroke(1.dp, CaptureColors.StrongLine)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CaptureText("VENDOR VIDEO", LabelColor, Orientation.Portrait, size = 13, emphasized = true)
                Text(
                    message,
                    modifier = Modifier.testTag("vendor_video_error"),
                    color = LabelColor,
                    textAlign = TextAlign.Center
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = callbacks.onRetry,
                        modifier = Modifier.testTag("vendor_video_retry")
                    ) { Text("Retry") }
                    TextButton(
                        onClick = callbacks.onDismissError,
                        modifier = Modifier.testTag("vendor_video_dismiss")
                    ) { Text("Dismiss") }
                    Button(
                        onClick = {
                            callbacks.onDismissError()
                            callbacks.onExitMode()
                        },
                        modifier = Modifier.testTag("vendor_video_exit")
                    ) { Text("Exit") }
                }
            }
        }
    }
}

/** Same bottom strip as the stock modes; vendor Camera2 exposes only applied exposure/focus/frame timing. */
@Composable
internal fun VendorVideoMonitor(telemetry: com.rawr.camera.vendorvideo.VendorVideoTelemetry) {
    val format = com.rawr.camera.model.ExposureFormat
    val unavailable = Color.White.copy(alpha = .45f)
    com.rawr.camera.ui.viewfinder.MonitorStrip(
        listOf(
            com.rawr.camera.ui.viewfinder.MonitorEntry("WB", "—", unavailable),
            com.rawr.camera.ui.viewfinder.MonitorEntry(
                "SS", telemetry.shutterNs?.let(format::formatShutterNs) ?: "—"
            ),
            com.rawr.camera.ui.viewfinder.MonitorEntry("ISO", telemetry.iso?.toString() ?: "—"),
            com.rawr.camera.ui.viewfinder.MonitorEntry(
                "EV", telemetry.ev?.let(format::formatEv) ?: "—"
            ),
            com.rawr.camera.ui.viewfinder.MonitorEntry(
                "FOC", telemetry.focusDiopters?.let(format::formatFocusDistance) ?: "—"
            ),
            com.rawr.camera.ui.viewfinder.MonitorEntry(
                "FPS", telemetry.fps?.let { "%.2f".format(it) } ?: "—"
            ),
            com.rawr.camera.ui.viewfinder.MonitorEntry("BST", "—", unavailable)
        )
    )
}
