package com.rawr.camera.vendorvideo

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rawr.camera.BuildConfig
import com.rawr.camera.integration.VendorCameraGate
import com.rawr.camera.settings.model.SettingsCatalog
import com.rawr.camera.settings.model.VideoEncoderConfig
import com.rawr.camera.settings.preferences.SettingsPreferencesStore
import com.rawr.camera.storage.CaptureFileNames
import com.rawr.camera.storage.CaptureTime
import com.rawr.camera.storage.VideoOutputStore
import com.rawr.camera.video.NativeAvEngine
import com.rawr.camera.video.VideoAudioInput
import com.rawr.camera.video.VideoTimestampPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class VendorVideoTelemetry(
    val shutterNs: Long? = null,
    val iso: Int? = null,
    val ev: Double? = null,
    val focusDiopters: Float? = null,
    val fps: Double? = null
)

data class VendorVideoUiState(
    val profileAvailable: Boolean = false,
    val profileId: String = "",
    val verified: Boolean = false,
    val lenses: List<VendorVideoLens> = emptyList(),
    val lens: VendorVideoLens? = null,
    val modes: List<VendorVideoMode> = emptyList(),
    val mode: VendorVideoMode? = null,
    val bitrateMbps: Int = 0,
    val bitrateRange: IntRange = 1..400,
    val audioLabel: String = "",
    val recording: Boolean = false,
    val busy: Boolean = false,
    val status: String = "",
    val elapsedMs: Long = 0L,
    val error: String? = null,
    val previewRotationDegrees: Int = 0,
    val mirror: Boolean = false,
    val cameraGranted: Boolean = false,
    val telemetry: VendorVideoTelemetry = VendorVideoTelemetry()
)

/**
 * Lifecycle/controller for the vendor video mode: catalog/profile selection, public Camera2 preview,
 * vendor recording session (gate/key40 + encoder surface), native HEVC/AAC recorder, MediaStore/recovery and
 * fallback down [VendorVideoMode.fallbackMode].
 */
class VendorVideoViewModel(application: Application) : AndroidViewModel(application) {
    private val context: Context = application.applicationContext
    private val profile: VendorVideoProfile? = VendorVideoCatalog.load()
    private val prefs = context.getSharedPreferences("vendor_video", Context.MODE_PRIVATE)
    private val settingsEditor = SettingsPreferencesStore.editor(context, SettingsCatalog.initialState().values)
    private val gate = VendorCameraGate(context)
    private val outputStore = VideoOutputStore(context)
    private val engine = NativeAvEngine()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(VendorVideoUiState(profileAvailable = profile != null))
    val state: StateFlow<VendorVideoUiState> = _state.asStateFlow()

    private var previewTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var session: VendorVideoSession? = null
    @Volatile private var hostStopped = true
    private val startLock = Any()
    private var startGeneration = 0
    private var inFlightStart: NativeExternalRecorder? = null
    private var errorAfterPreviewReady: String? = null
    private var displayRotationDegrees = 0
    private var deviceRotationDegrees = 0
    private var cameraGranted = false
    private var audioInput = VideoAudioInput()
    private var saveLocationId = "storage.dcim_camera"
    private var audioBitrateKbps = 192
    private var encoderSettings = VideoEncoderConfig()

    private var recorder: NativeExternalRecorder? = null
    private var starting = false
    private var stopping = false
    private var pendingStart: PendingStart? = null
    private var timerJob: Job? = null
    private var startedAtMs = 0L

    private data class PendingStart(
        val chain: List<VendorVideoMode>,
        val index: Int,
        val rotationDegrees: Int,
        var lastError: String? = null
    )

    private class NativeExternalRecorder(
        val handle: Long,
        val surface: Surface,
        val uri: android.net.Uri,
        val index: File,
        val journal: File,
        val displayName: String,
    ) {
        var finished = false
    }

    private sealed class StartOutcome {
        class Started(val recorder: NativeExternalRecorder) : StartOutcome()
        class Failed(val error: Throwable) : StartOutcome()
        object Discarded : StartOutcome()
    }

