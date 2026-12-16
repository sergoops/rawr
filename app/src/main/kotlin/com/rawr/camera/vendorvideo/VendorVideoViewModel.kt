package com.rawr.camera.vendorvideo

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
 * Lifecycle/controller for the vendor video mode: catalog/profile selection, one persistent vendor Camera2
 * session for preview and recording (preview + persistent encoder + snapshot outputs), native HEVC/AAC
 * recorder, MediaStore/recovery and fallback down [VendorVideoMode.fallbackMode].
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

    private val slotLock = Any()
    private var encoderSlotHandle = 0L
    private var encoderSlotSurface: Surface? = null
    private var encoderSlotKey: String? = null
    private val restarting = AtomicBoolean(false)
    private val pendingStarts = AtomicInteger(0)
    private var cleanupJob: Job? = null

    private var recorder: NativeExternalRecorder? = null
    private var starting = false
    private var stopping = false
    @Volatile private var stopRecordingInProgress = false
    private var pendingStart: PendingStart? = null
    private var pendingStartAwaitingSession: PendingStart? = null
    private var timerJob: Job? = null
    private var startedAtMs = 0L

    private data class PendingStart(
        val chain: List<VendorVideoMode>,
        val index: Int,
        val rotationDegrees: Int,
        var lastError: String? = null
    )

    private data class StopOutcome(
        val result: Result<Unit>,
        val keepSession: Boolean
    )

    private class NativeExternalRecorder(
        val handle: Long,
        val uri: android.net.Uri,
        val index: File,
        val journal: File,
        val displayName: String,
    ) {
        @Volatile var finished = false
        val done = CountDownLatch(1)
        @Volatile var result: Result<Unit>? = null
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
        if (_state.value.recording || recorder != null || starting || stopping) {
            previewTexture = null
            onHostStop()
            return
        }
        val old = session
        val surface = previewSurface
        if (old == null && surface == null && previewTexture == null) return
        session = null
        previewSurface = null
        previewTexture = null
        _state.value = _state.value.copy(telemetry = VendorVideoTelemetry(), busy = false, status = "")
        val previousCleanup = cleanupJob
        val job = cleanupScope.launch {
            previousCleanup?.join()
            runCatching { old?.close() }
            releaseEncoderSlot()
            surface?.let { runCatching { it.release() } }
        }
        cleanupJob = job
        job.invokeOnCompletion {
            viewModelScope.launch {
                if (cleanupJob === job) cleanupJob = null
                if (!hostStopped) startPreviewIfReady()
            }
        }
    }

    fun onHostStart() {
        synchronized(startLock) { hostStopped = false }
        Log.i(TAG, "HOST_START texture=${previewTexture != null} surface=${previewSurface != null} rotation=${_state.value.previewRotationDegrees}")
        // After onStop the view creates a fresh TextureView/SurfaceTexture on next start; wait for its surface
        // callback instead of reusing a SurfaceTexture whose default buffer size TextureView reset on reattach.
        startPreviewIfReady()
    }

    /**
     * Called from Activity.onStop: stop any active recording, release the camera, encoder slot and vendor gate,
     * and leave no pending MediaStore item behind. Teardown and MP4 finalization run on an IO scope so onStop does
     * not ANR.
     */
    fun onHostStop() {
        Log.i(TAG, "HOST_STOP session=${session != null} recorder=${recorder != null} rotation=${_state.value.previewRotationDegrees}")
        synchronized(startLock) {
            hostStopped = true
            startGeneration++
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
        pendingStartAwaitingSession = null
        val surface = previewSurface
        previewSurface = null
        previewTexture = null
        _state.value = _state.value.copy(
            recording = false, busy = false, status = "", elapsedMs = 0L,
            telemetry = VendorVideoTelemetry()
        )
        val previousCleanup = cleanupJob
        val job = cleanupScope.launch {
            previousCleanup?.join()
            val waitDeadline = SystemClock.elapsedRealtime() + HOST_STOP_WAIT_MS
            while ((pendingStarts.get() > 0 || stopRecordingInProgress || restarting.get()) &&
                SystemClock.elapsedRealtime() < waitDeadline) {
                Thread.sleep(20L)
            }
            val leftover = synchronized(startLock) {
                val pending = inFlightStart
                inFlightStart = null
                pending
            }
            if (activeRecorder != null) {
                finishExternalRecordingOnStop(activeSession, activeRecorder, publish = true)
            } else {
                runCatching { activeSession?.close() }
            }
            if (leftover != null) runCatching { finishRecorder(leftover, publish = false) }
            runCatching { activeSession?.close() }
            releaseEncoderSlot()
            surface?.let { runCatching { it.release() } }
        }
        cleanupJob = job
        job.invokeOnCompletion {
            viewModelScope.launch {
                if (cleanupJob === job) cleanupJob = null
                if (!hostStopped) startPreviewIfReady()
            }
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
        if (_state.value.mode?.id == id) return
        prefs.edit().putString(modeKey(lens.id), mode.id).apply()
        applyMode(lens, mode)
        restartPreview()
    }

    fun setBitrateMbps(value: Int) {
        if (starting || stopping || _state.value.recording || _state.value.busy) return
        val mode = _state.value.mode ?: return
        val lens = _state.value.lens ?: return
        val clamped = value.coerceIn(mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last)
        if (clamped == _state.value.bitrateMbps) return
        prefs.edit().putInt(bitrateKey(lens.id, mode.id), clamped).apply()
        _state.value = _state.value.copy(bitrateMbps = clamped)
        restartPreview()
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
        if (!restarting.compareAndSet(false, true)) return
        val old = session
        session = null
        pendingStartAwaitingSession = null
        _state.value = _state.value.copy(telemetry = VendorVideoTelemetry())
        cleanupScope.launch {
            try {
                runCatching { old?.close() }
                releaseEncoderSlot()
            } finally {
                viewModelScope.launch {
                    restarting.set(false)
                    if (!hostStopped) startPreviewIfReady()
                }
            }
        }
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

    private fun ensureEncoderSlot(lens: VendorVideoLens, mode: VendorVideoMode): Surface {
        synchronized(slotLock) {
            val bitrate = _state.value.bitrateMbps.coerceIn(
                mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last
            ) * 1_000_000
            val bitrateMode = if (mode.encoder.cbr) 2 else 1
            val key = "${profile?.id.orEmpty()}:${lens.id}:${mode.id}:$bitrate:${mode.encoder.maxBFrames}"
            val existingSurface = encoderSlotSurface
            if (encoderSlotHandle != 0L && encoderSlotKey == key && existingSurface != null) return existingSurface
            releaseEncoderSlotLocked()
            val handle = engine.nativePrepareEncoderSlot(
                mode.width, mode.height, mode.fps, bitrate, mode.fps, bitrateMode, mode.encoder.maxBFrames, 8
            )
            check(handle != 0L) { "Native encoder slot did not start" }
            val surface = engine.nativeEncoderSlotSurface(handle)
            encoderSlotHandle = handle
            encoderSlotSurface = surface
            encoderSlotKey = key
            Log.i(TAG, "ENCODER_SLOT_READY key=$key handle=$handle")
            return surface
        }
    }

    private fun releaseEncoderSlot() {
        synchronized(slotLock) { releaseEncoderSlotLocked() }
    }

    private fun releaseEncoderSlotLocked() {
        encoderSlotSurface?.let { runCatching { it.release() } }
        encoderSlotSurface = null
        val handle = encoderSlotHandle
        encoderSlotHandle = 0L
        encoderSlotKey = null
        if (handle != 0L) {
            runCatching { engine.nativeReleaseEncoderSlot(handle) }.onFailure {
                Log.w(TAG, "ENCODER_SLOT_RELEASE_FAILED error=${it.message}")
            }
        }
    }

    private fun startPreviewIfReady() {
        if (cleanupJob?.isActive == true) return
        val profile = profile ?: return
        val surface = previewSurface ?: return
        val lens = _state.value.lens ?: return
        val mode = _state.value.mode ?: return
        if (!cameraGranted || hostStopped || session != null || restarting.get()) return
        if (stopping || _state.value.recording) return
        if (starting && pendingStartAwaitingSession == null) return
        val encoderSurface = try {
            ensureEncoderSlot(lens, mode)
        } catch (error: Throwable) {
            val message = "Encoder slot failed: ${error.message}"
            Log.e(TAG, "ENCODER_SLOT_FAILED error=${error.message}")
            errorAfterPreviewReady = message
            _state.value = _state.value.copy(busy = false, status = "", error = message)
            return
        }
        Log.i(TAG, "OPEN_PREVIEW display=$displayRotationDegrees rotation=${_state.value.previewRotationDegrees} lens=${lens.id} mode=${mode.id}")
        _state.value = _state.value.copy(busy = true, status = "Opening camera", error = errorAfterPreviewReady)
        val ref = AtomicReference<VendorVideoSession?>()
        val created = VendorVideoSession(
            context = context,
            profile = profile,
            gate = gate,
            previewSurface = surface,
            encoderSurface = encoderSurface,
            lens = lens,
            mode = mode,
            onState = { status -> if (session === ref.get()) _state.value = _state.value.copy(status = status) },
            onReady = { if (session === ref.get()) onSessionReady() },
            onError = { message -> if (session === ref.get()) onSessionError(message) },
            onTelemetry = { telemetry ->
                if (session === ref.get()) _state.value = _state.value.copy(telemetry = telemetry)
            }
        )
        ref.set(created)
        session = created
        created.open()
        refreshRotation()
    }

    private fun refreshRotation() {
        val rotation = session?.sensorRotationFor(displayRotationDegrees)
        if (rotation == null) return
        val previous = _state.value.previewRotationDegrees
        if (rotation != previous) {
            Log.i(TAG, "PREVIEW_ROTATION $previous -> $rotation session=true display=$displayRotationDegrees")
        }
        _state.value = _state.value.copy(previewRotationDegrees = rotation)
    }

    private fun onSessionReady() {
        Log.i(TAG, "SESSION_READY starting=$starting awaiting=${pendingStartAwaitingSession != null} rotation=${_state.value.previewRotationDegrees} display=$displayRotationDegrees")
        refreshRotation()
        val awaiting = pendingStartAwaitingSession
        if (awaiting != null) {
            pendingStartAwaitingSession = null
            startNativeAndRecording(awaiting, awaiting.index)
            return
        }
        if (!stopRecordingInProgress && !stopping) {
            val restoredError = errorAfterPreviewReady
            errorAfterPreviewReady = null
            _state.value = _state.value.copy(busy = false, status = "", error = restoredError)
        }
    }

    private fun onSessionError(message: String) {
        Log.w(TAG, "SESSION_ERROR message=$message starting=$starting stopping=$stopping")
        if (stopping || stopRecordingInProgress) return
        val failedSession = session
        if (starting) {
            val pending = pendingStart
            val rec = recorder
            recorder = null
            session = null
            starting = false
            pendingStartAwaitingSession = null
            _state.value = _state.value.copy(telemetry = VendorVideoTelemetry())
            cleanupScope.launch {
                if (rec != null) runCatching { finishRecorder(rec, publish = false) }
                runCatching { failedSession?.close() }
                releaseEncoderSlot()
                if (hostStopped) return@launch
                viewModelScope.launch {
                    if (rec != null && pending != null && pending.index + 1 < pending.chain.size) {
                        pending.lastError = message
                        prepareModeForStart(pending, pending.index + 1)
                    } else {
                        errorAfterPreviewReady = message
                        _state.value = _state.value.copy(
                            busy = false, status = "", recording = false, elapsedMs = 0L, error = message
                        )
                        restartPreview()
                    }
                }
            }
            return
        }
        if (_state.value.recording || recorder != null) {
            stopRecordingAfterError(message, failedSession)
            return
        }
        session = null
        pendingStart = null
        pendingStartAwaitingSession = null
        errorAfterPreviewReady = null
        _state.value = _state.value.copy(
            busy = false, status = "", error = message, telemetry = VendorVideoTelemetry()
        )
        cleanupScope.launch {
            runCatching { failedSession?.close() }
            releaseEncoderSlot()
        }
    }

    private fun beginStartRecording(rotationDegrees: Int) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(error = "Microphone permission required")
            return
        }
        val lens = _state.value.lens ?: return
        val mode = _state.value.mode ?: return
        if (session == null || previewSurface == null || encoderSlotHandle == 0L) {
            _state.value = _state.value.copy(error = "Camera is not ready")
            return
        }
        val chain = lens.fallbackChain(mode.id).ifEmpty { listOf(mode) }
        val pending = PendingStart(chain, 0, rotationDegrees)
        pendingStart = pending
        attemptStart(pending, 0)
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
        val activeSession = session
        if (_state.value.mode?.id != mode.id || activeSession == null) {
            prefs.edit().putString(modeKey(lens.id), mode.id).apply()
            applyMode(lens, mode)
            prepareModeForStart(pending, index)
            return
        }
        startNativeAndRecording(pending, index)
    }

    private fun prepareModeForStart(pending: PendingStart, index: Int) {
        if (hostStopped) {
            pendingStart = null
            pendingStartAwaitingSession = null
            starting = false
            return
        }
        val lens = _state.value.lens ?: return
        val mode = pending.chain.getOrNull(index) ?: run {
            restorePreviewWithError(pending.lastError ?: "Could not start recording")
            return
        }
        prefs.edit().putString(modeKey(lens.id), mode.id).apply()
        applyMode(lens, mode)
        val next = PendingStart(pending.chain, index, pending.rotationDegrees, pending.lastError)
        pendingStart = next
        pendingStartAwaitingSession = next
        starting = true
        stopping = false
        stopRecordingInProgress = false
        _state.value = _state.value.copy(
            busy = true, status = "Preparing ${mode.label}", error = null, recording = false, elapsedMs = 0L
        )
        restartPreview()
    }

    private fun startNativeAndRecording(pending: PendingStart, index: Int) {
        if (hostStopped) {
            pendingStart = null
            return
        }
        val lens = _state.value.lens ?: return
        val mode = pending.chain.getOrNull(index) ?: run {
            restorePreviewWithError(pending.lastError ?: "Could not start recording")
            return
        }
        val activeSession = session
        if (activeSession == null) {
            if (index + 1 < pending.chain.size) {
                pending.lastError = "Camera is not ready"
                prepareModeForStart(pending, index + 1)
            } else {
                restorePreviewWithError("Camera is not ready")
            }
            return
        }
        val slotHandle = synchronized(slotLock) { encoderSlotHandle }
        if (slotHandle == 0L) {
            restorePreviewWithError("Encoder slot is not ready")
            return
        }
        starting = true
        stopRecordingInProgress = false
        _state.value = _state.value.copy(
            busy = true, status = "Starting ${mode.label}", error = null, recording = false, elapsedMs = 0L
        )
        pendingStart = PendingStart(pending.chain, index, pending.rotationDegrees, pending.lastError)
        val generation = synchronized(startLock) { ++startGeneration }
        val rotationDegrees = pending.rotationDegrees
        pendingStarts.incrementAndGet()
        viewModelScope.launch {
            try {
                val outcome = withContext(NonCancellable + Dispatchers.IO) {
                    val attempt = runCatching { startRecorder(lens, mode, rotationDegrees, slotHandle) }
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
                    val message = outcome.error.message ?: "Could not start recording"
                    if (index + 1 < pending.chain.size) {
                        pending.lastError = message
                        prepareModeForStart(pending, index + 1)
                    } else {
                        restorePreviewWithError(message)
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
                val currentSession = session
                if (currentSession == null) {
                    recorder = null
                    starting = false
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { finishRecorder(rec, publish = false) } }
                    restorePreviewWithError("Camera is not ready")
                    return@launch
                }
                if (currentSession.startRecording()) {
                    starting = false
                    stopping = false
                    pendingStart = null
                    pendingStartAwaitingSession = null
                    startedAtMs = SystemClock.elapsedRealtime()
                    _state.value = _state.value.copy(
                        recording = true, busy = false, status = "", error = null, elapsedMs = 0L
                    )
                    startTimer()
                }
            } finally {
                pendingStarts.decrementAndGet()
            }
        }
    }

    private fun startRecorder(
        lens: VendorVideoLens,
        mode: VendorVideoMode,
        rotationDegrees: Int,
        slotHandle: Long
    ): NativeExternalRecorder {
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
        try {
            fd = requireNotNull(context.contentResolver.openFileDescriptor(uri, "rw")).use { it.detachFd() }
            val bitrate = (_state.value.bitrateMbps.coerceIn(
                mode.encoder.bitrateRangeMbps.first, mode.encoder.bitrateRangeMbps.last
            )) * 1_000_000
            val bitrateMode = if (mode.encoder.cbr) 2 else 1
            val intraFrames = mode.fps
            val audio = audioInput
            handle = engine.nativeStartFromSlot(
                slotHandle, fd, mode.fps, bitrate, intraFrames, rotation, bitrateMode,
                mode.encoder.maxBFrames, audio.channels, audioBitrateKbps * 1000, audio.preset,
                audio.deviceId(context), audio.gainDb.toFloat(), audio.lowCutHz, 0, 8,
                VideoTimestampPolicy.REALTIME.nativeId, Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty(),
                "RAWR ${BuildConfig.VERSION_NAME}", "Vendor Video", "Rec.709 / sRGB", "BT.709", false,
                index.path, null, captureTime
            )
            check(handle != 0L) { "Native recorder did not start" }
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
            return NativeExternalRecorder(handle, uri, index, journal, displayName)
        } catch (error: Throwable) {
            if (handle != 0L) runCatching { engine.nativeStop(handle) }
            runCatching { outputStore.delete(uri) }
            runCatching { index.delete() }
            runCatching { journal.delete() }
            throw error
        }
    }

    /** Stops native recorder; publishes on success, deletes pending output and index on any failure. */
    private fun finishRecorder(rec: NativeExternalRecorder, publish: Boolean): Result<Unit> {
        val owner = synchronized(rec) {
            if (rec.finished) false else {
                rec.finished = true
                true
            }
        }
        if (!owner) {
            runCatching { rec.done.await(8000L, TimeUnit.MILLISECONDS) }
            return rec.result ?: Result.success(Unit)
        }
        val outcome = try {
            finishRecorderInner(rec, publish)
        } catch (error: Throwable) {
            Result.failure(error)
        }
        rec.result = outcome
        rec.done.countDown()
        return outcome
    }

    private fun finishRecorderInner(rec: NativeExternalRecorder, publish: Boolean): Result<Unit> {
        val json = runCatching { JSONObject(engine.nativeStop(rec.handle)) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message.orEmpty()) }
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

    /** Finalizes a recording when leaving the host: wait for the stop boundary, close the camera, stop native. */
    private fun finishExternalRecordingOnStop(
        activeSession: VendorVideoSession?,
        rec: NativeExternalRecorder,
        publish: Boolean
    ): Result<Unit> {
        val startedAt = SystemClock.elapsedRealtime()
        var boundaryReached = false
        runCatching { engine.nativeStopAudio(rec.handle) }
        val deadline = SystemClock.elapsedRealtime() + STOP_DRAIN_MAX_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { engine.nativeStopBoundaryReached(rec.handle) }.getOrDefault(false)) {
                boundaryReached = true
                break
            }
            Thread.sleep(20L)
        }
        val drainedAt = SystemClock.elapsedRealtime()
        runCatching { activeSession?.close() }
        val closedAt = SystemClock.elapsedRealtime()
        val result = finishRecorder(rec, publish = publish)
        Log.i(
            TAG,
            "VENDOR_VIDEO_STOP_ON_HOST drainMs=${drainedAt - startedAt} boundaryReached=$boundaryReached " +
                "closeMs=${closedAt - drainedAt} finishMs=${SystemClock.elapsedRealtime() - closedAt}"
        )
        return result
    }

    /** Normal stop: stop audio at the tap, wait for video drain, switch to preview-only, keep the session alive. */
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
            val outcome = withContext(NonCancellable + Dispatchers.IO) {
                val startedAt = SystemClock.elapsedRealtime()
                var boundaryReached = rec == null
                if (rec != null) {
                    runCatching { engine.nativeStopAudio(rec.handle) }
                    val deadline = SystemClock.elapsedRealtime() + STOP_DRAIN_MAX_MS
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (runCatching { engine.nativeStopBoundaryReached(rec.handle) }.getOrDefault(false)) {
                            boundaryReached = true
                            break
                        }
                        Thread.sleep(20L)
                    }
                }
                val drainedAt = SystemClock.elapsedRealtime()
                val previewOnlyConfirmed = boundaryReached && activeSession != null &&
                    activeSession.requestPreviewOnlyAndWait(PREVIEW_ONLY_WAIT_MS)
                val kept = boundaryReached && previewOnlyConfirmed
                val closedAt = SystemClock.elapsedRealtime()
                if (!kept) runCatching { activeSession?.close() }
                val result = if (rec != null) finishRecorder(rec, publish = true) else Result.success(Unit)
                if (!kept) releaseEncoderSlot()
                Log.i(
                    TAG,
                    "VENDOR_VIDEO_STOP drainMs=${drainedAt - startedAt} boundaryReached=$boundaryReached " +
                        "previewOnly=$previewOnlyConfirmed closeMs=${if (kept) 0L else SystemClock.elapsedRealtime() - drainedAt} " +
                        "finishMs=${SystemClock.elapsedRealtime() - closedAt} sessionKept=$kept"
                )
                StopOutcome(result, kept)
            }
            stopping = false
            stopRecordingInProgress = false
            if (hostStopped) return@launch
            val error = outcome.result.exceptionOrNull()?.let {
                "Recording failed: ${it.message ?: "could not finalize file"}"
            }
            if (outcome.keepSession && session === activeSession) {
                if (error == null) {
                    errorAfterPreviewReady = null
                    _state.value = _state.value.copy(
                        busy = false, status = "", error = null, elapsedMs = 0L
                    )
                } else {
                    errorAfterPreviewReady = error
                    _state.value = _state.value.copy(
                        busy = false, status = "", elapsedMs = 0L, error = error
                    )
                }
            } else {
                if (session === activeSession) session = null
                errorAfterPreviewReady = error
                _state.value = _state.value.copy(
                    busy = false, status = "", elapsedMs = 0L, error = error
                )
                restartPreview()
            }
        }
    }

    private fun stopRecordingAfterError(message: String, failedSession: VendorVideoSession?) {
        if (stopRecordingInProgress) return
        stopRecordingInProgress = true
        timerJob?.cancel()
        timerJob = null
        stopping = true
        val rec = recorder
        recorder = null
        _state.value = _state.value.copy(recording = false, busy = true, status = "Stopping")
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { failedSession?.close() }
                if (rec != null) runCatching { finishRecorder(rec, publish = false) }
                releaseEncoderSlot()
            }
            stopping = false
            stopRecordingInProgress = false
            if (hostStopped) return@launch
            if (session === failedSession) session = null
            val error = "Recording failed: $message"
            errorAfterPreviewReady = error
            _state.value = _state.value.copy(
                busy = false, status = "", elapsedMs = 0L, error = error
            )
            restartPreview()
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
        const val PREVIEW_ONLY_WAIT_MS = 1000L
        const val HOST_STOP_WAIT_MS = 6000L
        const val KEY_LENS = "vendor.lens"
        fun modeKey(lensId: String) = "vendor.lens.$lensId.mode"
        fun bitrateKey(lensId: String, modeId: String) = "vendor.lens.$lensId.$modeId.bitrateMbps"
    }
}
