package com.rawr.camera.storage

import androidx.core.content.edit
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/** Read-only MediaStore access for the capture-screen "last image" affordance. */
class GalleryMediaStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("gallery_thumbnail", Context.MODE_PRIVATE)

    fun rememberPublishedJpeg(uri: Uri, saveLocationId: String) {
        prefs.edit { putString(rememberedJpegKey(saveLocationId), uri.toString()) }
    }

    /**
     * Newest Rawr image in the main Save Location: the remembered JPEG for this
     * location, else the newest RAWR_ JPEG or DNG (a DNG-only capture still gets
     * a thumbnail) in its MediaStore folder. Files in the alternative DNG Save
     * Location are intentionally ignored. A JPEG published with the same base
     * name as the newest DNG is preferred; it decodes faster.
     */
    fun findLatestRawrImage(saveLocationId: String): Uri? {
        val destination = CaptureSaveLocation.fromId(saveLocationId)
        return queryNewest(destination) ?: rememberedJpeg(saveLocationId)
    }

    private fun queryNewest(destination: CaptureSaveLocation): Uri? {
        // Local custom trees outside DCIM/Pictures have a blank relativePath in
        // CaptureSaveLocation; derive the MediaStore folder from the tree id.
        val customLocal = destination.treeUri?.let { treeString ->
            val treeUri = Uri.parse(treeString)
            if (treeUri.authority != CaptureSaveLocation.EXTERNAL_STORAGE_AUTHORITY) return null
            val documentId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: return null
            val root = documentId.substringBefore(':', "")
            val path = documentId.substringAfter(':', "").trim('/')
            if (root.isEmpty()) return null
            val volume = if (root == "primary") MediaStore.VOLUME_EXTERNAL_PRIMARY else root.lowercase()
            MediaStore.Images.Media.getContentUri(volume) to path
        }
        if (destination.treeUri != null && customLocal == null) return null
        val (collection, path) = customLocal
            ?: (destination.imagesCollection() to destination.relativePath.trimEnd('/'))
        if (customLocal == null && path.isBlank()) return null
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
        val pathClause = if (path.isNotBlank()) {
            " AND (${MediaStore.Images.Media.RELATIVE_PATH} = ? OR ${MediaStore.Images.Media.RELATIVE_PATH} = ?)"
        } else ""
        val selection =
            "(${MediaStore.Images.Media.DISPLAY_NAME} LIKE ? OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?) AND " +
                "${MediaStore.Images.Media.IS_PENDING} = 0" + pathClause
        val selectionArgs = if (path.isNotBlank()) arrayOf("RAWR_%.jpg", "RAWR_%.dng", path, "$path/")
            else arrayOf("RAWR_%.jpg", "RAWR_%.dng")
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
        val newest = runCatching {
            context.contentResolver.query(collection, projection, selection, selectionArgs, sortOrder)
        }.getOrNull()?.use { cursor ->
            val rows = buildList {
                while (size < 4 && cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1).orEmpty())
            }
            val first = rows.firstOrNull() ?: return@use null
            val base = first.second.substringBeforeLast('.')
            rows.firstOrNull { it.second.endsWith(".jpg", true) && it.second.substringBeforeLast('.') == base } ?: first
        } ?: return null
        return Uri.withAppendedPath(collection, newest.first.toString())
    }

    private fun rememberedJpegKey(saveLocationId: String): String = "latest_jpeg_uri:$saveLocationId"

    private fun rememberedJpeg(saveLocationId: String): Uri? =
        prefs.getString(rememberedJpegKey(saveLocationId), null)?.let(Uri::parse)?.takeIf { remembered ->
            runCatching { context.contentResolver.openFileDescriptor(remembered, "r")?.use { true } ?: false }.getOrDefault(false)
        }

    /** True for DNG content (loadThumbnail cannot decode most RAWs). */
    fun isDng(uri: Uri): Boolean =
        context.contentResolver.getType(uri)?.let { it == "image/x-adobe-dng" || it == "image/dng" || it == "image/x-dng" } == true
}
