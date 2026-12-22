package com.rawr.camera.storage

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.util.UUID

/**
 * SAF helpers shared by the renderer library, conversion queue and exports.
 *
 * Other providers may hand out pipes instead of seekable files, so only
 * local providers are passed to native code as `/proc/self/fd/N`; everything
 * else is spooled through the app cache.
 */
internal object SafIo {
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    fun hasReadPermission(context: Context, treeUri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && (it.isReadPermission || it.isWritePermission)
        }

    fun hasWritePermission(context: Context, treeUri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }

    fun isSeekable(uri: Uri): Boolean =
        uri.scheme == "file" ||
            uri.authority == MediaStore.AUTHORITY ||
            uri.authority == EXTERNAL_STORAGE_AUTHORITY

    fun <T> withReadPath(context: Context, uri: Uri, prefix: String, block: (String) -> T): T {
        if (isSeekable(uri)) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open $uri")
            return pfd.use { block("/proc/self/fd/${it.fd}") }
        }
        val temp = File(context.cacheDir, "$prefix-${UUID.randomUUID()}.dng")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open $uri")
            input.use { src -> temp.outputStream().use { dst -> src.copyTo(dst) } }
            return block(temp.path)
        } finally {
            temp.delete()
        }
    }

    fun createDocument(context: Context, treeUri: Uri, mime: String, name: String): Uri {
        if (!hasWritePermission(context, treeUri)) {
            throw IllegalStateException("Folder access was revoked. Choose the folder again.")
        }
        val treeDocument = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocument)
        return DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
            ?: throw IllegalStateException("Cannot create $name")
    }

    fun copyToDocument(context: Context, uri: Uri, source: File) {
        val out = context.contentResolver.openOutputStream(uri, "w")
            ?: throw IllegalStateException("Cannot write $uri")
        out.use { dst -> source.inputStream().use { src -> src.copyTo(dst) } }
    }

    private fun isDocumentPath(uri: Uri): Boolean {
        val paths = uri.pathSegments
        return (paths.size == 2 && paths[0] == "document") ||
            (paths.size == 4 && paths[0] == "tree" && paths[2] == "document")
    }

    fun delete(context: Context, uri: Uri) {
        if (uri.scheme == "content" && (DocumentsContract.isDocumentUri(context, uri) || isDocumentPath(uri))) {
            val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                .getOrElse { false }
            if (deleted) return
            check(context.contentResolver.delete(uri, null, null) > 0) { "Cannot delete $uri" }
        } else {
            check(context.contentResolver.delete(uri, null, null) > 0) { "Cannot delete $uri" }
        }
    }

    fun writeWithFd(context: Context, uri: Uri, block: (Int) -> Unit) {
        if (uri.authority == MediaStore.AUTHORITY) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "rwt")
                ?: throw IllegalStateException("Cannot write $uri")
            pfd.use { block(it.fd) }
            return
        }
        val temp = File(context.cacheDir, "rawr-output-${UUID.randomUUID()}.jpg")
        try {
            ParcelFileDescriptor.open(
                temp,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            ).use { block(it.fd) }
            copyToDocument(context, uri, temp)
        } finally {
            temp.delete()
        }
    }
}
