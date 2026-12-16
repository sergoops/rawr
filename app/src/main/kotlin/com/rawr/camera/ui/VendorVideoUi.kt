package com.rawr.camera.ui

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rawr.camera.model.Orientation
import com.rawr.camera.ui.controls.VideoRecordTimer
import com.rawr.camera.vendorvideo.VendorVideoTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** High-frequency vendor readouts kept apart from [com.rawr.camera.vendorvideo.VendorVideoUiState]. */
class VendorVideoLive(
    val telemetry: StateFlow<VendorVideoTelemetry> = MutableStateFlow(VendorVideoTelemetry()),
    val elapsedMs: StateFlow<Long> = MutableStateFlow(0L)
)

/** Actions the shared capture screen sends to the activity-scoped vendor video controller. */
class VendorVideoCallbacks(
    val onEnterMode: () -> Unit = {},
    val onExitMode: () -> Unit = {},
    val onPreviewAvailable: (Surface) -> Unit = {},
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

/**
 * Vendor camera preview in a dedicated SurfaceView layer, like rawr Photo/Video. Camera2 writes frames
 * straight into the SurfaceView buffer queue, so Compose overlays and their recompositions never gate
 * camera frame presentation.
 */
@Composable
internal fun VendorVideoPreview(
    callbacks: VendorVideoCallbacks,
    modifier: Modifier = Modifier
) {
    val currentCallbacks = rememberUpdatedState(callbacks)
    val context = LocalContext.current
    val view = remember {
        SurfaceView(context).apply {
            setZOrderOnTop(false)
            holder.setFixedSize(1920, 1080)
        }
    }
    DisposableEffect(view) {
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                android.util.Log.i(
                    "RawrVendorPreview",
                    "SURFACE_CREATED view=${view.width}x${view.height} buffer=${holder.surface}"
                )
                currentCallbacks.value.onPreviewAvailable(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                android.util.Log.i("RawrVendorPreview", "SURFACE_CHANGED ${width}x$height")
                currentCallbacks.value.onPreviewAvailable(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                android.util.Log.i("RawrVendorPreview", "SURFACE_DESTROYED view=${view.width}x${view.height}")
                currentCallbacks.value.onPreviewDestroyed()
            }
        }
        view.holder.addCallback(callback)
        onDispose {
            view.holder.removeCallback(callback)
            currentCallbacks.value.onPreviewDestroyed()
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
}

/** Floating recording timer read only by this leaf composable, so ticks never recompose the screen. */
@Composable
internal fun VendorRecordTimer(
    elapsedMs: StateFlow<Long>,
    orientation: Orientation,
    modifier: Modifier = Modifier
) {
    val elapsed by elapsedMs.collectAsStateWithLifecycle()
    VideoRecordTimer(
        status = formatVendorElapsed(elapsed),
        dropped = null,
        orientation = orientation,
        modifier = modifier,
        showDropCount = false
    )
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

/** Same bottom strip as the stock modes, collected here so telemetry updates only recompose this strip. */
@Composable
internal fun VendorVideoMonitor(telemetry: StateFlow<VendorVideoTelemetry>) {
    val current by telemetry.collectAsStateWithLifecycle()
    VendorVideoMonitorValue(current)
}

@Composable
private fun VendorVideoMonitorValue(telemetry: VendorVideoTelemetry) {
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
