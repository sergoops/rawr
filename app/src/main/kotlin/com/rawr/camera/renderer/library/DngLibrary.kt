package com.rawr.camera.renderer.library

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.rawr.camera.settings.model.SettingsCatalog
import com.rawr.camera.settings.model.SettingsValues
import com.rawr.camera.settings.model.effectiveDngSaveLocationId
import com.rawr.camera.settings.preferences.SettingsPreferencesStore
import com.rawr.camera.storage.CaptureSaveLocation
import com.rawr.camera.storage.SafIo
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One DNG in MediaStore or a granted SAF tree, with what the native probe found. */
data class DngEntry(
    val key: String,
    val uri: Uri,
    val name: String,
    val relativePath: String,
    val size: Long,
    val modifiedMs: Long,
    val takenMs: Long,
    val volumeName: String = MediaStore.VOLUME_EXTERNAL_PRIMARY,
    val treeUri: String? = null,
    val documentId: String? = null,
    val treeDocumentId: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val orientation: Int = 1,
    val rawr: Boolean = false,
    val convertible: Boolean = false,
    val model: String = "",
    val error: String = "",
    /** Output sizes (MP, as in the file suffix) already converted from this file. */
    val converted: Set<Int> = emptySet(),
    /** This file is itself a converter output (…_RAWR<mp>.dng). */
    val conversionOutput: Boolean = false
) {
    val isDocument: Boolean get() = treeUri != null
    val locationKey: String get() = if (treeUri != null) "tree:$treeUri" else "$volumeName:$relativePath"
    val megapixels: Double get() = width.toDouble() * height / 1e6
    val highRes: Boolean get() = width.toLong() * height >= HIGH_RES_PIXELS && !conversionOutput

    companion object {
        const val HIGH_RES_PIXELS = 150_000_000L

        fun mediaKey(id: Long, volumeName: String = MediaStore.VOLUME_EXTERNAL_PRIMARY): String =
            "media:$volumeName:$id"

        fun documentKey(treeUri: String, documentId: String): String = "doc:$treeUri#$documentId"

        /** Legacy numeric library/queue ids were MediaStore ids on the primary volume. */
        fun legacyMediaKey(id: Long): String = mediaKey(id)
    }
}

/** Conversion targets; mode matches cpp/jni/ConvertJni.cpp. */
enum class DngConversion(val nativeMode: Int, val label: String, val pixelFraction: Double) {
    Lossless(0, "Lossless", 1.0),
    Quarter(1, "1/4", 0.25),
    Eighth(2, "1/8", 0.125),
    Sixteenth(3, "1/16", 0.0625);

    /** Megapixels in the output name, e.g. 200MP -> 50 for [Quarter]. */
    fun outputMegapixels(entry: DngEntry): Int = (entry.megapixels * pixelFraction).toInt().coerceAtLeast(1)
}

/**
 * DNG library: scans MediaStore across external volumes plus the granted SAF
 * DNG folders, probes each new or changed file once (cached by key, size and
 * modification time), produces RAW thumbnails, and rescans on changes.
 */