    init {
        if (profile == null) {
            _state.value = _state.value.copy(
                error = "Vendor Video is not configured for this device"
            )
        } else {
            val lensId = prefs.getString(KEY_LENS, null)?.takeIf { profile.lens(it) != null }
                ?: profile.defaultLensId.takeIf { profile.lens(it) != null }
                ?: profile.sortedLenses.firstOrNull()?.id
            selectLensInternal(profile.lens(lensId.orEmpty()), persist = false)
        }
        viewModelScope.launch {
            settingsEditor.state.collect { values ->
                val encoder = values.videoEncoder.sanitized()
                encoderSettings = encoder
                audioBitrateKbps = encoder.audioBitrateKbps
                audioInput = VideoAudioInput.of(encoder)
                saveLocationId = values.saveLocationId
                val gain = if (encoder.audioGainDb != 0) " · ${encoder.audioGainDb} dB" else ""
                val cut = if (encoder.audioLowCutHz > 0) " · HPF ${encoder.audioLowCutHz} Hz" else ""
                _state.value = _state.value.copy(
                    audioLabel = "${audioInput.channels} ch · AAC ${encoder.audioBitrateKbps} kbps · " +
                        "${encoder.audioSource.label}$gain$cut"
                )
            }
        }
    }

    fun onCameraPermission(granted: Boolean) {
        cameraGranted = granted
        _state.value = _state.value.copy(cameraGranted = granted)
        if (!granted) {
            _state.value = _state.value.copy(error = "Camera permission required")
            return
        }
        startPreviewIfReady()
    }

    fun onPreviewAvailable(texture: SurfaceTexture) {
        Log.i(TAG, "PREVIEW_AVAILABLE display=$displayRotationDegrees rotation=${_state.value.previewRotationDegrees}")
        previewTexture = texture
        texture.setDefaultBufferSize(1920, 1080)
        previewSurface?.let { runCatching { it.release() } }
        previewSurface = Surface(texture)
        startPreviewIfReady()
    }

    fun onPreviewDestroyed() {
        Log.i(TAG, "PREVIEW_DESTROYED session=${session != null} surface=${previewSurface != null}")
        closeSession()
        previewSurface?.let { runCatching { it.release() } }
        previewSurface = null
        previewTexture = null
    }

    fun onHostStart() {
        synchronized(startLock) { hostStopped = false }
        Log.i(TAG, "HOST_START texture=${previewTexture != null} surface=${previewSurface != null} rotation=${_state.value.previewRotationDegrees}")
        if (previewSurface == null) previewTexture?.let {
            // Reusing a TextureView's SurfaceTexture after a window detach: keep the stream at the profile
            // mode size so the preview transform math stays valid.
            it.setDefaultBufferSize(1920, 1080)
            previewSurface = Surface(it)
        }
        startPreviewIfReady()
    }

    /**
     * Called from Activity.onStop: stop any active recording, release the camera and the vendor gate, and leave no
     * pending MediaStore item behind. Camera teardown and MP4 finalization run on an IO scope so onStop does not ANR.
     */
    fun onHostStop() {
        Log.i(TAG, "HOST_STOP session=${session != null} recorder=${recorder != null} rotation=${_state.value.previewRotationDegrees}")
        val pendingRecorder = synchronized(startLock) {
            hostStopped = true
            startGeneration++
            val pending = inFlightStart
            inFlightStart = null
            pending
        }
        errorAfterPreviewReady = null
        timerJob?.cancel()
        timerJob = null
        val activeSession = session
        session = null
        val activeRecorder = recorder
        recorder = null
        starting = false
        stopping = false
        pendingStart = null
        val surface = previewSurface
        previewSurface = null
        _state.value = _state.value.copy(
            recording = false, busy = false, status = "", elapsedMs = 0L,
            telemetry = VendorVideoTelemetry()
        )
        cleanupScope.launch {
            if (activeRecorder != null) {
                finishExternalRecording(activeSession, activeRecorder, publish = true, waitForBoundary = true)
            } else {
                runCatching { activeSession?.stopVendorSession() }
                runCatching { activeSession?.close() }
            }
            if (pendingRecorder != null) runCatching { finishRecorder(pendingRecorder, publish = false) }
            surface?.let { runCatching { it.release() } }
        }
    }

