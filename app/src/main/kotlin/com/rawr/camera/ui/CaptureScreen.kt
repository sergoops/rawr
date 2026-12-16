package com.rawr.camera.ui

import androidx.compose.material3.MaterialTheme
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.rawr.camera.architecture.CaptureDispatch
import com.rawr.camera.architecture.CaptureFilmEvent
import com.rawr.camera.architecture.CaptureQuickEvent
import com.rawr.camera.model.ViewfinderQuickState
import com.rawr.camera.model.CaptureUiState
import com.rawr.camera.model.FilmSimQuickState
import com.rawr.camera.model.RenderProfileQuickState
import com.rawr.camera.model.monitorProjection
import com.rawr.camera.ui.controls.VideoControlState
import com.rawr.camera.ui.viewfinder.ExposureMonitor
import com.rawr.camera.vendorvideo.VendorVideoUiState

@Composable
fun CaptureScreen(
    state: CaptureUiState,
    dispatch: CaptureDispatch,
    modifier: Modifier = Modifier,
    preview: CapturePreview = CapturePreview(),
    monitor: @Composable () -> Unit = { ExposureMonitor(state.monitorProjection()) },
    renderProfiles: RenderProfileQuickState = RenderProfileQuickState(),
    onSelectRenderProfile: (com.rawr.camera.model.RenderProfileSelection) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    latestImageUri: Uri? = null,
    onOpenLatestImage: () -> Unit = {},
    onOpenRenderer: () -> Unit = {},
    onOpenFilmSimSettings: () -> Unit = {},
    onOpenMultiframeSettings: () -> Unit = {},
    onOpenLensSettings: (String) -> Unit = {},
    filmQuick: FilmSimQuickState? = null,
    onFilmEvent: (CaptureFilmEvent) -> Unit = {},
    quick: ViewfinderQuickState = ViewfinderQuickState(),
    onQuickEvent: (CaptureQuickEvent) -> Unit = {},
    videoControls: VideoControlState = VideoControlState(),
    onToggleVideoRecording: () -> Unit = {},
    vendorActive: Boolean = false,
    vendorState: VendorVideoUiState = VendorVideoUiState(),
    vendorCallbacks: VendorVideoCallbacks = VendorVideoCallbacks(),
    vendorLive: VendorVideoLive = VendorVideoLive()
) {
    val haptics = rememberCaptureHaptics()
    val accent = Color(quick.arrangement.glow.argb)
    CaptureScaleProvider {
    CompositionLocalProvider(
        LocalControlSurfaceStyle provides state.controlSurfaceStyle,
        LocalCaptureHaptics provides haptics,
        LocalCaptureAccent provides accent,
        LocalGlowStyle provides quick.arrangement.glowStyle
    ) {
        CaptureStateHaptics(state)
        // Material parts of the screen (menus, switches) use the chosen accent too.
        MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = accent, secondary = CaptureColors.AccentSoft)) {
        Surface(modifier.fillMaxSize(), color = Color.Black) {
            PhysicalCaptureLayout(
                state = state,
                dispatch = dispatch,
                preview = preview,
                monitor = monitor,
                renderProfiles = renderProfiles,
                onSelectRenderProfile = onSelectRenderProfile,
                onOpenSettings = onOpenSettings,
                latestImageUri = latestImageUri,
                onOpenLatestImage = onOpenLatestImage,
                onOpenRenderer = onOpenRenderer,
                onOpenFilmSimSettings = onOpenFilmSimSettings,
                onOpenMultiframeSettings = onOpenMultiframeSettings,
                onOpenLensSettings = onOpenLensSettings,
                filmQuick = filmQuick,
                onFilmEvent = onFilmEvent,
                quick = quick,
                onQuickEvent = onQuickEvent,
                videoControls = videoControls,
                onToggleVideoRecording = onToggleVideoRecording,
                vendorActive = vendorActive,
                vendorState = vendorState,
                vendorCallbacks = vendorCallbacks,
                vendorLive = vendorLive,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
            )
        }
        }
    }
    }
}
