package com.rawr.camera.settings.architecture

import com.rawr.camera.settings.model.*

/** Edits owned by the app settings feature. */
internal fun reduceAppSettings(
    state: SettingsUiState, action: SettingsApplicationAction
): SettingsUiState = when (action) {
    is SetSaveLocationTree -> {
        state.withValues(state.values.copy(saveLocationId = "storage.tree:${action.treeUri}"))
    }

    is SetDngSaveLocationTree -> {
        state.withValues(state.values.copy(dngSaveLocationId = "storage.tree:${action.treeUri}"))
    }

    is ResetSaveLocation -> {
        state.withValues(
            when (action.target) {
                SaveLocationTarget.SaveLocation -> {
                    state.values.copy(saveLocationId = SettingsCatalog.DEFAULT_SAVE_LOCATION_ID)
                }

                SaveLocationTarget.DngSaveLocation -> state.values.copy(dngSaveLocationId = null)
            }
        )
    }

    is SetPipelineDiagnosticsEnabled -> {
        state.withValues(state.values.copy(pipelineDiagnosticsEnabled = action.enabled))
    }

    is SetExperimentalZeroCopyEnabled -> {
        state.withValues(state.values.copy(experimentalZeroCopyEnabled = action.enabled))
    }

    is SetSaveBaseDng -> state.withValues(state.values.copy(saveBaseDng = action.enabled))

    is SetExperimentalMultiframeEnabled -> {
        state.withValues(state.values.copy(experimentalMultiframeEnabled = action.enabled))
    }

    is SetUltraHdrEnabled -> {
        state.withValues(state.values.copy(ultraHdrEnabled = action.enabled))
    }

    is SetAePriorityDisabled -> {
        state.withValues(state.values.copy(aePriorityDisabled = action.disabled))
    }

    is SetFaceDetectionEnabled -> {
        state.withValues(state.values.copy(faceDetectionEnabled = action.enabled))
    }

    is SetRawrAeSettings -> {
        state.withValues(state.values.copy(rawrAe = action.value))
    }

    is SetPersistentEngineEnabled -> {
        state.withValues(state.values.copy(persistentEngineEnabled = action.enabled))
    }

    is SetLookEngineEnabled -> {
        state.withValues(state.values.copy(lookEngineEnabled = action.enabled).withLookLibraryReady())
    }

    is SetLook -> {
        state.withValues(state.values.copy(look = action.look))
    }

    is SetCustomGpuDriverEnabled -> {
        state.withValues(
            state.values.copy(
                customGpuDriverEnabled =
                    action.enabled && state.values.customGpuDriverName != null
            )
        )
    }

    is SetCustomGpuDriverInstalled -> {
        state.withValues(state.values.copy(customGpuDriverName = action.displayName))
    }

    is SetPersistZslRingEnabled -> {
        state.withValues(state.values.copy(persistZslRingEnabled = action.enabled))
    }

    is SetPersistZslRingOnShutterEnabled -> {
        state.withValues(state.values.copy(persistZslRingOnShutterEnabled = action.enabled))
    }

    else -> error("Unsupported app settings action: $action")
}
