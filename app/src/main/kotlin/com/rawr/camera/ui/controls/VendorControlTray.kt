package com.rawr.camera.ui.controls

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import com.rawr.camera.model.Orientation
import com.rawr.camera.model.VideoControlState
import com.rawr.camera.ui.CaptureButton
import com.rawr.camera.ui.CaptureColors
import com.rawr.camera.ui.CaptureTestTags
import com.rawr.camera.ui.CaptureText
import com.rawr.camera.ui.LabelColor
import com.rawr.camera.ui.VendorVideoCallbacks
import com.rawr.camera.vendorvideo.VendorVideoUiState
import kotlin.math.roundToInt

/** Height reserved for the integrated Vendor tray inside the shared capture layout. */
internal val VendorTrayHeight = 232.dp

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

/** Controls of the embedded Vendor mode: same tray tokens, record button, thumbnail and mode selector as rawr. */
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
    Column(
        modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 6.dp),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            Modifier.fillMaxWidth().height(36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                vendor.lenses.forEach { lens ->
                    val active = vendor.lens?.id == lens.id
                    CaptureButton(
                        tag = "vendor_video_lens_${lens.id}",
                        description = "Vendor lens ${lens.label}",
                        active = active,
                        enabled = !locked,
                        modifier = Modifier.height(32.dp),
                        onClick = { callbacks.onSelectLens(lens.id) }
                    ) {
                        CaptureText(
                            lens.label, if (active) LabelColor else CaptureColors.Muted, Orientation.Portrait,
                            size = 12
                        )
                    }
                }
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                vendor.modes.forEach { mode ->
                    val active = vendor.mode?.id == mode.id
                    CaptureButton(
                        tag = "vendor_video_mode_${mode.id}",
                        description = "Vendor mode ${mode.label}",
                        active = active,
                        enabled = !locked,
                        modifier = Modifier.height(32.dp),
                        onClick = { callbacks.onSelectMode(mode.id) }
                    ) {
                        CaptureText(
                            mode.label, if (active) LabelColor else CaptureColors.Muted, Orientation.Portrait,
                            size = 12
                        )
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().height(34.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CaptureText("BITRATE", CaptureColors.Muted, Orientation.Portrait, size = 10)
            Slider(
                value = vendor.bitrateMbps.toFloat(),
                onValueChange = { callbacks.onSetBitrate(it.roundToInt()) },
                valueRange = vendor.bitrateRange.first.toFloat()..vendor.bitrateRange.last.toFloat(),
                enabled = !locked,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("vendor_video_bitrate_slider"),
                colors = SliderDefaults.colors(
                    thumbColor = CaptureColors.Accent,
                    activeTrackColor = CaptureColors.Accent,
                    inactiveTrackColor = CaptureColors.StrongLine
                )
            )
            CaptureText(
                "${vendor.bitrateMbps} Mbps", LabelColor, Orientation.Portrait, size = 11,
                modifier = Modifier.testTag("vendor_video_bitrate")
            )
        }
        val statusLine = when {
            vendor.status.isNotEmpty() && !vendor.recording -> vendor.status
            vendor.audioLabel.isNotEmpty() -> vendor.audioLabel
            else -> ""
        }
        Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.Center) {
            if (statusLine.isNotEmpty()) {
                CaptureText(
                    statusLine, CaptureColors.Muted, Orientation.Portrait, size = 10, fit = true,
                    modifier = Modifier.testTag("vendor_video_status")
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(ClusterBoxHeight), contentAlignment = Alignment.Center) {
            VideoRecordButton(
                state = VideoControlState(recording = vendor.recording, busy = vendor.busy),
                orientation = state.orientation,
                onClick = callbacks.onToggleRecording
            )
        }
        Box(Modifier.fillMaxWidth().height(FooterHeight)) {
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
                    overlay = false,
                    mutedLabel = CaptureColors.Muted,
                    onSelectMode = { dispatch(SetCaptureMode(it)) },
                    onEnterVendor = {},
                    onExitVendor = callbacks.onExitMode
                )
            }
        }
    }
}
