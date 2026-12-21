package com.rawr.camera.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.rawr.camera.storage.DetachingParcelFileDescriptorShadow
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DetachingParcelFileDescriptorShadow::class])
class GalleryMediaStoreTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()
    private val rows = mutableListOf<Row>()
    private val queries = mutableListOf<Pair<Uri, List<String>?>>()
    private var queryFailure: RuntimeException? = null
    private val previewFile = File(appContext.cacheDir, "gallery-preview.bin").apply { createNewFile() }

    private data class Row(val id: Long, val name: String, val relativePath: String, val dateAdded: Long)

    private fun newProvider(): ContentProvider = object : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queries.add(uri to selectionArgs?.toList())
            queryFailure?.let { throw it }
            val allowedPaths = if (selection?.contains(MediaStore.Images.Media.RELATIVE_PATH) == true) {
                selectionArgs.orEmpty().filter { it.contains('/') }.map { it.trimEnd('/') }.toSet()
            } else {
                null
            }
            val selected = rows
                .filter { allowedPaths == null || it.relativePath.trimEnd('/') in allowedPaths }
                .sortedWith(compareByDescending<Row> { it.dateAdded }.thenByDescending { it.id })
            val columns = projection ?: arrayOf(MediaStore.Images.Media._ID.toString(), MediaStore.Images.Media.DISPLAY_NAME)
            return MatrixCursor(columns).also { cursor ->
                selected.forEach { row ->
                    val values = arrayOfNulls<Any?>(columns.size)
                    columns.forEachIndexed { index, column ->
                        values[index] = when (column) {
                            MediaStore.Images.Media._ID.toString() -> row.id
                            MediaStore.Images.Media.DISPLAY_NAME -> row.name
                            else -> null
                        }
                    }
                    cursor.addRow(values)
                }
            }
        }

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                previewFile,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            )
    }

    private val mediaProvider = newProvider()
    private val externalStorageProvider = newProvider()
    private var previousProvider: ContentProvider? = null
    private var previousExternalStorageProvider: ContentProvider? = null
    private val externalStorageAuthority = "com.android.externalstorage.documents"

    @Before fun setUp() {
        rows.clear()
        queries.clear()
        queryFailure = null
        previousProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://media/external/images/media/1"))
        }.getOrNull()
        previousExternalStorageProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://$externalStorageAuthority/"))
        }.getOrNull()
        mediaProvider.attachInfo(appContext, ProviderInfo().apply {
            authority = MediaStore.AUTHORITY
            packageName = appContext.packageName
        })
        externalStorageProvider.attachInfo(appContext, ProviderInfo().apply {
            authority = externalStorageAuthority
            packageName = appContext.packageName
        })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, mediaProvider)
        ShadowContentResolver.registerProviderInternal(externalStorageAuthority, externalStorageProvider)
        appContext.getSharedPreferences("gallery_thumbnail", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() {
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, previousProvider)
        ShadowContentResolver.registerProviderInternal(externalStorageAuthority, previousExternalStorageProvider)
    }

    private fun collection() = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private fun expected(id: Long) = Uri.withAppendedPath(collection(), id.toString())

    @Test fun onlyMainSaveLocationIsQueried() {
        rows += Row(10, "RAWR_alt.dng", "Pictures/RAW Camera", 1_000)
        rows += Row(20, "RAWR_main.jpg", "DCIM/Camera", 500)
        val gallery = GalleryMediaStore(appContext)

        assertEquals(expected(20), gallery.findLatestRawrImage("storage.dcim_camera"))
        val (uri, args) = queries.last()
        assertEquals(collection(), uri)
        assertEquals("DCIM/Camera", args?.getOrNull(2))
        assertEquals("DCIM/Camera/", args?.getOrNull(3))
    }

    @Test fun picturesRawCanBeTheMainLocation() {
        rows += Row(10, "RAWR_alt.dng", "Pictures/RAW Camera", 1_000)
        rows += Row(20, "RAWR_main.jpg", "DCIM/Camera", 500)
        val gallery = GalleryMediaStore(appContext)

        assertEquals(expected(10), gallery.findLatestRawrImage("storage.pictures_raw"))
    }

    @Test fun noMainLocationPhotoDoesNotFallBackToAlternativeFolder() {
        rows += Row(10, "RAWR_alt.dng", "Pictures/RAW Camera", 1_000)
        assertNull(GalleryMediaStore(appContext).findLatestRawrImage("storage.dcim_camera"))
    }

    @Test fun rememberedJpegIsScopedToItsSaveLocation() {
        val gallery = GalleryMediaStore(appContext)
        val published = expected(30)
        gallery.rememberPublishedJpeg(published, "storage.pictures_raw")

        assertNull(gallery.findLatestRawrImage("storage.dcim_camera"))
        assertEquals(published, gallery.findLatestRawrImage("storage.pictures_raw"))
    }

    @Test fun customTreeOnlyUsesItsOwnRememberedJpeg() {
        val customTree = "storage.tree:content://com.android.externalstorage.documents/tree/primary%3AWork"
        val published = Uri.parse("content://com.android.externalstorage.documents/document/primary%3AWork%2Fphoto.jpg")
        val gallery = GalleryMediaStore(appContext)
        gallery.rememberPublishedJpeg(published, customTree)

        assertNull(gallery.findLatestRawrImage("storage.dcim_camera"))
        assertEquals(published, gallery.findLatestRawrImage(customTree))
    }

    @Test fun jpegWithSameBaseNameIsPreferred() {
        rows += Row(10, "RAWR_20261222_100000_000_MF3.dng", "DCIM/Camera", 1_000)
        rows += Row(11, "RAWR_20261222_100000_000_MF3.jpg", "DCIM/Camera", 999)
        assertEquals(expected(11), GalleryMediaStore(appContext).findLatestRawrImage("storage.dcim_camera"))
    }

    @Test fun unmountedVolumeQueryFailureFallsBackToRememberedJpegForThatLocation() {
        val gallery = GalleryMediaStore(appContext)
        val published = expected(30)
        gallery.rememberPublishedJpeg(published, "storage.dcim_camera")
        queryFailure = IllegalStateException("Volume external_primary not mounted")
        assertEquals(published, gallery.findLatestRawrImage("storage.dcim_camera"))
        assertNull(gallery.findLatestRawrImage("storage.pictures_raw"))
    }

    @Test fun localCustomTreeQueriesItsOwnRelativePathForDngPreview() {
        val location = "storage.tree:content://com.android.externalstorage.documents/tree/primary%3AWork%2FRAW"
        rows += Row(41, "RAWR_local.dng", "Work/RAW", 2_000)
        rows += Row(42, "RAWR_newer.dng", "Work/Other", 3_000)
        val found = GalleryMediaStore(appContext).findLatestRawrImage(location)
        assertEquals(expected(41), found)
        assertTrue(queries.any { (_, args) -> args.orEmpty().contains("Work/RAW") })
    }
}
