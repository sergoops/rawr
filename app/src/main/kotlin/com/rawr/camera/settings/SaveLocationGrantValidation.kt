package com.rawr.camera.settings

import com.rawr.camera.settings.model.SettingsValues

internal data class SaveLocationGrantResets(
    val sharedSaveLocationReset: Boolean,
    val dngSaveLocationReset: Boolean
)

/**
 * A persisted folder grant can disappear without the setting changing. Shared
 * and alternative DNG grants are independent: a revoked DNG folder resets only
 * the DNG choice, and a revoked shared folder resets only the shared choice
 * (null DNG keeps following the reset shared folder).
 */
internal fun validateSaveLocationGrants(
    values: SettingsValues,
    hasWritePermission: (String) -> Boolean
): SaveLocationGrantResets {
    fun revoked(id: String?): Boolean =
        id != null && id.startsWith("storage.tree:") && !hasWritePermission(id)
    return SaveLocationGrantResets(
        sharedSaveLocationReset = revoked(values.saveLocationId),
        dngSaveLocationReset = revoked(values.dngSaveLocationId)
    )
}
