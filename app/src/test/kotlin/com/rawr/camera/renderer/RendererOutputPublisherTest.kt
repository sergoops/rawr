package com.rawr.camera.renderer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.BaseColumns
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [DetachingParcelFileDescriptorShadow::class])
class RendererOutputPublisherTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()
    private val publisher = RendererOutputPublisher(appContext)
    private val inserted = mutableListOf<ContentValues>()
    private val updated = mutableListOf<ContentValues>()
    private val mediaUris = mutableMapOf<Uri, MutableMap<String, Any?>>()
    private var failMediaInsert = false

    private val mediaProvider = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val copy = ContentValues(values ?: ContentValues())
            inserted += copy
            if (failMediaInsert) return null
            val id = mediaUris.size + 1
            val out = Uri.parse("content://media/external/images/media/$id")
            mediaUris[out] = mutableMapOf(
                MediaStore.Images.Media.IS_PENDING to copy.getAsInteger(MediaStore.Images.Media.IS_PENDING),
                MediaStore.Images.Media.RELATIVE_PATH to copy.getAsString(MediaStore.Images.Media.RELATIVE_PATH)
            )
            return out
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            val row = mediaUris[uri] ?: return null
            val cols = projection ?: arrayOf(BaseColumns._ID)
            val cursor = MatrixCursor(cols)
            cursor.addRow(cols.map { col ->
                when (col) {
                    BaseColumns._ID -> 1L
                    MediaStore.Images.Media.IS_PENDING -> row[MediaStore.Images.Media.IS_PENDING] as? Int ?: 0
                    else -> null
                }
            })
            return cursor
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val copy = ContentValues(values ?: ContentValues())
            updated += copy
            val row = mediaUris[uri] ?: return 0
            if (copy.containsKey(MediaStore.Images.Media.IS_PENDING))
                row[MediaStore.Images.Media.IS_PENDING] = copy.getAsInteger(MediaStore.Images.Media.IS_PENDING)
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 1
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(appContext.cacheDir, "renderer-media-${uri.hashCode()}.jpg"),
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE)
    }

    private val docAuthority = "com.example.documents"
    private val treeUri = DocumentsContract.buildTreeDocumentUri(docAuthority, "root")
    private val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/out.jpg")
    private val docFiles = mutableMapOf<Uri, File>()
    private val deletedDocs = mutableListOf<Uri>()
    private var nextDoc = 1
    private var failDeleteDocument = false
    private var deleteDocumentCalls = 0
    private var plainDeleteCalls = 0

    private val documentProvider = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun getType(uri: Uri): String? = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            plainDeleteCalls++
            deletedDocs += uri
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            if (uri != docUri && !docFiles.containsKey(uri)) return null
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val cursor = MatrixCursor(cols)
            cursor.addRow(cols.map { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root/out.jpg"
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "out.jpg"
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "image/jpeg"
                    else -> null
                }
            })
            return cursor
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = docFiles.getOrPut(uri) { File(appContext.cacheDir, "renderer-doc-${uri.hashCode()}.jpg") }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or
                ParcelFileDescriptor.MODE_TRUNCATE)
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
            "android:createDocument" -> {
                val created = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/created-${nextDoc++}.jpg")
                docFiles[created] = File(appContext.cacheDir, "renderer-created-${nextDoc}.jpg")
                Bundle().apply { putParcelable("uri", created) }
            }
            "android:deleteDocument" -> {
                deleteDocumentCalls++
                if (failDeleteDocument) throw IllegalStateException("delete failed")
                extras?.getParcelable("uri", Uri::class.java)?.let { deletedDocs += it }
                Bundle().apply { putBoolean("result", true) }
            }
            else -> null
        }
    }

    private var previousMediaProvider: ContentProvider? = null
    private var previousDocProvider: ContentProvider? = null

    @Before fun setUp() {
        inserted.clear(); updated.clear(); mediaUris.clear(); deletedDocs.clear(); docFiles.clear()
        failMediaInsert = false; failDeleteDocument = false; deleteDocumentCalls = 0; plainDeleteCalls = 0
        previousMediaProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://${MediaStore.AUTHORITY}/external/images/media/1"))
        }.getOrNull()
        previousDocProvider = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://$docAuthority/"))
        }.getOrNull()
        mediaProvider.attachInfo(appContext, ProviderInfo().apply {
            authority = MediaStore.AUTHORITY
            packageName = appContext.packageName
        })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, mediaProvider)
        documentProvider.attachInfo(appContext, ProviderInfo().apply {
            authority = docAuthority
            packageName = appContext.packageName
        })
        ShadowContentResolver.registerProviderInternal(docAuthority, documentProvider)
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    @After fun tearDown() {
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, previousMediaProvider)
        ShadowContentResolver.registerProviderInternal(docAuthority, previousDocProvider)
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    @Test fun mediaStoreSaveLocationCreatesPendingRowAndPublishes() {
        val uri = publisher.createPending("storage.pictures_raw", "export.jpg")
        assertEquals("Pictures/RAW Camera", inserted.single().getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertEquals(1, inserted.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertTrue(publisher.exists(uri))
        assertFalse(publisher.isPublished(uri))

        publisher.publish(uri, 1_234_567_890L)
        assertTrue(publisher.isPublished(uri))
        assertEquals(0, updated.last().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(1_234_567_890L, updated.last().getAsLong(MediaStore.Images.Media.DATE_TAKEN))

        val shared = publisher.createPending("storage.dcim_camera", "export2.jpg")
        assertEquals("DCIM/Camera", inserted.last().getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertTrue(publisher.exists(shared))
    }

    @Test fun treeBackedSaveLocationFallsBackToSafWhenMediaStoreInsertFails() {
        val extAuthority = "com.android.externalstorage.documents"
        val extTree = DocumentsContract.buildTreeDocumentUri(extAuthority, "primary:DCIM/Camera")
        val created = mutableListOf<Uri>()
        val extProvider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 1
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                                selectionArgs: Array<out String>?): Int = 0
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
                MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
                if (method == "android:createDocument") {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(extTree, "primary:DCIM/Camera/fallback.jpg")
                    created += uri
                    Bundle().apply { putParcelable("uri", uri) }
                } else null
        }
        extProvider.attachInfo(appContext, ProviderInfo().apply {
            authority = extAuthority
            packageName = appContext.packageName
        })
        val previous = runCatching {
            ShadowContentResolver.getProvider(Uri.parse("content://$extAuthority/"))
        }.getOrNull()
        ShadowContentResolver.registerProviderInternal(extAuthority, extProvider)
        try {
            appContext.contentResolver.takePersistableUriPermission(
                extTree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            failMediaInsert = true
            val uri = publisher.createPending("storage.tree:$extTree", "fallback.jpg")
            assertEquals(extAuthority, uri.authority)
            assertEquals("DCIM/Camera", inserted.single().getAsString(MediaStore.Images.Media.RELATIVE_PATH))
            assertEquals(listOf(uri), created)
        } finally {
            ShadowContentResolver.registerProviderInternal(extAuthority, previous)
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    extTree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
    }

    @Test fun safDeleteFallsBackWhenDeleteDocumentFails() {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val created = publisher.createPending("storage.tree:$treeUri", "fallback.jpg")
        failDeleteDocument = true
        publisher.delete(created)
        assertEquals(1, deleteDocumentCalls)
        assertEquals(1, plainDeleteCalls)
    }

    @Test fun safTreeCreatesDocumentWithoutMediaStoreAndDeletesThroughProvider() {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val customTree = "storage.tree:$treeUri"
        val uri = publisher.createPending(customTree, "export.jpg")
        assertEquals(docAuthority, uri.authority)
        assertTrue(inserted.isEmpty())
        // Document existence is queried via DocumentsContract column.
        val createdUri = uri
        // Fake provider only exposes docUri/created docs; openFile path is used by write.
        publisher.write(createdUri) { }
        // publish is a no-op for SAF documents
        publisher.publish(createdUri, 42L)
        assertTrue(updated.isEmpty())
        publisher.delete(createdUri)
        assertTrue(deletedDocs.contains(createdUri))
    }
}
