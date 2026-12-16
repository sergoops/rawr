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
    val familyId: String,
    val uiOrder: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val fallbackMode: String?,
    val flashMode: String,
    val encoder: VendorVideoEncoder,
    val sessionKeys: List<VendorVideoKey>,
    val requestKeys: List<VendorVideoKey>
) {
    val label: String get() = if (width >= 3840) "${width / 2}x${height / 2}/${fps}" else "${height}p$fps"
}

data class VendorVideoFamily(
    val id: String,
    val sessionClass: String,
    val template: String,
    val snapshotBuffers: Int?,
    val aeFpsRange: String,
    val videoStabilization: String,
    val opticalStabilization: String,
    val sessionKeys: List<VendorVideoKey>,
    val requestKeys: List<VendorVideoKey>
)

data class VendorVideoLens(
    val id: String,
    val label: String,
    val order: Int,
    val cameraId: String,
    val physicalId: String,
    val mirror: Boolean,
    val defaultModeId: String,
    val families: Map<String, VendorVideoFamily>,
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
    val sortedLenses: List<VendorVideoLens> get() = lenses.sortedBy { it.order }
    fun lens(id: String): VendorVideoLens? = lenses.firstOrNull { it.id == id }
    fun defaultMode(lens: VendorVideoLens): VendorVideoMode? =
        lens.modes.firstOrNull { it.id == lens.defaultModeId } ?: lens.sortedModes.firstOrNull()
}

/** Kotlin view of the native-validated vendor video profile selected for this device. */
object VendorVideoCatalog {
    @Volatile private var cached: VendorVideoProfile? = null
    @Volatile private var loaded = false

    fun load(): VendorVideoProfile? {
        cached?.let { return it }
        if (loaded) return null
        synchronized(this) {
            if (!loaded) {
                cached = runCatching {
                    val json = NativePreviewEngine().vendorVideoProfileJson()
                    if (json.isEmpty()) null else parse(json)
                }.getOrNull()
                loaded = true
            }
            return cached
        }
    }

    fun available(): Boolean = load() != null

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
        val familiesJson = json.getJSONArray("families")
        val families = (0 until familiesJson.length()).map {
            val family = familiesJson.getJSONObject(it)
            val session = family.getJSONObject("session")
            val streams = family.getJSONObject("streams")
            val pub = family.optJSONObject("public")
            VendorVideoFamily(
                id = family.getString("id"),
                sessionClass = session.getString("class"),
                template = session.getString("template"),
                snapshotBuffers = streams.optJSONObject("snapshot")?.optInt("buffers"),
                aeFpsRange = family.getString("aeFpsRange"),
                videoStabilization = pub?.optString("videoStabilization") ?: "default",
                opticalStabilization = pub?.optString("opticalStabilization") ?: "default",
                sessionKeys = parseKeys(family.optJSONArray("sessionKeys")),
                requestKeys = parseKeys(family.optJSONArray("requestKeys"))
            )
        }.associateBy { it.id }
        val modesJson = json.getJSONArray("modes")
        val modes = (0 until modesJson.length()).map {
            val mode = modesJson.getJSONObject(it)
            val enc = mode.getJSONObject("encoder")
            val range = enc.getJSONArray("bitrateRangeMbps")
            VendorVideoMode(
                id = mode.getString("id"),
                familyId = mode.getString("family"),
                uiOrder = mode.getInt("uiOrder"),
                width = mode.getInt("width"),
                height = mode.getInt("height"),
                fps = mode.getInt("fps"),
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
                sessionKeys = parseKeys(mode.optJSONArray("sessionKeys")),
                requestKeys = parseKeys(mode.optJSONArray("requestKeys"))
            )
        }
        return VendorVideoLens(
            id = json.getString("id"),
            label = json.getString("label"),
            order = json.getInt("order"),
            cameraId = camera.getString("id"),
            physicalId = camera.optString("physical", ""),
            mirror = json.optBoolean("mirror", false),
            defaultModeId = json.getString("defaultMode"),
            families = families,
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
