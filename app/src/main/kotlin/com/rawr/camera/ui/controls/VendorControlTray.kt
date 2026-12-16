package com.rawr.camera.ui.controls

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.rawr.camera.architecture.CaptureDispatch
import com.rawr.camera.architecture.SetCaptureMode
import com.rawr.camera.model.CaptureMode
import com.rawr.camera.model.CaptureUiState
import com.rawr.camera.model.ControlArrangement
import com.rawr.camera.model.Orientation
import com.rawr.camera.model.TrayRow
import com.rawr.camera.model.VideoControlState
import com.rawr.camera.ui.CaptureButton
import com.rawr.camera.ui.CaptureColors
import com.rawr.camera.ui.CaptureTestTags
import com.rawr.camera.ui.CaptureText
import com.rawr.camera.ui.LabelColor
import com.rawr.camera.ui.VendorVideoCallbacks
import com.rawr.camera.vendorvideo.VendorVideoMode
import com.rawr.camera.vendorvideo.VendorVideoUiState

/**
 * Height reserved for the embedded Vendor tray. Same tokens as the rawr Video tray: a lens row, the shutter cluster
 * and the footer, spread by [EvenTray] over the viewfinder.
 */
internal val VendorTrayHeight = trayMinHeight(
    heights = listOf(CameraRowHeight, ClusterBoxHeight, FooterHeight),
    insets = listOf(LensInsets, ClusterInsets, FooterInsetsWithGallery),
    minGap = TrayMinGap
)

/**
 * Shared Photo / Video / Vendor mode selector used by both the rawr tray and the Vendor tray, so the mode switch
 * keeps the same buttons and geometry in every mode.
 */
@Composable
internal fun ModeSelectorRow(
    activeMode: CaptureMode,
    vendorActive: Boolean,
    vendorAvailable: Boolean,
    locked: Boolean,
    overlay: Boolean,
    mutedLabel: Color,
    onSelectMode: (CaptureMode) -> Unit,
    onEnterVendor: () -> Unit,
    onExitVendor: () -> Unit
) {
    Row(
        Modifier.testTag(CaptureTestTags.MODE_SELECTOR),
        horizontalArrangement = Arrangement.spacedBy(ModeButtonGap)
    ) {
        CaptureMode.entries.forEach { mode ->
            val active = !vendorActive && activeMode == mode
            CaptureButton(
                tag = CaptureTestTags.captureMode(mode.name),
                description = "${mode.name} mode",
                active = active,
                role = Role.Tab,
                enabled = !locked,
                modifier = Modifier.widthIn(min = ModeButtonWidth).fillMaxHeight(),
                onClick = {
                    if (!active) {
                        if (vendorActive) onExitVendor()
                        onSelectMode(mode)
                    }
                }
            ) {
                CaptureText(
                    mode.name, if (active) LabelColor else mutedLabel, Orientation.Portrait,
                    overPreview = overlay
                )
                if (active) {
                    Box(
                        Modifier.align(Alignment.Center).offset(y = 10.dp)
                            .size(width = 6.dp, height = 1.dp).background(CaptureColors.Accent)
                    )
                }
            }
        }
        if (vendorAvailable) {
            CaptureButton(
                tag = "vendor_video_mode_button",
                description = "Vendor Video mode",
                active = vendorActive,
                role = Role.Tab,
                enabled = vendorActive || !locked,
                modifier = Modifier.widthIn(min = ModeButtonWidth).fillMaxHeight(),
                onClick = { if (!vendorActive) onEnterVendor() }
            ) {
                CaptureText(
                    "Vendor", if (vendorActive) LabelColor else mutedLabel, Orientation.Portrait,
                    overPreview = overlay
                )
                if (vendorActive) {
                    Box(
                        Modifier.align(Alignment.Center).offset(y = 10.dp)
                            .size(width = 6.dp, height = 1.dp).background(CaptureColors.Accent)
                    )
                }
            }
        }
    }
}

/**
 * Embedded Vendor mode controls: the same overlay tray structure as rawr Video — lens rail, shutter cluster with
 * resolution above FPS on the right, record button in the centre, and the shared footer selector and thumbnail.
 */
