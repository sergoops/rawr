package com.rawr.camera.settings

import com.rawr.camera.settings.model.SettingsCatalog
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SaveLocationGrantValidationTest {
    private val defaults = SettingsCatalog.initialState().values
    private val shared = "storage.tree:content://example/shared"
    private val dng = "storage.tree:content://example/dng"

    @Test fun revokedGrantsAreReportedIndependently() {
        val values = defaults.copy(saveLocationId = shared, dngSaveLocationId = dng)

        val both = validateSaveLocationGrants(values) { false }
        assertTrue(both.sharedSaveLocationReset)
        assertTrue(both.dngSaveLocationReset)

        val sharedRevoked = validateSaveLocationGrants(values) { it == dng }
        assertTrue(sharedRevoked.sharedSaveLocationReset)
        assertFalse(sharedRevoked.dngSaveLocationReset)

        val dngRevoked = validateSaveLocationGrants(values) { it == shared }
        assertFalse(dngRevoked.sharedSaveLocationReset)
        assertTrue(dngRevoked.dngSaveLocationReset)

        val none = validateSaveLocationGrants(values) { true }
        assertFalse(none.sharedSaveLocationReset)
        assertFalse(none.dngSaveLocationReset)
    }

    @Test fun nullAlternativeDngIsNotValidatedIndependently() {
        val values = defaults.copy(saveLocationId = shared, dngSaveLocationId = null)
        val resets = validateSaveLocationGrants(values) { false }
        assertTrue(resets.sharedSaveLocationReset)
        assertFalse(resets.dngSaveLocationReset)
    }

    @Test fun builtInLocationsNeedNoGrant() {
        val resets = validateSaveLocationGrants(
            defaults.copy(saveLocationId = "storage.dcim_camera", dngSaveLocationId = "storage.pictures_raw")
        ) { false }
        assertFalse(resets.sharedSaveLocationReset)
        assertFalse(resets.dngSaveLocationReset)
    }
}