class DngLibrary private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanLock = Mutex()
    // RAW thumbnails decode whole tile rows; four at a time bounds memory.
    private val thumbnailSlots = Semaphore(4)
    private val indexFile = File(context.filesDir, "dng_library/index.json")
    private val thumbDir = File(context.cacheDir, "dng_thumbs")
    private val probes = ConcurrentHashMap<String, JSONObject>()
    private val mutableEntries = MutableStateFlow<List<DngEntry>>(emptyList())
    private val mutableScanning = MutableStateFlow(false)
    val entries: StateFlow<List<DngEntry>> = mutableEntries.asStateFlow()
    val scanning: StateFlow<Boolean> = mutableScanning.asStateFlow()
    private var observer: ContentObserver? = null
    private val treeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = requestScan(delayMs = 400)
    }
    private var treeObserverUris: Set<String> = emptySet()
    private var settingsJob: Job? = null
    private var pendingScan: Job? = null
    @Volatile private var activeLocations: List<String>? = null
    private val settings by lazy { SettingsPreferencesStore.editor(context, SettingsCatalog.initialState().values) }

    init {
        runCatching {
            val json = JSONObject(indexFile.readText())
            json.keys().forEach { stored ->
                val key = stored.toLongOrNull()?.let(DngEntry::legacyMediaKey) ?: stored
                probes[key] = json.getJSONObject(stored)
            }
        }
    }

    /** Starts auto scanning (idempotent): one scan now, then on MediaStore/settings changes. */
    fun watch() {
        if (observer == null) {
            observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = requestScan(delayMs = 1500)
            }.also {
                context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, it)
            }
        }
        if (settingsJob == null) {
            settingsJob = scope.launch {
                settings.values.collect { values ->
                    val next = treeLocations(values)
                    updateTreeObservers(next)
                    if (next != activeLocations) {
                        activeLocations = next
                        requestScan(delayMs = 150)
                    }
                }
            }
        }
        requestScan()
    }

    private fun updateTreeObservers(locations: List<String>) {
        val wanted = locations.mapNotNullTo(mutableSetOf()) { id ->
            if (id.startsWith("storage.tree:")) id.removePrefix("storage.tree:") else null
        }
        if (wanted == treeObserverUris) return
        // unregisterContentObserver removes this observer from every URI.
        runCatching { context.contentResolver.unregisterContentObserver(treeObserver) }
        wanted.forEach { treeString ->
            runCatching {
                val treeUri = treeString.toUri()
                val documentId = DocumentsContract.getTreeDocumentId(treeUri)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
                context.contentResolver.registerContentObserver(children, true, treeObserver)
            }
        }
        treeObserverUris = wanted
    }

    fun requestScan(delayMs: Long = 0) {
        pendingScan?.cancel()
        pendingScan = scope.launch {
            if (delayMs > 0) delay(delayMs)
            scan()
        }
    }

    suspend fun scan() = scanLock.withLock {
        mutableScanning.value = true
        try {
            val locations = activeLocations ?: treeLocations(settings.state.value)
            val rows = queryAll(locations)
            // Publish the list immediately, then fill in probes as they finish.
            mutableEntries.value = withOutputs(rows.map { it.withProbe(probes[it.key], it) })
            val stale = rows.filter { row ->
                val cached = probes[row.key]
                cached == null || cached.optLong("size") != row.size || cached.optLong("modified") != row.modifiedMs ||
                    cached.optInt("version") != PROBE_VERSION
            }
            var changed = stale.isNotEmpty()
            var published = android.os.SystemClock.elapsedRealtime()
            stale.chunked(4).forEach { batch ->
                coroutineScope { batch.map { row -> async { probes[row.key] = probe(row) } }.awaitAll() }
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - published >= 300) {
                    mutableEntries.value = withOutputs(rows.map { it.withProbe(probes[it.key], it) })
                    published = now
                }
            }
            if (stale.isNotEmpty()) mutableEntries.value = withOutputs(rows.map { it.withProbe(probes[it.key], it) })
            val live = rows.map { it.key }.toSet()
            if (probes.keys.retainAll(live)) changed = true
            if (changed) saveIndex()
        } finally {
            mutableScanning.value = false
        }
    }

    /** Cached RAW thumbnail, rotated for display; generated on first use. */
    suspend fun thumbnail(entry: DngEntry, maxSide: Int = 256): Bitmap? = withContext(Dispatchers.IO) {
        val file = File(thumbDir, "${cacheName(entry.key)}_${entry.modifiedMs}_$maxSide.jpg")
        BitmapFactory.decodeFile(file.path)?.let { return@withContext it }
        thumbnailSlots.withPermit { BitmapFactory.decodeFile(file.path) ?: render(entry, maxSide, file) }
    }

    /** Uncached RAW thumbnail of any DNG URI, rotated for display (capture screen). */
    suspend fun thumbnail(uri: Uri, maxSide: Int = 256): Bitmap? = withContext(Dispatchers.IO) {
        thumbnailSlots.withPermit { rawThumbnail(uri, maxSide) }
    }

    /** RAW thumbnail rotated by the file's own orientation, so it need not wait for the scan's probe. */
    private fun rawThumbnail(uri: Uri, maxSide: Int): Bitmap? = runCatching {
        SafIo.withReadPath(context, uri, "rawr-thumb") { path ->
            val orientation = ConvertNative.probe(path).split('\n')
                .let { if (it.firstOrNull() == "ok") it.getOrNull(5)?.toIntOrNull() else null } ?: 1
            val pixels = ConvertNative.thumbnail(path, maxSide) ?: return@withReadPath null
            orient(Bitmap.createBitmap(pixels, 2, pixels[0], pixels[0], pixels[1], Bitmap.Config.ARGB_8888), orientation)
        }
    }.getOrNull()

    private fun render(entry: DngEntry, maxSide: Int, file: File): Bitmap? {
        val rotated = rawThumbnail(entry.uri, maxSide) ?: return null
        runCatching {
            thumbDir.mkdirs()
            val temp = File(thumbDir, file.name + ".tmp")
            temp.outputStream().use { rotated.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            temp.renameTo(file)
        }
        return rotated
    }

    private fun queryAll(locations: List<String>): List<DngEntry> {
        val fullPhotoAccess = hasFullPhotoAccess()
        val media = queryMediaStore()
        val trees = locations.distinct().filter { requiresDocumentScan(it, fullPhotoAccess) }.flatMap { id ->
            queryTree(id.removePrefix("storage.tree:"))
        }
        return mergeRows(media + trees)
    }

    internal fun requiresDocumentScan(
        id: String,
        fullPhotoAccess: Boolean = hasFullPhotoAccess()
    ): Boolean {
        if (!id.startsWith("storage.tree:")) return false
        val tree = id.removePrefix("storage.tree:").toUri()
        if (tree.authority != CaptureSaveLocation.EXTERNAL_STORAGE_AUTHORITY) return true
        // MediaStore covers local trees only under full photo access; with partial
        // or no photo permission scan the granted SAF folders directly.
        return !fullPhotoAccess
    }

    private fun hasFullPhotoAccess(): Boolean {
        val images = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.READ_MEDIA_IMAGES
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!images) return false
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val selected = androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (selected) return false
        }
        return true
    }

    internal fun queryForTest(locations: List<String>): List<DngEntry> = queryAll(locations)

    private fun queryMediaStore(): List<DngEntry> {
        val volumes = runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull().orEmpty()
            .ifEmpty { setOf(MediaStore.VOLUME_EXTERNAL_PRIMARY) }
        return volumes.toList().flatMap { volume ->
            runCatching { queryVolume(volume) }.getOrDefault(emptyList())
        }
    }

    private fun queryVolume(volumeName: String): List<DngEntry> {
        val collection = MediaStore.Images.Media.getContentUri(volumeName)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_TAKEN
        )
        val selection = "(${MediaStore.Images.Media.MIME_TYPE} IN (?, ?, ?) OR " +
            "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?) AND ${MediaStore.Images.Media.IS_PENDING} = 0"
        val args = arrayOf("image/x-adobe-dng", "image/dng", "image/x-dng", "%.dng")
        val order = "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media._ID} DESC"
        return context.contentResolver.query(collection, projection, selection, args, order)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val modifiedMs = c.getLong(4) * 1000L
                    val taken = c.getLong(5).takeIf { it > 0 } ?: modifiedMs
                    add(DngEntry(
                        key = DngEntry.mediaKey(id, volumeName),
                        uri = ContentUris.withAppendedId(collection, id),
                        name = c.getString(1) ?: "DNG",
                        relativePath = c.getString(2) ?: "",
                        size = c.getLong(3),
                        modifiedMs = modifiedMs,
                        takenMs = taken,
                        volumeName = volumeName
                    ))
                }
            }
        } ?: emptyList()
    }

    internal fun queryTree(treeUriString: String): List<DngEntry> = runCatching {
        val treeUri = treeUriString.toUri()
        if (!SafIo.hasReadPermission(context, treeUri)) return@runCatching emptyList()
        val treeDocument = DocumentsContract.getTreeDocumentId(treeUri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocument)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        context.contentResolver.query(children, projection, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val documentId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (!isDng(name, mime)) continue
                    val modifiedMs = if (c.isNull(4)) 0L else c.getLong(4)
                    add(DngEntry(
                        key = DngEntry.documentKey(treeUriString, documentId),
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId),
                        name = name,
                        relativePath = "",
                        size = if (c.isNull(3)) 0L else c.getLong(3),
                        modifiedMs = modifiedMs,
                        takenMs = modifiedMs,
                        volumeName = "",
                        treeUri = treeUriString,
                        documentId = documentId,
                        treeDocumentId = treeDocument
                    ))
                }
            }
        } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun probe(row: DngEntry): JSONObject {
        val result = runCatching {
            SafIo.withReadPath(context, row.uri, "rawr-probe") { path -> ConvertNative.probe(path) }
        }.getOrElse { "error\n${it.message}" }.split('\n')
        return JSONObject().apply {
            put("version", PROBE_VERSION)
            put("size", row.size)
            put("modified", row.modifiedMs)
            if (result.firstOrNull() == "ok" && result.size >= 10) {
                put("width", result[1].toInt())
                put("height", result[2].toInt())
                put("orientation", result[5].toInt())
                put("rawr", result[6] == "1")
                put("convertible", result[7] == "1")
                put("model", listOf(result[8], result[9]).filter { it.isNotBlank() }.let { parts ->
                    // Avoid "vivo vivo X300 Ultra".
                    if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) parts[1] else parts.joinToString(" ")
                })
            } else {
                put("error", result.getOrNull(1) ?: "Cannot read DNG")
            }
        }
    }

    private fun DngEntry.withProbe(json: JSONObject?, row: DngEntry): DngEntry {
        if (json == null || json.optLong("size") != row.size || json.optLong("modified") != row.modifiedMs ||
            json.optInt("version") != PROBE_VERSION) return this
        return copy(
            width = json.optInt("width"),
            height = json.optInt("height"),
            orientation = json.optInt("orientation", 1),
            rawr = json.optBoolean("rawr"),
            convertible = json.optBoolean("convertible"),
            model = json.optString("model"),
            error = json.optString("error")
        )
    }

    /** Marks converter outputs and records, per source location, which sizes exist. */
    internal fun withOutputs(list: List<DngEntry>): List<DngEntry> {
        val outputs = HashMap<String, MutableSet<Int>>()
        for (entry in list) {
            val match = OUTPUT_NAME.matchEntire(entry.name) ?: continue
            val group = entry.locationKey + "|" + match.groupValues[1].lowercase()
            outputs.getOrPut(group) { mutableSetOf() } += match.groupValues[2].toInt()
        }
        return list.map { entry ->
            val output = OUTPUT_NAME.matches(entry.name)
            val group = entry.locationKey + "|" + baseName(entry.name).lowercase()
            val converted = outputs[group].orEmpty()
            if (output || converted.isNotEmpty()) entry.copy(converted = converted, conversionOutput = output) else entry
        }
    }

    private fun saveIndex() {
        runCatching {
            indexFile.parentFile?.mkdirs()
            val json = JSONObject()
            probes.forEach { (key, probe) -> json.put(key, probe) }
            val temp = File(indexFile.path + ".tmp")
            temp.writeText(json.toString())
            temp.renameTo(indexFile)
        }
    }

    companion object {
        /** Bump when the probe JSON or key format gains fields so cached entries are re-probed. */
        private const val PROBE_VERSION = 3

        private val DNG_MIME = setOf("image/x-adobe-dng", "image/dng", "image/x-dng")

        /** Converter output name: <base>_RAWR<mp>.dng */
        val OUTPUT_NAME = Regex("(.+)_RAWR(\\d+)\\.dng", RegexOption.IGNORE_CASE)

        fun baseName(name: String): String = name.substringBeforeLast('.')

        fun outputName(entry: DngEntry, conversion: DngConversion): String =
            "${baseName(entry.name)}_RAWR${conversion.outputMegapixels(entry)}.dng"

        private fun isDng(name: String, mime: String): Boolean =
            mime.lowercase() in DNG_MIME || name.endsWith(".dng", ignoreCase = true)

        internal fun mergeRows(rows: List<DngEntry>): List<DngEntry> =
            rows.distinctBy { it.uri.toString() }
                .distinctBy(::mergeLocationKey)
                .distinctBy { it.locationKey + "|" + it.name.lowercase() }
                .sortedWith(compareByDescending<DngEntry> { it.takenMs }.thenByDescending { it.key })

        /** Local MediaStore and local SAF rows for one folder must collapse to one entry. */
        private fun mergeLocationKey(entry: DngEntry): String {
            val docId = entry.documentId
            val authority = entry.treeUri?.toUri()?.authority
            if (docId != null && authority == CaptureSaveLocation.EXTERNAL_STORAGE_AUTHORITY) {
                val root = docId.substringBefore(':', "")
                val parent = docId.substringAfter(':', "").substringBeforeLast('/', "").trim('/')
                val volume = if (root == "primary") MediaStore.VOLUME_EXTERNAL_PRIMARY else root.lowercase()
                if (root.isNotEmpty()) return "$volume|$parent|${entry.name.lowercase()}"
            }
            if (!entry.isDocument) return "${entry.volumeName}|${entry.relativePath.trimEnd('/')}|${entry.name.lowercase()}"
            return "${entry.locationKey}|${entry.name.lowercase()}"
        }

        private fun cacheName(key: String): String =
            MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        internal fun treeLocations(values: SettingsValues): List<String> =
            listOf(values.effectiveDngSaveLocationId, values.saveLocationId)
                .filter { it.startsWith("storage.tree:") }
                .distinct()

        @Volatile private var instance: DngLibrary? = null

        fun get(context: Context): DngLibrary =
            instance ?: synchronized(this) { instance ?: DngLibrary(context.applicationContext).also { instance = it } }

        internal fun createForTest(context: Context): DngLibrary = DngLibrary(context.applicationContext)

        internal fun orient(bitmap: Bitmap, orientation: Int): Bitmap {
            val m = Matrix()
            when (orientation) {
                2 -> m.setScale(-1f, 1f)
                3 -> m.setRotate(180f)
                4 -> m.setScale(1f, -1f)
                5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
                6 -> m.setRotate(90f)
                7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
                8 -> m.setRotate(-90f)
                else -> return bitmap
            }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        }
    }
}
