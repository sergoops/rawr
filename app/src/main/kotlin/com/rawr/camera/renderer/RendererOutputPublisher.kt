package com.rawr.camera.renderer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.BaseColumns
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.rawr.camera.settings.model.SettingsCatalog
import com.rawr.camera.storage.CaptureSaveLocation
import com.rawr.camera.storage.SafIo
import androidx.core.net.toUri
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Publication adapter; native renderers receive an output descriptor only. */
internal class RendererOutputPublisher(private val context: Context) {
    private fun destination(saveLocationId: String): CaptureSaveLocation =
        runCatching { CaptureSaveLocation.fromId(saveLocationId) }.getOrElse {
            CaptureSaveLocation.fromId(SettingsCatalog.initialState().values.saveLocationId)
        }

    fun exists(uri: Uri): Boolean = runCatching {
        val column = if (uri.authority == MediaStore.AUTHORITY) BaseColumns._ID else DocumentsContract.Document.COLUMN_DOCUMENT_ID
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    fun isPublished(uri: Uri): Boolean =
        uri.authority == MediaStore.AUTHORITY && (context.contentResolver.query(
            uri, arrayOf(MediaStore.Images.Media.IS_PENDING), null, null, null
        )?.use { it.moveToFirst() && it.getInt(0) == 0 } ?: false)

    fun createPending(saveLocationId: String, displayName: String): Uri {
        val dest = destination(saveLocationId)
        val tree = dest.treeUri?.toUri()
        if (dest.relativePath.isNotBlank()) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, dest.relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val mediaUri = if (tree == null) context.contentResolver.insert(dest.imagesCollection(), values)
            else runCatching { context.contentResolver.insert(dest.imagesCollection(), values) }.getOrNull()
            if (mediaUri != null) return mediaUri
        }
        if (tree == null) {
            throw IllegalStateException(
                if (dest.relativePath.isNotBlank()) "Cannot create $displayName"
                else "Save Location folder is unavailable"
            )
        }
        return SafIo.createDocument(context, tree, "image/jpeg", displayName)
    }

    fun write(uri: Uri, render: (Int) -> Unit) = SafIo.writeWithFd(context, uri, render)

    /** [takenMillis]: the source capture time; null leaves the scanner's EXIF reading. */
    fun publish(uri: Uri, takenMillis: Long? = null) {
        if (uri.authority != MediaStore.AUTHORITY) return
        check(context.contentResolver.update(uri, ContentValues().apply {
            if (takenMillis != null) put(MediaStore.Images.Media.DATE_TAKEN, takenMillis)
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }, null, null) > 0) { "JPEG publication failed" }
    }

    fun delete(uri: Uri) = SafIo.delete(context, uri)
}

/**
 * DATE_TAKEN for a source DNG's EXIF capture time. Without OffsetTimeOriginal
 * the local time is read in [zone]: the scanner trusts an offset-less date only
 * while the file's modification time matches the capture, which an export never does.
 */
internal object SourceCaptureTime {
    private val format = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    fun takenMillis(dateTimeOriginal: String, offsetTimeOriginal: String, subsecTimeOriginal: String,
                    zone: ZoneId = ZoneId.systemDefault()): Long? {
        val local = runCatching { LocalDateTime.parse(dateTimeOriginal.trim(), format) }.getOrNull() ?: return null
        val offset = offsetTimeOriginal.trim().takeIf { it.isNotEmpty() }?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
        val instant = if (offset != null) local.toInstant(offset) else local.atZone(zone).toInstant()
        val subsec = subsecTimeOriginal.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        return instant.toEpochMilli() + (subsec?.take(3)?.padEnd(3, '0')?.toLong() ?: 0L)
    }
}