@Composable
internal fun VendorControlTray(
    state: CaptureUiState,
    dispatch: CaptureDispatch,
    vendor: VendorVideoUiState,
    callbacks: VendorVideoCallbacks,
    latestImageUri: Uri?,
    onOpenLatestImage: () -> Unit,
    onOpenRenderer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val locked = vendor.busy || vendor.recording
    val overlay = true
    val muted = PreviewLabelMuted
    // Same shutter spacing as the default rawr Video cluster so the right-hand controls sit where Video's do.
    val center = ControlArrangement.Default.shutterSpacing.centerDp.dp
    EvenTray(modifier = modifier.fillMaxWidth()) {
        VendorLensRail(
            vendor = vendor,
            locked = locked,
            overlay = overlay,
            onSelectLens = callbacks.onSelectLens,
            modifier = Modifier.fillMaxWidth().height(CameraRowHeight)
                .trayBlock(LensInsets.top, LensInsets.bottom, TrayRow.Lenses)
        )
        Box(
            Modifier.fillMaxWidth()
                .trayBlock(ClusterInsets.top, ClusterInsets.bottom, TrayRow.Shutter)
                .height(ClusterBoxHeight)
        ) {
            Canvas(Modifier.fillMaxSize()) { drawClusterDividers(left = 0, right = 2, center = center) }
            Row(
                Modifier.align(Alignment.Center).fillMaxHeight().width(ClusterSlotWidth * 2 + center),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Rawr Video has slots on both sides; keep the left column's room so the shutter stays centred.
                Spacer(Modifier.width(ClusterSlotWidth))
                Box(Modifier.width(center), contentAlignment = Alignment.Center) {
                    VideoRecordButton(
                        state = VideoControlState(recording = vendor.recording, busy = vendor.busy),
                        orientation = state.orientation,
                        onClick = callbacks.onToggleRecording
                    )
                }
                Column(
                    Modifier.width(ClusterSlotWidth),
                    verticalArrangement = Arrangement.spacedBy(ClusterRowGap)
                ) {
                    VendorResolutionButton(
                        vendor, locked, overlay, state.orientation, callbacks.onSelectMode,
                        Modifier.fillMaxWidth().height(ClusterSlotHeight)
                    )
                    VendorFpsButton(
                        vendor, locked, overlay, state.orientation, callbacks.onSelectMode,
                        Modifier.fillMaxWidth().height(ClusterSlotHeight)
                    )
                }
            }
        }
        Box(
            Modifier.fillMaxWidth()
                .trayBlock(FooterInsetsWithGallery.top, FooterInsetsWithGallery.bottom)
                .height(FooterHeight)
        ) {
            Box(
                Modifier.align(Alignment.CenterStart).width(SideColumnWidth),
                contentAlignment = Alignment.Center
            ) {
                Thumbnail(
                    state, latestImageUri, onOpenLatestImage, Modifier,
                    onLongClick = onOpenRenderer,
                    enabled = !locked
                )
            }
            Box(Modifier.align(Alignment.Center)) {
                ModeSelectorRow(
                    activeMode = state.captureMode,
                    vendorActive = true,
                    vendorAvailable = true,
                    locked = locked,
                    overlay = overlay,
                    mutedLabel = muted,
                    onSelectMode = { dispatch(SetCaptureMode(it)) },
                    onEnterVendor = {},
                    onExitVendor = callbacks.onExitMode
                )
            }
        }
    }
}

@Composable
private fun VendorLensRail(
    vendor: VendorVideoUiState,
    locked: Boolean,
    overlay: Boolean,
    onSelectLens: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = PreviewLabelMuted
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items(vendor.lenses, key = { it.id }) { lens ->
            val active = vendor.lens?.id == lens.id
            CaptureButton(
                tag = "vendor_video_lens_${lens.id}",
                description = "Lens ${lens.label}",
                active = active,
                role = Role.RadioButton,
                enabled = !locked,
                modifier = Modifier.widthIn(min = 48.dp, max = 170.dp).height(CameraRowHeight),
                onClick = { if (!active) onSelectLens(lens.id) }
            ) {
                CaptureText(
                    lens.label, tint, Orientation.Portrait, Modifier.padding(horizontal = 8.dp),
                    size = 15, overPreview = overlay, emphasized = active,
                    glow = if (active) CaptureColors.Accent else null
                )
            }
        }
    }
}

@Composable
private fun VendorResolutionButton(
    vendor: VendorVideoUiState,
    locked: Boolean,
    overlay: Boolean,
    orientation: Orientation,
    onSelectMode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val current = vendor.mode
    val next = nextResolutionMode(vendor)
    val label = current?.resolutionLabel().orEmpty()
    CaptureButton(
        tag = CaptureTestTags.VIDEO_RESOLUTION,
        description = "Video resolution $label",
        enabled = !locked && current != null,
        modifier = modifier,
        onClick = {
            if (next != null && next.id != current?.id) onSelectMode(next.id)
        }
    ) {
        CaptureText(
            label, if (locked) PreviewLabelMuted else LabelColor, orientation,
            size = 11, maxLines = 2, overPreview = overlay
        )
    }
}

@Composable
private fun VendorFpsButton(
    vendor: VendorVideoUiState,
    locked: Boolean,
    overlay: Boolean,
    orientation: Orientation,
    onSelectMode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val current = vendor.mode
    val next = nextFpsMode(vendor)
    val label = current?.fps?.let { "$it FPS" }.orEmpty()
    CaptureButton(
        tag = CaptureTestTags.VIDEO_FPS,
        description = "Video frame rate ${current?.fps ?: 0} fps",
        enabled = !locked && current != null,
        modifier = modifier,
        onClick = {
            if (next != null && next.id != current?.id) onSelectMode(next.id)
        }
    ) {
        CaptureText(
            label, if (locked) PreviewLabelMuted else LabelColor, orientation,
            size = 11, overPreview = overlay
        )
    }
}

private fun VendorVideoMode.resolutionLabel(): String = when {
    width >= 3840 && height >= 2160 -> "4K"
    else -> "${height}p"
}

private fun nextResolutionMode(vendor: VendorVideoUiState): VendorVideoMode? {
    val current = vendor.mode ?: vendor.modes.firstOrNull() ?: return null
    val groups = vendor.modes.groupBy { it.width to it.height }.toList()
    if (groups.size <= 1) return current
    val index = groups.indexOfFirst { it.first == (current.width to current.height) }
    val next = groups[(index + 1) % groups.size].second
    return next.firstOrNull { it.fps == current.fps } ?: next.firstOrNull()
}

private fun nextFpsMode(vendor: VendorVideoUiState): VendorVideoMode? {
    val current = vendor.mode ?: return null
    val sameResolution = vendor.modes
        .filter { it.width == current.width && it.height == current.height }
        .sortedBy { it.fps }
    if (sameResolution.size <= 1) return current
    val index = sameResolution.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
    return sameResolution[(index + 1) % sameResolution.size]
}
