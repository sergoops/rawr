package com.rawr.camera.settings

import android.provider.DocumentsContract
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SaveLocationPickerUriTest {
    @Test fun builtInFoldersStartAtTheirParentDirectory() {
        assertEquals(
            "content://com.android.externalstorage.documents/document/primary%3ADCIM",
            initialFolderPickerUri("storage.dcim_camera").toString()
        )
        assertEquals(
            "content://com.android.externalstorage.documents/document/primary%3APictures",
            initialFolderPickerUri("storage.pictures_raw").toString()
        )
    }

    @Test fun customTreeConvertsToDocumentUriForInitialPicker() {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FRAW%20Camera"
        val uri = initialFolderPickerUri("storage.tree:$tree")
        assertEquals("content://com.android.externalstorage.documents/document/primary%3APictures%2FRAW%20Camera", uri.toString())
        assertEquals("primary:Pictures/RAW Camera", android.provider.DocumentsContract.getDocumentId(uri))
    }

    @Test fun documentLocationIdKeepsDocumentUri() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3ARAW/document/primary%3ARAW"
        val uri = initialFolderPickerUri("storage.tree:$document")
        assertEquals("primary:RAW", android.provider.DocumentsContract.getDocumentId(uri))
    }

    @Test fun unknownLocationFallsBackToPictures() {
        val uri = initialFolderPickerUri("storage.unknown")
        assertEquals("com.android.externalstorage.documents", uri.authority)
        assertEquals("primary:Pictures", DocumentsContract.getDocumentId(uri))
    }
}
