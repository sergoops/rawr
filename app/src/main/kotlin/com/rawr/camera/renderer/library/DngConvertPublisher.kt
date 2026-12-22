package com.rawr.camera.renderer.library

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.rawr.camera.storage.CaptureTime
import com.rawr.camera.storage.SafIo
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Runs one native conversion into a pending MediaStore DNG for MediaStore
 * sources, or into a document next to the source for SAF sources.
 */
class DngConvertPublisher(private val context: Context) {
    class Failure(message: String) : Exception(message)

    /** Blocking; [job] comes from [ConvertNative.newJob] and can be cancelled from another thread. */
    fun convert(entry: DngEntry, conversion: DngConversion, job: Long): Uri {
        require(entry.convertible) { entry.error.ifBlank { "This DNG cannot be converted" } }
        val operationTime = CaptureTime.snapshot()
        val name = DngLibrary.outputName(entry, conversion)
        val output = if (entry.isDocument) createDocumentOutput(entry, name) else createMediaStoreOutput(entry, name)
        try {
            if (entry.isDocument) {
                convertToDocument(entry, output, conversion, job, operationTime)
            } else {
                convertToMediaStore(entry, output, name, conversion, job, operationTime)
            }
            return output
        } catch (t: Throwable) {
            runCatching { deleteOutput(entry, output) }
            throw t
        }
    }

    private fun createMediaStoreOutput(entry: DngEntry, name: String): Uri {
        check(entry.relativePath.isNotBlank()) { "Cannot determine the destination folder for ${entry.name}" }
        val collection = MediaStore.Images.Media.getContentUri(entry.volumeName)
        return checkNotNull(context.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, entry.relativePath)
            if (entry.takenMs > 0) put(MediaStore.Images.Media.DATE_TAKEN, entry.takenMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        })) { "Cannot create $name" }
    }

    private fun createDocumentOutput(entry: DngEntry, name: String): Uri {
        val treeUri = entry.treeUri?.toUri() ?: throw Failure("Missing SAF folder for ${entry.name}")
        val treeDocument = entry.treeDocumentId ?: DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocument)
        if (!SafIo.hasWritePermission(context, treeUri)) {
            throw Failure("Folder access was revoked. Choose the folder again.")
        }
        return DocumentsContract.createDocument(context.contentResolver, parent, "image/x-adobe-dng", name)
            ?: throw Failure("Cannot create $name")
    }

    private fun convertToMediaStore(
        entry: DngEntry, output: Uri, name: String, conversion: DngConversion, job: Long,
        operationTime: CaptureTime
    ) {
        val resolver = context.contentResolver
        val error = SafIo.withReadPath(context, entry.uri, "rawr-convert-src") { sourcePath ->
            resolver.openFileDescriptor(output, "rw")?.use { target ->
                ConvertNative.convert(job, sourcePath, "/proc/self/fd/${target.fd}", conversion.nativeMode,
                    operationTime.wallClockUnixMillis, operationTime.utcOffsetMinutes)
            } ?: throw Failure("Cannot write $name")
        }
        if (error == "cancelled") throw CancellationException("Conversion cancelled")
        if (error.isNotEmpty()) throw Failure(error)
        // The scanner reads these from the DNG too; set them so the row is
        // complete the moment it is published.
        check(resolver.update(output, ContentValues().apply {
            put(MediaStore.Images.Media.WIDTH, outputSize(entry.width, conversion))
            put(MediaStore.Images.Media.HEIGHT, outputSize(entry.height, conversion))
            put(MediaStore.Images.Media.ORIENTATION, degrees(entry.orientation))
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }, null, null) > 0) { "Publishing $name failed" }
    }

    private fun convertToDocument(
        entry: DngEntry, output: Uri, conversion: DngConversion, job: Long,
        operationTime: CaptureTime
    ) {
        // SAF providers may expose non-seekable FDs, while the native converter
        // opens its destination with fopen("w+b"). Convert into the app cache
        // and stream-copy into the created document.
        val temp = File(context.cacheDir, "rawr-convert-out-${UUID.randomUUID()}.dng")
        try {
            val error = SafIo.withReadPath(context, entry.uri, "rawr-convert-src") { sourcePath ->
                ConvertNative.convert(job, sourcePath, temp.path, conversion.nativeMode,
                    operationTime.wallClockUnixMillis, operationTime.utcOffsetMinutes)
            }
            if (error == "cancelled") throw CancellationException("Conversion cancelled")
            if (error.isNotEmpty()) throw Failure(error)
            SafIo.copyToDocument(context, output, temp)
        } finally {
            temp.delete()
        }
    }

    private fun deleteOutput(entry: DngEntry, output: Uri) {
        if (entry.isDocument) SafIo.delete(context, output)
        else runCatching { context.contentResolver.delete(output, null, null) }
    }

    /** Output side length, as the native converter computes it. */
    private fun outputSize(value: Int, conversion: DngConversion): Int = when (conversion) {
        DngConversion.Lossless -> value
        DngConversion.Quarter -> value / 2
        DngConversion.Sixteenth -> value / 4
        DngConversion.Eighth -> ((value / 2) / Math.sqrt(2.0)).toInt() and 1.inv()
    }

    private fun degrees(orientation: Int): Int = when (orientation) {
        3, 4 -> 180
        5, 6 -> 90
        7, 8 -> 270
        else -> 0
    }
}
