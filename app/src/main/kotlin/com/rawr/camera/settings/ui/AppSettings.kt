package com.rawr.camera.settings.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.core.net.toUri
import com.rawr.camera.BuildConfig
import com.rawr.camera.settings.architecture.*
import com.rawr.camera.settings.model.*

@Composable
internal fun AboutSettings() {
    var showLicenses by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    SettingsPageContainer(testTag = SettingsTestTags.sectionRoot("About")) {
        SettingsGroup {
            SettingsRow(
                "Rawr",
                "Version ${BuildConfig.VERSION_NAME}",
                testTag = SettingsTestTags.row("About", "app_version")
            )
            SettingDivider()
            SettingsRow(
                "Telegram community",
                "t.me/comrawr",
                testTag = SettingsTestTags.row("About", "telegram"),
                onClick = { uriHandler.openUri("https://t.me/comrawr") }
            )
            SettingDivider()
            SettingsRow(
                "License",
                "GNU GPL v3.0 only",
                testTag = SettingsTestTags.row("About", "license")
            )
            SettingDivider()
            SettingsRow(
                "Open-source licenses",
                "Third-party notices and full license texts",
                testTag = SettingsTestTags.row("About", "licenses"),
                onClick = { showLicenses = true }
            )
        }
    }
    if (showLicenses) {
        LicensesDialog(onDismiss = { showLicenses = false })
    }
}

internal fun saveLocationLabel(id: String, choices: List<ChoiceCandidate>): String =
    if (id.startsWith("storage.tree:")) {
        val uri = id.removePrefix("storage.tree:").toUri()
        android.net.Uri
            .decode(uri.lastPathSegment ?: "Selected folder")
            .substringAfterLast(':')
            .ifBlank { "Selected folder" }
    } else {
        choices.firstOrNull { it.id == id }?.label ?: "Unavailable"
    }

@Composable
internal fun StorageSettings(
    state: SettingsUiState,
    dispatch: SettingsDispatch,
    onPickSaveDirectory: (SaveLocationTarget) -> Unit = {}
) {
    val choices = state.capabilities.saveLocationChoices
    val saveLocation = saveLocationLabel(state.values.saveLocationId, choices)
    val dngLocation = state.values.dngSaveLocationId?.let { saveLocationLabel(it, choices) }
    SettingsPageContainer(testTag = SettingsTestTags.sectionRoot("Storage")) {
        SettingsGroup(
            description = "Photos and videos use Save Location. DNG files can use the same folder or a separate one."
        ) {
            SettingsRow(
                "Save Location",
                saveLocation,
                testTag = SettingsTestTags.row("Storage", "save_location"),
                onClick = { onPickSaveDirectory(SaveLocationTarget.SaveLocation) }
            )
            SettingDivider()
            SettingsCheckboxRow(
                title = "Save DNG to a different folder",
                checked = dngLocation != null,
                testTag = SettingsTestTags.row("Storage", "save_location_dng_override"),
                onCheckedChange = { enabled ->
                    if (enabled) {
                        onPickSaveDirectory(SaveLocationTarget.DngSaveLocation)
                    } else {
                        dispatch.invoke(ResetSaveLocation(SaveLocationTarget.DngSaveLocation))
                    }
                }
            )
            if (dngLocation != null) {
                SettingDivider()
                SettingsRow(
                    title = "Alternative DNG Save Location",
                    value = dngLocation,
                    supportingText = "Thumbnails and the DNG library only scan the main shared storage. DNGs saved to an alternative folder or volume stay on disk, but may not appear in the app's thumbnail panel or DNG library.",
                    testTag = SettingsTestTags.row("Storage", "save_location_dng"),
                    onClick = { onPickSaveDirectory(SaveLocationTarget.DngSaveLocation) }
                )
            }
        }
    }
}

@Composable
internal fun BackupSettings(onExportBackup: () -> Unit = {}, onImportBackup: () -> Unit = {}) {
    SettingsPageContainer(testTag = SettingsTestTags.sectionRoot("Backup")) {
        SettingsGroup(
            description = "Pick what goes in: settings, saved looks, lens profiles and LUT profiles, as one zip. " +
                "Save location and GPU driver stay on this phone."
        ) {
            SettingsRow(
                "Export Backup",
                "Zip",
                testTag = SettingsTestTags.row("Backup", "export_backup"),
                onClick = onExportBackup
            )
            SettingDivider()
            SettingsRow(
                "Import Backup",
                "Pick a zip, then choose what to restore",
                testTag = SettingsTestTags.row("Backup", "import_backup"),
                onClick = onImportBackup
            )
        }
    }
}
