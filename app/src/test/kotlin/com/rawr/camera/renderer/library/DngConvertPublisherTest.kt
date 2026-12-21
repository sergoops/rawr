package com.rawr.camera.renderer.library

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.rawr.camera.storage.DetachingParcelFileDescriptorShadow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DetachingParcelFileDescriptorShadow::class])
class DngConvertPublisherTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()
    private val authority = "com.example.convert.documents"
    private val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private val sourceUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/source.dng")
    private val created = mutableListOf<Uri>()
    private val deleted = mutableListOf<Uri>()
    private val outputFiles = mutableMapOf<Uri, File>()
    private val sourceFile = File(appContext.cacheDir, "convert-source-test.dng")
    private var sourceReadable = false
    private var failOutputOpen = false

    private var previousProvider: ContentProvider? = null

    private val documents = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String? = "image/x-adobe-dng"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleted += uri
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (uri == sourceUri) {
                if (!sourceReadable) throw FileNotFoundException("Unreadable SAF source")
                return ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            if (failOutputOpen) throw FileNotFoundException("Refused output open")
            val file = outputFiles.getOrPut(uri) { File(appContext.cacheDir, "convert-out-${uri.hashCode()}.dng").apply { delete() } }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE)
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
            "android:createDocument" -> {
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/out-${created.size + 1}.dng")
                created += uri
                Bundle().apply { putParcelable("uri", uri) }
            }
            "android:deleteDocument" -> {
                val target = extras?.getParcelable("uri", Uri::class.java)
                    ?: arg?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it) }
                target?.let { deleted += it }
                Bundle().apply { putBoolean("result", true) }
            }
            else -> null
        }
    }

    @Before fun setUp() {
        created.clear(); deleted.clear(); outputFiles.clear()
        sourceFile.delete()
        sourceReadable = false
        failOutputOpen = false
        previousProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://$authority/"))
        }.getOrNull()
        documents.attachInfo(appContext, ProviderInfo().apply {
            this.authority = this@DngConvertPublisherTest.authority
            packageName = appContext.packageName
        })
        ShadowContentResolver.registerProviderInternal(authority, documents)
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

    private fun documentEntry(entryTree: String? = treeUri.toString()) = DngEntry(
        key = DngEntry.documentKey(entryTree ?: "", "root/source.dng"),
        uri = sourceUri, name = "source.dng", relativePath = "", size = 10, modifiedMs = 1, takenMs = 1,
        treeUri = entryTree, documentId = "root/source.dng", treeDocumentId = "root",
        width = 100, height = 50, convertible = true
    )

    @Test fun revokedSafPermissionFailsBeforeCreatingOrConverting() {
        val publisher = DngConvertPublisher(appContext)
        val error = assertFailsWith<DngConvertPublisher.Failure> {
            publisher.convert(documentEntry(), DngConversion.Quarter, 0L)
        }
        assertTrue(error.message.orEmpty().contains("Folder access was revoked"))
        assertTrue(created.isEmpty())
        assertTrue(deleted.isEmpty())
    }

    @Test fun mediaStoreEntryWithoutLocationFailsInsteadOfFallingBackToDcim() {
        val publisher = DngConvertPublisher(appContext)
        val entry = DngEntry(
            key = "media:external_primary:90", uri = Uri.parse("content://media/external/images/media/90"),
            name = "source.dng", relativePath = "", size = 10, modifiedMs = 1, takenMs = 1, convertible = true
        )
        val error = assertFailsWith<IllegalStateException> {
            publisher.convert(entry, DngConversion.Lossless, 0L)
        }
        assertTrue(error.message.orEmpty().contains("destination folder"))
    }

    @Test fun failedDocumentConversionDoesNotCreateEmptyOutput() {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val publisher = DngConvertPublisher(appContext)
        assertFailsWith<Exception> { publisher.convert(documentEntry(), DngConversion.Quarter, 0L) }
        assertTrue(created.isEmpty())
        assertTrue(deleted.isEmpty())
    }

    private fun grantedPublisher(nativeResult: (destination: String) -> String): DngConvertPublisher {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        sourceReadable = true
        sourceFile.writeText("source")
        return DngConvertPublisher(appContext) { _, _, destination, _, _, _ ->
            File(destination).writeText("converted-temp")
            nativeResult(destination)
        }
    }

    @Test fun successfulSafConversionCreatesDocumentAndCopiesConvertedBytes() = kotlinx.coroutines.runBlocking {
        val publisher = grantedPublisher { "" }
        val output = publisher.convert(documentEntry(), DngConversion.Quarter, 7L)
        assertEquals(listOf(output), created)
        assertTrue(deleted.isEmpty())
        assertEquals("converted-temp", outputFiles.getValue(output).readText())
    }

    @Test fun safCopyFailureDeletesCreatedDocument() = kotlinx.coroutines.runBlocking {
        val publisher = grantedPublisher { "" }
        failOutputOpen = true
        assertFailsWith<Exception> { publisher.convert(documentEntry(), DngConversion.Quarter, 7L) }
        assertEquals(1, created.size)
        assertTrue(deleted.isNotEmpty())
    }

    @Test fun safNativeFailureDoesNotCreateDocument() = kotlinx.coroutines.runBlocking {
        val publisher = grantedPublisher { "native failed" }
        assertFailsWith<DngConvertPublisher.Failure> { publisher.convert(documentEntry(), DngConversion.Quarter, 7L) }
        assertTrue(created.isEmpty())
        assertTrue(deleted.isEmpty())
    }
}
