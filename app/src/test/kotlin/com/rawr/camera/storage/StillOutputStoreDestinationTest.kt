package com.rawr.camera.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.io.IOException
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowParcelFileDescriptor

@Implements(ParcelFileDescriptor::class)
class DetachingParcelFileDescriptorShadow : ShadowParcelFileDescriptor() {
    @Implementation
    @Throws(IOException::class)
    fun detachFd(): Int = fd
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DetachingParcelFileDescriptorShadow::class])
class StillOutputStoreDestinationTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()
    private val inserted = mutableListOf<ContentValues>()
    private val files = mutableMapOf<Uri, File>()

    private val mediaProvider = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val id = inserted.size + 1
            val copy = ContentValues(values ?: ContentValues())
            inserted.add(copy)
            val out = Uri.parse("content://media/external/images/media/$id")
            files[out] = File(appContext.cacheDir, "destination-test-$id.bin").apply { createNewFile() }
            return out
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 1
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int = 1
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                files.getValue(uri),
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            )
    }

    @Before fun setUp() {
        inserted.clear()
        files.clear()
        mediaProvider.attachInfo(
            appContext,
            ProviderInfo().apply {
                authority = MediaStore.AUTHORITY
                packageName = appContext.packageName
            }
        )
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, mediaProvider)
    }

    private fun relativePath(displayName: String): String? =
        inserted.firstOrNull { it.getAsString(MediaStore.Images.Media.DISPLAY_NAME) == displayName }
            ?.getAsString(MediaStore.Images.Media.RELATIVE_PATH)

    @Test fun singleCaptureRoutesDngAndJpegToDifferentFolders() {
        val store = StillOutputStore(appContext, syncDirectory = {})
        val out = requireNotNull(
            store.prepare(
                saveLocationId = "storage.dcim_camera",
                wallClockMillis = 1_700_000_000_000L,
                jpegEnabled = true,
                dngSaveLocationId = "storage.pictures_raw"
            )
        )
        try {
            assertEquals("Pictures/RAW Camera", relativePath(out.dng!!.displayName))
            assertEquals("DCIM/Camera", relativePath(out.jpeg!!.displayName))
            assertEquals("storage.dcim_camera", out.saveLocationId)
            assertEquals("storage.pictures_raw", out.dngSaveLocationId)
        } finally {
            store.abandon(out)
        }
    }

    @Test fun multiframeRoutesBothDngsToAlternativeFolder() {
        val store = StillOutputStore(appContext, syncDirectory = {})
        val out = requireNotNull(
            store.prepare(
                saveLocationId = "storage.dcim_camera",
                wallClockMillis = 1_700_000_000_100L,
                jpegEnabled = true,
                multiframeFrames = 3,
                dngSaveLocationId = "storage.pictures_raw"
            )
        )
        try {
            assertNotNull(out.dng)
            assertNotNull(out.mergedDng)
            assertEquals("Pictures/RAW Camera", relativePath(out.dng!!.displayName))
            assertEquals("Pictures/RAW Camera", relativePath(out.mergedDng!!.displayName))
            assertEquals("DCIM/Camera", relativePath(out.jpeg!!.displayName))
        } finally {
            store.abandon(out)
        }
    }

    @Test fun recoveryReopensAlternativeDngAndSharedJpegTargets() {
        val dngUri = Uri.parse("content://media/external/images/media/901")
        val jpegUri = Uri.parse("content://media/external/images/media/902")
        val dngFile = File(appContext.cacheDir, "recovery-alt.dng").apply { createNewFile() }
        val jpegFile = File(appContext.cacheDir, "recovery-shared.jpg").apply { createNewFile() }
        val store = StillOutputStore(
            appContext,
            fdOpener = OutputFdOpener { uri, _ ->
                ParcelFileDescriptor.open(
                    when (uri) {
                        dngUri -> dngFile
                        jpegUri -> jpegFile
                        else -> error("Unexpected recovery target: $uri")
                    },
                    ParcelFileDescriptor.MODE_READ_WRITE
                )
            },
            syncDirectory = {}
        )
        val journal = CaptureJournal(File(appContext.filesDir, "still_jobs"))
        File(appContext.filesDir, "still_jobs/RAWR_RECOVERY.dng.job").apply {
            parentFile?.mkdirs()
            writeText("input")
        }
        val entry = CaptureJournal.Entry(
            "RAWR_RECOVERY.dng",
            listOf(
                CaptureJournal.Target(dngUri.toString(), "RAWR_RECOVERY.dng", role = "single"),
                CaptureJournal.Target(jpegUri.toString(), "RAWR_RECOVERY.jpg", role = "jpeg")
            ),
            capturedAt = 1_700_000_000_400L,
            saveLocationId = "storage.dcim_camera",
            dngSaveLocationId = "storage.pictures_raw"
        )
        journal.write(entry)
        val recovered = requireNotNull(store.nextRecovery())
        try {
            assertEquals(dngUri, recovered.dng!!.uri)
            assertEquals(jpegUri, recovered.jpeg!!.uri)
            assertEquals("RAWR_RECOVERY.dng", recovered.dng!!.displayName)
            assertEquals("storage.dcim_camera", recovered.saveLocationId)
            assertEquals("storage.pictures_raw", recovered.dngSaveLocationId)
        } finally {
            listOfNotNull(recovered.dng, recovered.mergedDng, recovered.jpeg).forEach {
                runCatching { ParcelFileDescriptor.adoptFd(it.fd).close() }
            }
            store.releaseRecovery(recovered, closeConditional = false)
            journal.remove(entry)
        }
    }

    @Test fun filmFallbackConditionalDngUsesAlternativeAndDefaultFollowsShared() {
        val store = StillOutputStore(appContext, syncDirectory = {})
        val fallback = requireNotNull(
            store.prepare(
                saveLocationId = "storage.dcim_camera",
                wallClockMillis = 1_700_000_000_200L,
                jpegEnabled = true,
                dngEnabled = false,
                filmFallback = true,
                dngSaveLocationId = "storage.pictures_raw"
            )
        )
        try {
            assertTrue(fallback.conditionalDng)
            assertEquals("Pictures/RAW Camera", relativePath(fallback.dng!!.displayName))
            assertEquals("DCIM/Camera", relativePath(fallback.jpeg!!.displayName))
        } finally {
            store.abandon(fallback)
        }

        val followed = requireNotNull(
            store.prepare("storage.dcim_camera", 1_700_000_000_300L, jpegEnabled = true)
        )
        try {
            assertEquals("DCIM/Camera", relativePath(followed.dng!!.displayName))
            assertEquals("DCIM/Camera", relativePath(followed.jpeg!!.displayName))
        } finally {
            store.abandon(followed)
        }
    }
}
