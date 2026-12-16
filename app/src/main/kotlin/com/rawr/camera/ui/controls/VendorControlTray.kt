package com.rawr.camera.ui.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import com.rawr.camera.model.CaptureMode
import com.rawr.camera.model.Orientation
import com.rawr.camera.ui.CaptureButton
import com.rawr.camera.ui.CaptureColors
import com.rawr.camera.ui.CaptureTestTags
import com.rawr.camera.ui.CaptureText
import com.rawr.camera.ui.LabelColor
import com.rawr.camera.ui.VendorVideoCallbacks
import com.rawr.camera.vendorvideo.VendorVideoMode
import com.rawr.camera.vendorvideo.VendorVideoUiState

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

@Composable
internal fun VendorLensRail(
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
internal fun VendorResolutionButton(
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
internal fun VendorFpsButton(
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
