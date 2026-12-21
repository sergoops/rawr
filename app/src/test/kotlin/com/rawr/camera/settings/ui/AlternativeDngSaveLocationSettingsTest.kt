package com.rawr.camera.settings.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.rawr.camera.registerComposeTestActivity
import com.rawr.camera.settings.architecture.OpenSection
import com.rawr.camera.settings.architecture.PersistentSettingsController
import com.rawr.camera.settings.architecture.SetDngSaveLocationTree
import com.rawr.camera.settings.architecture.SetSaveLocationTree
import com.rawr.camera.settings.architecture.SettingsDispatch
import com.rawr.camera.settings.model.SaveLocationTarget
import com.rawr.camera.settings.model.SettingsCatalog
import com.rawr.camera.settings.model.SettingsDestination
import com.rawr.camera.settings.model.SettingsSection
import com.rawr.camera.ui.CaptureTheme
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h892dp")
@LooperMode(LooperMode.Mode.PAUSED)
class AlternativeDngSaveLocationSettingsTest {
    init { registerComposeTestActivity() }
    @get:Rule val compose = createComposeRule()

    @Test fun storageUsesSaveLocationPickerAndDngOverrideCheckbox() {
        val controller = PersistentSettingsController()
        controller.dispatch(OpenSection(SettingsSection.Storage))
        val picked = mutableListOf<SaveLocationTarget>()
        compose.setContent {
            CaptureTheme {
                SettingsScreen(
                    state = controller.state.collectAsState().value,
                    dispatch = SettingsDispatch(controller::dispatch),
                    onPickSaveDirectory = { picked += it }
                )
            }
        }

        compose.onNodeWithTag(SettingsTestTags.row("Storage", "save_location")).assertIsDisplayed()
        compose.onNodeWithText("Save Location").assertIsDisplayed()
        val overrideTag = SettingsTestTags.row("Storage", "save_location_dng_override")
        val altRowTag = SettingsTestTags.row("Storage", "save_location_dng")
        compose.onNodeWithTag(overrideTag).assertIsDisplayed()
        compose.onNodeWithText("Save DNG to a different folder").assertIsDisplayed()
        compose.onNodeWithTag(altRowTag).assertDoesNotExist()
        assertEquals(SettingsCatalog.initialState().values.dngSaveLocationId, controller.state.value.values.dngSaveLocationId)

        compose.onNodeWithTag(SettingsTestTags.row("Storage", "save_location")).performClick()
        compose.onNodeWithTag(overrideTag).performClick()
        assertEquals(
            listOf(SaveLocationTarget.SaveLocation, SaveLocationTarget.DngSaveLocation),
            picked
        )
        assertEquals(
            SettingsDestination.Section(SettingsSection.Storage),
            controller.state.value.presentation.destination
        )
        compose.onNodeWithTag(altRowTag).assertDoesNotExist()

        controller.dispatch(SetDngSaveLocationTree("content://tree/alt"))
        compose.waitForIdle()
        compose.onNodeWithTag(altRowTag).assertIsDisplayed()
        compose.onNodeWithText("alt").assertIsDisplayed()
        compose.onNodeWithTag("${altRowTag}_info").performClick()
        compose.onNodeWithText(
            "Thumbnails and the DNG library only scan the main shared storage. DNGs saved to an alternative folder or volume stay on disk, but may not appear in the app's thumbnail panel or DNG library."
        ).assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()

        compose.onNodeWithTag(altRowTag).performClick()
        assertEquals(SaveLocationTarget.DngSaveLocation, picked.last())

        controller.dispatch(SetSaveLocationTree("content://tree/shared"))
        val sharedBefore = controller.state.value.values.saveLocationId
        compose.waitForIdle()
        compose.onNodeWithTag(overrideTag).performClick()
        compose.waitForIdle()
        assertNull(controller.state.value.values.dngSaveLocationId)
        assertEquals(sharedBefore, controller.state.value.values.saveLocationId)
        compose.onNodeWithTag(altRowTag).assertDoesNotExist()
        assertEquals(
            SettingsDestination.Section(SettingsSection.Storage),
            controller.state.value.presentation.destination
        )
    }
}