    fun updateDisplayRotation(degrees: Int) {
        Log.i(TAG, "UPDATE_DISPLAY_ROTATION $displayRotationDegrees -> $degrees session=${session != null}")
        displayRotationDegrees = degrees
        refreshRotation()
    }

    /** Physical device rotation from the capture screen's orientation sensor; used for video metadata rotation. */
    fun updateDeviceRotation(degrees: Int) {
        deviceRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun selectLens(id: String) {
        if (starting || stopping || _state.value.recording || _state.value.busy) return
        val lens = profile?.lens(id) ?: return
        prefs.edit().putString(KEY_LENS, id).apply()
        selectLensInternal(lens, persist = true)
        restartPreview()
    }

    fun selectMode(id: String) {
        if (starting || stopping || _state.value.recording || _state.value.busy) return
        val lens = _state.value.lens ?: return
        val mode = lens.modes.firstOrNull { it.id == id } ?: return
        prefs.edit().putString(modeKey(lens.id), mode.id).apply()
        applyMode(lens, mode)
    }

    fun setBitrateMbps(value: Int) {
        if (starting || stopping || _state.value.recording || _state.value.busy) return
        val mode = _state.value.mode ?: return
        val lens = _state.value.lens ?: return
        val clamped = value.coerceIn(mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last)
        prefs.edit().putInt(bitrateKey(lens.id, mode.id), clamped).apply()
        _state.value = _state.value.copy(bitrateMbps = clamped)
    }

    fun toggleRecording(displayRotationDegrees: Int) {
        if (starting || stopping || _state.value.busy) return
        this.displayRotationDegrees = displayRotationDegrees
        refreshRotation()
        if (_state.value.recording) stopRecording() else beginStartRecording(deviceRotationDegrees)
    }

    fun reportError(message: String) {
        _state.value = _state.value.copy(error = message)
    }

    fun dismissError() {
        errorAfterPreviewReady = null
        _state.value = _state.value.copy(error = null)
    }

    fun retryPreview() {
        errorAfterPreviewReady = null
        _state.value = _state.value.copy(error = null)
        if (cameraGranted) {
            restartPreview()
            if (previewSurface == null) {
                _state.value = _state.value.copy(error = "Preview surface is not ready")
            }
        }
    }

    private fun selectLensInternal(lens: VendorVideoLens?, persist: Boolean) {
        if (lens == null) return
        val modeId = prefs.getString(modeKey(lens.id), null)
        val mode = lens.modes.firstOrNull { it.id == modeId }
            ?: lens.modes.firstOrNull { it.id == lens.defaultModeId }
            ?: lens.sortedModes.firstOrNull()
        val current = _state.value
        val updated = current.copy(
            profileAvailable = true,
            profileId = profile?.id.orEmpty(),
            verified = profile?.verified ?: false,
            lenses = profile?.sortedLenses.orEmpty(),
            lens = lens,
            modes = lens.sortedModes,
            mirror = lens.mirror
        )
        _state.value = updated
        if (mode != null) applyMode(lens, mode)
        if (persist) prefs.edit().putString(KEY_LENS, lens.id).apply()
    }

    private fun applyMode(lens: VendorVideoLens, mode: VendorVideoMode) {
        val stored = prefs.getInt(bitrateKey(lens.id, mode.id), mode.encoder.bitrateMbps)
        val bitrate = stored.coerceIn(mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last)
        _state.value = _state.value.copy(
            lens = lens, mode = mode, modes = lens.sortedModes, bitrateMbps = bitrate,
            bitrateRange = mode.encoder.bitrateRangeMbps
        )
    }

    private fun restartPreview() {
        if (hostStopped) return
        closeSession()
        startPreviewIfReady()
    }

    /** Restores the idle preview after a failed vendor session while keeping the error visible. */
    private fun restorePreviewWithError(message: String) {
        pendingStart = null
        starting = false
        stopping = false
        stopRecordingInProgress = false
        errorAfterPreviewReady = message
        _state.value = _state.value.copy(
            busy = false, recording = false, status = "", elapsedMs = 0L, error = message
        )
        restartPreview()
    }

    private fun startPreviewIfReady() {
        val profile = profile ?: return
        val surface = previewSurface ?: return
        val lens = _state.value.lens ?: return
        val mode = _state.value.mode ?: return
        if (!cameraGranted || hostStopped || session != null) return
        if (starting || stopping || _state.value.recording) return
        Log.i(TAG, "OPEN_PREVIEW display=$displayRotationDegrees rotation=${_state.value.previewRotationDegrees} lens=${lens.id} mode=${mode.id}")
        _state.value = _state.value.copy(busy = true, status = "Opening camera", error = errorAfterPreviewReady)
        val created = VendorVideoSession(
            context = context,
            profile = profile,
            gate = gate,
            onState = { status -> _state.value = _state.value.copy(status = status) },
            onReady = { onSessionReady() },
            onError = { message -> onSessionError(message) },
            onTelemetry = { telemetry -> _state.value = _state.value.copy(telemetry = telemetry) }
        )
        session = created
        created.openPreview(surface, lens, mode)
        refreshRotation()
    }

    private fun closeSession() {
        session?.close()
        session = null
        _state.value = _state.value.copy(telemetry = VendorVideoTelemetry())
    }

    private fun refreshRotation() {
        val session = session ?: return
        val rotation = session.sensorRotationFor(displayRotationDegrees)
        val previous = _state.value.previewRotationDegrees
        if (rotation != previous) {
            Log.i(TAG, "PREVIEW_ROTATION $previous -> $rotation session=true display=$displayRotationDegrees")
        }
        _state.value = _state.value.copy(previewRotationDegrees = rotation)
    }

    private fun onSessionReady() {
        Log.i(TAG, "SESSION_READY starting=$starting rotation=${_state.value.previewRotationDegrees} display=$displayRotationDegrees")
        refreshRotation()
        if (starting) {
            starting = false
            stopping = false
            pendingStart = null
            startedAtMs = SystemClock.elapsedRealtime()
            _state.value = _state.value.copy(
                recording = true, busy = false, status = "", error = null, elapsedMs = 0L
            )
            startTimer()
        } else if (!stopRecordingInProgress && !stopping) {
            val restoredError = errorAfterPreviewReady
            errorAfterPreviewReady = null
            _state.value = _state.value.copy(busy = false, status = "", error = restoredError)
        }
    }

    private var stopRecordingInProgress = false

    private fun onSessionError(message: String) {
        if (starting) {
            val pending = pendingStart
            val rec = recorder
            recorder = null
            starting = false
            viewModelScope.launch {
                if (rec != null) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { finishRecorder(rec, publish = false) } }
                }
                if (hostStopped) return@launch
                if (pending != null && pending.index + 1 < pending.chain.size) {
                    attemptStart(pending, pending.index + 1)
                } else {
                    restorePreviewWithError(message)
                }
            }
            return
        }
        if (_state.value.recording || recorder != null) {
            stopRecordingAfterError(message)
            return
        }
        if (stopping || stopRecordingInProgress) return
        errorAfterPreviewReady = null
        _state.value = _state.value.copy(busy = false, status = "", error = message)
    }

    private fun beginStartRecording(rotationDegrees: Int) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(error = "Microphone permission required")
            return
        }
        val lens = _state.value.lens ?: return
        val mode = _state.value.mode ?: return
        val session = session
        if (session == null || previewSurface == null) {
            _state.value = _state.value.copy(error = "Camera is not ready")
            return
        }
        val chain = lens.fallbackChain(mode.id).ifEmpty { listOf(mode) }
        pendingStart = PendingStart(chain, 0, rotationDegrees)
        attemptStart(pendingStart!!, 0)
    }

    private fun attemptStart(pending: PendingStart, index: Int) {
        if (hostStopped) {
            pendingStart = null
            return
        }
        if (index >= pending.chain.size) {
            restorePreviewWithError(pending.lastError ?: "Could not start recording")
            return
        }
        val lens = _state.value.lens ?: return
        val mode = pending.chain[index]
        prefs.edit().putString(modeKey(lens.id), mode.id).apply()
        applyMode(lens, mode)
        starting = true
        stopRecordingInProgress = false
        _state.value = _state.value.copy(
            busy = true, status = "Starting ${mode.label}", error = null, recording = false, elapsedMs = 0L
        )
        pendingStart = PendingStart(pending.chain, index, pending.rotationDegrees, pending.lastError)
        val generation = synchronized(startLock) { ++startGeneration }
        val rotationDegrees = pending.rotationDegrees
        viewModelScope.launch {
            val outcome = withContext(NonCancellable + Dispatchers.IO) {
                val attempt = runCatching { startRecorder(lens, mode, rotationDegrees) }
                val candidate = attempt.getOrNull()
                if (candidate == null) {
                    StartOutcome.Failed(attempt.exceptionOrNull() ?: IllegalStateException("Could not start recording"))
                } else {
                    val accepted = synchronized(startLock) {
                        if (hostStopped || generation != startGeneration) false
                        else {
                            inFlightStart = candidate
                            true
                        }
                    }
                    if (accepted) {
                        StartOutcome.Started(candidate)
                    } else {
                        runCatching { finishRecorder(candidate, publish = false) }
                        StartOutcome.Discarded
                    }
                }
            }
            if (outcome is StartOutcome.Discarded) return@launch
            if (outcome is StartOutcome.Failed) {
                starting = false
                if (hostStopped || generation != startGeneration) return@launch
                if (index + 1 < pending.chain.size) {
                    pending.lastError = outcome.error.message ?: "Could not start recording"
                    attemptStart(pending, index + 1)
                } else {
                    restorePreviewWithError(outcome.error.message ?: "Could not start recording")
                }
                return@launch
            }
            val rec = (outcome as StartOutcome.Started).recorder
            val accepted = synchronized(startLock) {
                if (hostStopped || generation != startGeneration || inFlightStart !== rec) false
                else {
                    inFlightStart = null
                    true
                }
            }
            if (!accepted) {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { finishRecorder(rec, publish = false) } }
                return@launch
            }
            recorder = rec
            val activeSession = session
            if (activeSession == null) {
                recorder = null
                starting = false
                withContext(NonCancellable + Dispatchers.IO) { runCatching { finishRecorder(rec, publish = false) } }
                restorePreviewWithError("Camera is not ready")
                return@launch
            }
            activeSession.startVendorRecording(rec.surface, lens, mode)
        }
    }

    private fun startRecorder(lens: VendorVideoLens, mode: VendorVideoMode, rotationDegrees: Int): NativeExternalRecorder {
        if (mode.encoder.mime != "video/hevc" || mode.encoder.profile != "main" || mode.encoder.bitDepth != 8) {
            throw IllegalArgumentException("Unsupported encoder ${mode.encoder.mime} ${mode.encoder.profile}")
        }
        val rotation = session?.sensorRotationFor(rotationDegrees)
            ?: throw IllegalStateException("Camera orientation is not ready")
        val captureTime = CaptureTime.snapshot()
        val displayName = CaptureFileNames.baseName(captureTime) + ".mp4"
        val uri = outputStore.create(saveLocationId, displayName, captureTime.wallClockUnixMillis, "video/mp4")
        val recoveryRoot = File(context.noBackupFilesDir, "video_jobs")
        check(recoveryRoot.isDirectory || recoveryRoot.mkdirs()) { "Could not create video recovery directory" }
        val stem = "rawr_native_video_${System.currentTimeMillis()}"
        val index = File(recoveryRoot, "$stem.idx")
        val journal = File(recoveryRoot, "$stem.jsonl")
        var fd = -1
        var handle = 0L
        var surface: Surface? = null
        try {
            fd = requireNotNull(context.contentResolver.openFileDescriptor(uri, "rw")).use { it.detachFd() }
            val bitrate = (_state.value.bitrateMbps.coerceIn(
                mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last
            )) * 1_000_000
            val bitrateMode = if (mode.encoder.cbr) 2 else 1
            val intraFrames = mode.fps
            val audio = audioInput
            handle = engine.nativeStart(
                fd, mode.width, mode.height, mode.fps, bitrate, intraFrames, rotation, bitrateMode,
                mode.encoder.maxBFrames, audio.channels, audioBitrateKbps * 1000, audio.preset,
                audio.deviceId(context), audio.gainDb.toFloat(), audio.lowCutHz, 0, 8,
                VideoTimestampPolicy.REALTIME.nativeId, Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty(),
                "RAWR ${BuildConfig.VERSION_NAME}", "Vendor Video", "Rec.709 / sRGB", "BT.709", false,
                index.path, null, captureTime, true
            )
            check(handle != 0L) { "Native recorder did not start" }
            val encoderSurface = engine.nativeSurface(handle)
            checkNotNull(encoderSurface) { "Encoder surface unavailable at ${mode.width}×${mode.height}" }
            surface = encoderSurface
            val start = JSONObject()
                .put("event", "start").put("uri", uri.toString())
                .put("displayName", displayName).put("saveLocationId", saveLocationId)
                .put("bootNs", SystemClock.elapsedRealtimeNanos())
                .put("fps", mode.fps).put("bitrate", bitrate)
                .put("mode", mode.id).put("width", mode.width).put("height", mode.height)
                .put("intraFrames", intraFrames).put("rotationDegrees", rotation)
                .put("bitrateMode", bitrateMode).put("maxBFrames", mode.encoder.maxBFrames)
                .put("audioChannels", audio.channels).put("audioBitrate", audioBitrateKbps * 1000)
                .put("audioPreset", audio.preset).put("audioRoute", audio.route.name)
                .put("audioGainDb", audio.gainDb).put("audioLowCutHz", audio.lowCutHz)
                .put("audioPcmBits", 0).put("bitDepth", 8)
                .put("renderProfile", "Vendor Video").put("renderProfileId", -1)
                .put("logProfile", JSONObject.NULL)
                .put("gamut", "SRgbRec709").put("transfer", "Rec709")
                .put("timestampPolicy", VideoTimestampPolicy.REALTIME.name)
                .put("metadataGamut", "Rec.709 / sRGB").put("metadataTransfer", "BT.709")
                .put("vendorProfile", profile?.id).put("vendorLens", lens.id).put("vendorMode", mode.id)
            journal.appendText(start.toString() + "\n")
            return NativeExternalRecorder(handle, encoderSurface, uri, index, journal, displayName)
        } catch (error: Throwable) {
            if (handle != 0L) runCatching { engine.nativeStop(handle) }
            surface?.let { runCatching { it.release() } }
            runCatching { outputStore.delete(uri) }
            runCatching { index.delete() }
            runCatching { journal.delete() }
            throw error
        }
    }

    /** Stops native recorder; publishes on success, deletes pending output and index on any failure. */
    private fun finishRecorder(rec: NativeExternalRecorder, publish: Boolean): Result<Unit> {
        synchronized(rec) {
            if (rec.finished) return Result.success(Unit)
            rec.finished = true
        }
        val json = runCatching { JSONObject(engine.nativeStop(rec.handle)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message.orEmpty()) }
        rec.surface.let { runCatching { it.release() } }
        val ok = json.optBoolean("ok", false)
        if (ok && publish) {
            val publishResult = runCatching { outputStore.publish(rec.uri) }
            if (publishResult.isSuccess) {
                runCatching { rec.journal.appendText(JSONObject().put("event", "published").toString() + "\n") }
                runCatching { rec.index.delete() }
                return Result.success(Unit)
            }
            val publishError = publishResult.exceptionOrNull() ?: IllegalStateException("Could not publish recording")
            runCatching { outputStore.delete(rec.uri) }
            runCatching {
                rec.journal.appendText(JSONObject().put("event", "error").put("error", publishError.toString()).toString() + "\n")
            }
            runCatching { rec.index.delete() }
            return Result.failure(publishError)
        }
        runCatching { outputStore.delete(rec.uri) }
        runCatching {
            rec.journal.appendText(
                JSONObject().put("event", "error").put("error", json.optString("error", "Native recording failed"))
                    .put("stats", json.optJSONObject("stats")).toString() + "\n"
            )
        }
        runCatching { rec.index.delete() }
        val reason = json.optJSONObject("stats")?.optString("failure")
            ?.takeIf { it.isNotEmpty() }
            ?: json.optString("error").takeIf { it.isNotEmpty() }
            ?: "Native recording failed"
        return Result.failure(IllegalStateException(reason))
    }

    /** Stops both tracks at the button boundary; blocks on IO while the last pre-boundary camera frames drain. */
    private fun finishExternalRecording(
        activeSession: VendorVideoSession?,
        rec: NativeExternalRecorder?,
        publish: Boolean,
        waitForBoundary: Boolean,
    ): Result<Unit> {
        val startedAt = SystemClock.elapsedRealtime()
        var boundaryReached = !waitForBoundary || rec == null
        if (rec != null) {
            runCatching { engine.nativeStopAudio(rec.handle) }
            if (waitForBoundary) {
                val deadline = SystemClock.elapsedRealtime() + STOP_DRAIN_MAX_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (runCatching { engine.nativeStopBoundaryReached(rec.handle) }.getOrDefault(false)) {
                        boundaryReached = true
                        break
                    }
                    Thread.sleep(20L)
                }
            }
        }
        val drainedAt = SystemClock.elapsedRealtime()
        // Camera requests stayed live after the tap so in-flight frames kept arriving; the stop boundary was
        // reached in the encoder, so stopping repeating now can no longer cut frames captured before the tap.
        runCatching { activeSession?.stopVendorRepeating() }
        val result = if (rec != null) finishRecorder(rec, publish = publish) else Result.success(Unit)
        val finishedAt = SystemClock.elapsedRealtime()
        runCatching { activeSession?.stopVendorSession() }
        val sessionAt = SystemClock.elapsedRealtime()
        runCatching { activeSession?.close() }
        Log.i(
            "RawrVendorVideo",
            "VENDOR_VIDEO_STOP drainMs=${drainedAt - startedAt} boundaryReached=$boundaryReached " +
                "finishMs=${finishedAt - drainedAt} sessionMs=${sessionAt - finishedAt} " +
                "closeMs=${SystemClock.elapsedRealtime() - sessionAt}"
        )
        return result
    }

    private fun stopRecording() {
        if (stopRecordingInProgress) return
        stopRecordingInProgress = true
        timerJob?.cancel()
        timerJob = null
        stopping = true
        val rec = recorder
        recorder = null
        val activeSession = session
        _state.value = _state.value.copy(recording = false, busy = true, status = "Stopping")
        viewModelScope.launch {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                finishExternalRecording(activeSession, rec, publish = true, waitForBoundary = true)
            }
            stopping = false
            stopRecordingInProgress = false
            if (hostStopped) return@launch
            val restartPreview = activeSession != null && session === activeSession
            if (restartPreview) session = null
            val error = result.exceptionOrNull()?.let { "Recording failed: ${it.message ?: "could not finalize file"}" }
            if (error == null) {
                errorAfterPreviewReady = null
                _state.value = _state.value.copy(
                    busy = false, status = "", error = null, elapsedMs = 0L
                )
            } else {
                errorAfterPreviewReady = error
                _state.value = _state.value.copy(busy = false, status = "", elapsedMs = 0L, error = error)
            }
            if (restartPreview) restartPreview()
        }
    }

    private fun stopRecordingAfterError(message: String) {
        if (stopRecordingInProgress) return
        stopRecordingInProgress = true
        timerJob?.cancel()
        timerJob = null
        stopping = true
        val rec = recorder
        recorder = null
        val activeSession = session
        _state.value = _state.value.copy(recording = false, busy = true, status = "Stopping")
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                finishExternalRecording(activeSession, rec, publish = false, waitForBoundary = false)
            }
            stopping = false
            stopRecordingInProgress = false
            if (hostStopped) return@launch
            val restartPreview = activeSession != null && session === activeSession
            if (restartPreview) session = null
            val error = "Recording failed: $message"
            errorAfterPreviewReady = error
            _state.value = _state.value.copy(
                busy = false, status = "", elapsedMs = 0L, error = error
            )
            if (restartPreview) restartPreview()
        }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (isActive) {
                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                _state.value = _state.value.copy(elapsedMs = elapsed)
                delay(200L)
            }
        }
    }

    override fun onCleared() {
        runCatching { onHostStop() }
        super.onCleared()
    }

    private companion object {
        const val TAG = "RawrVendorVideo"
        // Upper bound for waiting until the encoder has drained every camera frame captured before the stop tap.
        const val STOP_DRAIN_MAX_MS = 2000L
        const val KEY_LENS = "vendor.lens"
        fun modeKey(lensId: String) = "vendor.lens.$lensId.mode"
        fun bitrateKey(lensId: String, modeId: String) = "vendor.lens.$lensId.$modeId.bitrateMbps"
    }
}
