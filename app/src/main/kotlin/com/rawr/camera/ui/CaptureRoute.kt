package com.rawr.camera.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rawr.camera.architecture.CaptureFilmEvent
import com.rawr.camera.architecture.CaptureQuickEvent
import com.rawr.camera.model.ViewfinderQuickState
import com.rawr.camera.architecture.CaptureScreenController
import com.rawr.camera.architecture.SetOrientation
import com.rawr.camera.integration.RawPreviewCoordinator
import com.rawr.camera.model.FilmSimQuickState
import com.rawr.camera.model.RenderProfileQuickState
import com.rawr.camera.model.controlProjection
import com.rawr.camera.model.monitorProjection
import com.rawr.camera.vendorvideo.VendorVideoUiState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.rawr.camera.ui.controls.VideoControlState
import com.rawr.camera.ui.viewfinder.ExposureMonitor
import com.rawr.camera.ui.viewfinder.FaceBoxes

@Composable
fun CaptureRoute(
    controller: CaptureScreenController,
    previewCoordinator: RawPreviewCoordinator,
    renderProfiles: RenderProfileQuickState,
    onSelectRenderProfile: (com.rawr.camera.model.RenderProfileSelection) -> Unit,
    onOpenSettings: () -> Unit,
    latestImageUri: Uri? = null,
    onOpenLatestImage: () -> Unit,
    onOpenRenderer: () -> Unit,
    onOpenFilmSimSettings: () -> Unit,
    onOpenMultiframeSettings: () -> Unit = {},
    onOpenLensSettings: (String) -> Unit = {},
    filmQuick: FilmSimQuickState? = null,
    onFilmEvent: (CaptureFilmEvent) -> Unit,
    quick: ViewfinderQuickState = ViewfinderQuickState(),
    onQuickEvent: (CaptureQuickEvent) -> Unit = {},
    videoControls: VideoControlState = VideoControlState(),
    onToggleVideoRecording: () -> Unit,
    vendorActive: Boolean = false,
    vendorState: VendorVideoUiState = VendorVideoUiState(),
    vendorCallbacks: VendorVideoCallbacks = VendorVideoCallbacks(),
    vendorLive: VendorVideoLive = VendorVideoLive()
) {
    val controlFlow = androidx.compose.runtime.remember(controller) {
        controller.state.map { it.controlProjection().withoutLiveReadouts() }.distinctUntilChanged()
    }
    val initialControls = androidx.compose.runtime.remember(controller) { controller.state.value.controlProjection().withoutLiveReadouts() }
    val state by controlFlow.collectAsStateWithLifecycle(initialControls)
    // Read only by the controls that show them, so a camera result does not recompose the screen.
    val liveFlow = androidx.compose.runtime.remember(controller) {
        controller.state.map { it.liveReadouts() }.distinctUntilChanged()
    }
    val live = liveFlow.collectAsStateWithLifecycle(controller.state.value.liveReadouts())
    val monitor: @Composable () -> Unit = androidx.compose.runtime.remember(controller) {
        {
            val monitorFlow = androidx.compose.runtime.remember(controller) {
                controller.state.map { it.monitorProjection() }.distinctUntilChanged()
            }
            val initialMonitor = androidx.compose.runtime.remember(controller) { controller.state.value.monitorProjection() }
            val readouts by monitorFlow.collectAsStateWithLifecycle(initialMonitor)
            ExposureMonitor(readouts)
        }
    }
    var deviceRotationDegrees by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableIntStateOf(previewCoordinator.captureDeviceRotationDegrees)
    }
    val preview = androidx.compose.runtime.remember(previewCoordinator, deviceRotationDegrees) {
        CapturePreview(
            nativeContent = true,
            deviceRotationDegrees = deviceRotationDegrees,
            content = { RawPreviewSurface(previewCoordinator, it) },
            faceOverlay = {
                val faceFlow = androidx.compose.runtime.remember(controller) {
                    controller.state.map { it.faceDetections }.distinctUntilChanged()
                }
                val initialFaces = androidx.compose.runtime.remember(controller) { controller.state.value.faceDetections }
                val faces by faceFlow.collectAsStateWithLifecycle(initialFaces)
                FaceBoxes(faces)
            },
            onScopePresentation = { scopes ->
                val types = IntArray(3)
                val modes = IntArray(3)
                val rotations = IntArray(3)
                val rects = FloatArray(15)
                scopes.take(3).forEachIndexed { index, scope ->
                    types[index] = if (scope.type == com.rawr.camera.model.ScopeType.Waveform) 1 else 2
                    modes[index] = if (scope.type != com.rawr.camera.model.ScopeType.Waveform) 0 else when (scope.mode) {
                        com.rawr.camera.model.WaveformMode.Luma -> 0
                        com.rawr.camera.model.WaveformMode.RgbOverlay -> 1
                        com.rawr.camera.model.WaveformMode.RgbParade -> 2
                    }
                    rotations[index] = scope.quarterTurns
                    rects[index * 5] = scope.x
                    rects[index * 5 + 1] = scope.y
                    rects[index * 5 + 2] = scope.width
                    rects[index * 5 + 3] = scope.height
                    rects[index * 5 + 4] = scope.cornerFraction
                }
                previewCoordinator.setScopePresentationState(types, modes, rotations, rects)
            }
        )
    }
    val vendorPreview = CapturePreview(
        nativeContent = true,
        deviceRotationDegrees = vendorState.previewRotationDegrees,
        content = { VendorVideoPreview(vendorCallbacks, it) },
        faceOverlay = {},
        onScopePresentation = {}
    )
    DeviceOrientationEffect(
        onOrientationChanged = { orientation -> controller.dispatch(SetOrientation(orientation)) },
        onDeviceRotationChanged = {
            previewCoordinator.setCaptureDeviceRotationDegrees(it)
            deviceRotationDegrees = it
            vendorCallbacks.onDeviceRotationChanged(it)
        }
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalLiveReadouts provides live) {
    CaptureScreen(
        state = state,
        dispatch = controller::dispatch,
        preview = if (vendorActive) vendorPreview else preview,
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
        vendorLive = vendorLive
    )
    }
}
