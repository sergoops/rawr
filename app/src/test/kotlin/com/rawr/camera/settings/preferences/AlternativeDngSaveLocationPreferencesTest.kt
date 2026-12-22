package com.rawr.camera.settings.preferences

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.rawr.camera.settings.model.SettingsCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlternativeDngSaveLocationPreferencesTest {
    private val defaults = SettingsCatalog.initialState().values
    private val repository =
        SettingsPreferencesRepository(ApplicationProvider.getApplicationContext<Context>(), defaults)
    private val dngKey = stringPreferencesKey("dng_save_location_id")

    @Test fun explicitAlternativeLocationRoundTripsAndFollowingSharedOmitsKey() {
        val explicit = defaults.copy(dngSaveLocationId = "storage.pictures_raw")
        val encoded = repository.encodeForBackup(explicit)
        assertTrue(encoded.asMap().containsKey(dngKey))
        assertEquals("storage.pictures_raw", repository.decodeBackup(encoded)!!.dngSaveLocationId)

        val following = repository.encodeForBackup(defaults)
        assertFalse(following.asMap().containsKey(dngKey))
        assertNull(repository.decodeBackup(following)!!.dngSaveLocationId)
    }

    @Test fun legacyPreferencesWithoutKeyDecodeAsFollowingShared() {
        val legacy = repository.encodeForBackup(defaults).toMutablePreferences().apply { remove(dngKey) }
        assertNull(repository.decodeBackup(legacy)!!.dngSaveLocationId)

        val custom = defaults.copy(dngSaveLocationId = "storage.tree:content://tree/alt")
        val encoded = repository.encodeForBackup(custom)
        assertEquals("storage.tree:content://tree/alt", repository.decodeBackup(encoded)!!.dngSaveLocationId)
    }
}
