package com.rawr.camera.vendorvideo

import com.rawr.camera.integration.NativePreviewEngine
import org.json.JSONArray
import org.json.JSONObject

data class VendorVideoKey(
    val tag: String,
    val type: String,
    val values: List<Number>
)

data class VendorVideoEncoder(
    val mime: String,
    val profile: String,
    val bitDepth: Int,
    val bitrateMbps: Int,
    val bitrateRangeMbps: IntRange,
    val cbr: Boolean,
    val maxBFrames: Int
)

data class VendorVideoMode(
    val id: String,
    val uiOrder: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val fallbackMode: String?,
    val flashMode: String,
    val encoder: VendorVideoEncoder,
    val snapshotBuffers: Int?,
    val snapshotKind: String?,
    val operationMode: Int,
    val aeFpsRange: String,
    val videoStabilization: String,
    val opticalStabilization: String,
    val cropRegion: List<Int>?,
    val sessionKeys: List<VendorVideoKey>,
    val requestKeys: List<VendorVideoKey>
) {
    val label: String
        get() = if (width >= 3840 && height >= 2160) "4K $fps" else "${height}p $fps"
}

data class VendorVideoLens(
    val id: String,
    val label: String,
    val order: Int,
    val cameraId: String,
    val physicalId: String,
    val mirror: Boolean,
    val defaultModeId: String?,
    val modes: List<VendorVideoMode>
) {
    val sortedModes: List<VendorVideoMode> get() = modes.sortedBy { it.uiOrder }

    /** The fallback ladder below [modeId] (including [modeId] itself first). */
    fun fallbackChain(modeId: String): List<VendorVideoMode> {
        val result = mutableListOf<VendorVideoMode>()
        val seen = mutableSetOf<String>()
        var current = modes.firstOrNull { it.id == modeId }
        while (current != null && seen.add(current.id)) {
            result += current
            current = current.fallbackMode?.let { id -> modes.firstOrNull { it.id == id } }
        }
        return result
    }
}

data class VendorVideoProfile(
    val id: String,
    val name: String,
    val verified: Boolean,
    val gateName: String,
    val defaultLensId: String,
    val lenses: List<VendorVideoLens>
) {
    val sortedLenses: List<VendorVideoLens>
        get() = lenses.filter { it.modes.isNotEmpty() }.sortedBy { it.order }
    fun lens(id: String): VendorVideoLens? = sortedLenses.firstOrNull { it.id == id }
    fun defaultMode(lens: VendorVideoLens): VendorVideoMode? =
        lens.defaultModeId?.let { id -> lens.modes.firstOrNull { it.id == id } } ?: lens.sortedModes.firstOrNull()
}

/** Kotlin view of the native-validated vendor video profile selected for this device. */
object VendorVideoCatalog {
    private data class FixedMode(val id: String, val uiOrder: Int, val width: Int, val height: Int, val fps: Int)

    private val fixedModes = listOf(
        FixedMode("1080p30", 10, 1920, 1080, 30),
        FixedMode("1080p60", 20, 1920, 1080, 60),
        FixedMode("4k30", 30, 3840, 2160, 30),
        FixedMode("4k60", 40, 3840, 2160, 60)
    ).associateBy { it.id }

    @Volatile private var cached: VendorVideoProfile? = null
    @Volatile private var loaded = false

    fun load(): VendorVideoProfile? {
        cached?.let { return it }
        if (loaded) return null
        synchronized(this) {
            if (!loaded) {
                cached = runCatching {
                    val json = NativePreviewEngine().vendorVideoProfileJson()
                    if (json.isEmpty()) null else parse(json).takeIf { profile ->
                        profile.lenses.any { it.modes.isNotEmpty() }
                    }
                }.getOrNull()
                loaded = true
            }
            return cached
        }
    }

    /** Vendor Video is offered only when the selected profile configures at least one fixed mode. */
    fun available(): Boolean = load()?.let { profile ->
        profile.lenses.any { it.modes.isNotEmpty() }
    } == true

    internal fun parse(json: String): VendorVideoProfile {
        val root = JSONObject(json)
        val lenses = root.getJSONArray("lenses")
        val parsedLenses = (0 until lenses.length()).map { parseLens(lenses.getJSONObject(it)) }
        return VendorVideoProfile(
            id = root.getString("id"),
            name = root.optString("name", root.getString("id")),
            verified = root.optBoolean("verified", false),
            gateName = root.getJSONObject("gate").getString("name"),
            defaultLensId = root.getString("defaultLens"),
            lenses = parsedLenses
        )
    }

    private fun parseLens(json: JSONObject): VendorVideoLens {
        val camera = json.getJSONObject("camera")
        val modesJson = json.getJSONObject("modes")
        val modes = modesJson.keys().asSequence().map { modeId ->
            val fixed = fixedModes[modeId] ?: error("Unknown fixed mode $modeId")
            val mode = modesJson.getJSONObject(modeId)
            val streams = mode.getJSONObject("streams")
            val pub = mode.optJSONObject("public")
            val enc = mode.getJSONObject("encoder")
            val range = enc.getJSONArray("bitrateRangeMbps")
            val snapshot = streams.optJSONObject("snapshot")
            VendorVideoMode(
                id = fixed.id,
                uiOrder = fixed.uiOrder,
                width = fixed.width,
                height = fixed.height,
                fps = fixed.fps,
                fallbackMode = if (mode.has("fallbackMode")) mode.getString("fallbackMode") else null,
                flashMode = mode.getString("flashMode"),
                encoder = VendorVideoEncoder(
                    mime = enc.getString("mime"),
                    profile = enc.getString("profile"),
                    bitDepth = enc.getInt("bitDepth"),
                    bitrateMbps = enc.getInt("bitrateMbps"),
                    bitrateRangeMbps = range.getInt(0)..range.getInt(1),
                    cbr = enc.getBoolean("cbr"),
                    maxBFrames = enc.getInt("maxBFrames")
                ),
                snapshotBuffers = snapshot?.optInt("buffers"),
                snapshotKind = snapshot?.optString("kind"),
                operationMode = mode.getJSONObject("session").optInt("operationMode", 0),
                aeFpsRange = mode.getString("aeFpsRange"),
                videoStabilization = pub?.optString("videoStabilization") ?: "default",
                opticalStabilization = pub?.optString("opticalStabilization") ?: "default",
                cropRegion = pub?.optJSONArray("cropRegion")?.takeIf { it.length() == 4 }?.let { array ->
                    List(4) { index -> array.getInt(index) }
                },
                sessionKeys = parseKeys(mode.optJSONArray("sessionKeys")),
                requestKeys = parseKeys(mode.optJSONArray("requestKeys"))
            )
        }.toList()
        return VendorVideoLens(
            id = json.getString("id"),
            label = json.getString("label"),
            order = json.getInt("order"),
            cameraId = camera.getString("id"),
            physicalId = camera.optString("physical", ""),
            mirror = json.optBoolean("mirror", false),
            defaultModeId = if (json.has("defaultMode")) json.getString("defaultMode") else null,
            modes = modes
        )
    }

    private fun parseKeys(array: JSONArray?): List<VendorVideoKey> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { index ->
            val key = array.getJSONObject(index)
            val values = key.getJSONArray("values")
            VendorVideoKey(
                tag = key.getString("tag"),
                type = key.getString("type"),
                values = (0 until values.length()).map { values.get(it) as Number }
            )
        }
    }
}
