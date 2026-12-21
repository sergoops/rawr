package com.rawr.camera.renderer.library

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.rawr.camera.storage.DetachingParcelFileDescriptorShadow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DetachingParcelFileDescriptorShadow::class])
class DngLibraryTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()
    private val authority = "com.example.documents"
    private val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, "root")
    private val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/one.dng")
    private val modifiedMs = 1_700_000_000_000L

    private var previousProvider: ContentProvider? = null

    private val provider = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor? {
            if (uri != childrenUri) return null
            val columns = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val cursor = MatrixCursor(columns)
            fun row(vararg values: Any?) = cursor.addRow(columns.map { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> values[0]
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> values[1]
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> values[2]
                    DocumentsContract.Document.COLUMN_SIZE -> values[3]
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> values[4]
                    else -> null
                }
            })
            row("root/one.dng", "IMG_0001.dng", "image/x-adobe-dng", 1234L, modifiedMs)
            row("root/other.txt", "notes.txt", "text/plain", 12L, modifiedMs)
            row("root/dir", "Subfolder", DocumentsContract.Document.MIME_TYPE_DIR, null, modifiedMs)
            return cursor
        }
    }

    @Before fun setUp() {
        previousProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://$authority/"))
        }.getOrNull()
        provider.attachInfo(appContext, ProviderInfo().apply {
            this.authority = this@DngLibraryTest.authority
            packageName = appContext.packageName
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    @After fun tearDown() {
        ShadowContentResolver.registerProviderInternal(authority, previousProvider)
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    @Test fun onlyArbitraryDocumentTreesAndPartialAccessLocalTreesRequireDocumentScan() {
        val library = DngLibrary.createForTest(appContext)
        val localTree = "storage.tree:content://com.android.externalstorage.documents/tree/primary%3AWork"
        assertTrue(library.requiresDocumentScan("storage.tree:content://com.example.documents/tree/root", fullPhotoAccess = true))
        assertFalse(library.requiresDocumentScan(localTree, fullPhotoAccess = true))
        assertTrue(library.requiresDocumentScan(localTree, fullPhotoAccess = false))
        assertFalse(library.requiresDocumentScan("storage.dcim_camera", fullPhotoAccess = false))
    }

    @Test fun localSafAndMediaStoreRowsDeduplicateAcrossSources() {
        val media = DngEntry(
            key = "media:external_primary:31", uri = Uri.parse("content://media/external/images/media/31"),
            name = "IMG_0001.dng", relativePath = "Pictures/RAW Camera/", size = 100, modifiedMs = 1000, takenMs = 1000
        )
        val tree = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FRAW%20Camera"
        val saf = DngEntry(
            key = DngEntry.documentKey(tree, "primary:Pictures/RAW Camera/IMG_0001.dng"),
            uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3APictures%2FRAW%20Camera/document/primary%3APictures%2FRAW%20Camera%2FIMG_0001.dng"),
            name = "IMG_0001.DNG", relativePath = "primary:Pictures/RAW Camera", size = 100, modifiedMs = 2000, takenMs = 2000,
            treeUri = tree, documentId = "primary:Pictures/RAW Camera/IMG_0001.dng", treeDocumentId = "primary:Pictures/RAW Camera"
        )
        val merged = DngLibrary.mergeRows(listOf(media, saf))
        assertEquals(1, merged.size)
        assertEquals(media.key, merged.single().key)
    }

    @Test fun mediaAndDocumentKeysAreStableAndDistinct() {
        assertEquals("media:external_primary:42", DngEntry.mediaKey(42))
        assertEquals("doc:content://tree#root/one", DngEntry.documentKey("content://tree", "root/one"))
        assertEquals(DngEntry.mediaKey(42), DngEntry.legacyMediaKey(42))
        assertEquals("media:secondary:7", DngEntry.mediaKey(7, "secondary"))
        assertTrue(DngEntry.legacyMediaKey(42) != DngEntry.documentKey("content://tree", "root/one"))
    }

    @Test fun mergeRowsDeduplicatesByUriAndLocationNameAndKeepsNewestFirst() {
        val first = DngEntry(
            key = "media:external_primary:1", uri = Uri.parse("content://media/external/images/media/1"),
            name = "A.dng", relativePath = "DCIM/Camera", size = 10, modifiedMs = 1000, takenMs = 1000
        )
        val sameUri = first.copy(key = "duplicate-uri", takenMs = 5000)
        val sameLocationName = first.copy(
            key = "media:external_primary:2", uri = Uri.parse("content://media/external/images/media/2"), takenMs = 3000
        )
        val otherLocation = first.copy(
            key = "media:external_primary:3", uri = Uri.parse("content://media/external/images/media/3"),
            relativePath = "Pictures/RAW Camera", takenMs = 2000
        )
        val merged = DngLibrary.mergeRows(listOf(otherLocation, first, sameUri, sameLocationName))
        assertEquals(listOf("media:external_primary:3", "media:external_primary:1"), merged.map { it.key })
    }

    @Test fun withOutputsGroupsByLocationAndBaseName() {
        val library = DngLibrary.createForTest(appContext)
        val mediaSource = DngEntry(
            key = "media:external_primary:10", uri = Uri.parse("content://media/external/images/media/10"),
            name = "IMG_0001.dng", relativePath = "Pictures/RAW Camera", size = 100, modifiedMs = 1, takenMs = 1
        )
        val mediaOutput = mediaSource.copy(
            key = "media:external_primary:11", uri = Uri.parse("content://media/external/images/media/11"),
            name = "IMG_0001_RAWR12.dng"
        )
        val otherLocation = mediaSource.copy(
            key = "media:external_primary:12", uri = Uri.parse("content://media/external/images/media/12"),
            relativePath = "DCIM/Camera"
        )
        val otherOutput = otherLocation.copy(
            key = "media:external_primary:13", uri = Uri.parse("content://media/external/images/media/13"),
            name = "IMG_0001_RAWR50.dng"
        )
        val result = library.withOutputs(listOf(mediaSource, mediaOutput, otherLocation, otherOutput))
        val byKey = result.associateBy { it.key }
        assertEquals(setOf(12), byKey.getValue(mediaSource.key).converted)
        assertTrue(byKey.getValue(mediaOutput.key).conversionOutput)
        assertTrue(byKey.getValue(mediaOutput.key).converted.isEmpty())
        assertEquals(setOf(50), byKey.getValue(otherLocation.key).converted)
        assertTrue(byKey.getValue(otherOutput.key).conversionOutput)
        assertTrue(byKey.getValue(otherOutput.key).converted.isEmpty())
    }

    @Test fun outputNameUsesConversionMegapixels() {
        val entry = DngEntry(
            key = "media:external_primary:20", uri = Uri.parse("content://media/external/images/media/20"),
            name = "X200.dng", relativePath = "DCIM/Camera", size = 1, modifiedMs = 1, takenMs = 1,
            width = 16_000, height = 12_000
        )
        assertEquals("X200_RAWR48.dng", DngLibrary.outputName(entry, DngConversion.Quarter))
        assertEquals("X200_RAWR12.dng", DngLibrary.outputName(entry, DngConversion.Sixteenth))
    }

    @Test fun safTreeScanRequiresGrantAndListsOnlyDngDocuments() {
        val library = DngLibrary.createForTest(appContext)
        assertEquals(emptyList(), library.queryTree(treeUri.toString()))

        appContext.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val entries = library.queryTree(treeUri.toString())
        assertEquals(1, entries.size)
        val entry = assertNotNull(entries.singleOrNull())
        assertEquals(DngEntry.documentKey(treeUri.toString(), "root/one.dng"), entry.key)
        assertEquals(documentUri, entry.uri)
        assertEquals("IMG_0001.dng", entry.name)
        assertEquals(modifiedMs, entry.modifiedMs)
        assertEquals(modifiedMs, entry.takenMs)
        assertEquals(treeUri.toString(), entry.treeUri)
        assertEquals("root/one.dng", entry.documentId)
        assertEquals("root", entry.treeDocumentId)
        assertTrue(entry.isDocument)
    }
}
