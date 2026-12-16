package com.rawr.camera.vendorvideo

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import com.rawr.camera.integration.VendorCameraGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TELEMETRY_INTERVAL_MS = 200L

/**
 * Camera2 driver for the vendor video mode. The idle preview session is public Camera2 (TEMPLATE_PREVIEW, no gate);
 * recording switches the same camera device to a vendor session: gate, vendor session/request keys, preview +
 * encoder (+ optional snapshot) outputs and TEMPLATE_RECORD. The gate stays held for the whole vendor session and is
 * released on stop, failure or close.
 */
class VendorVideoSession(
    private val context: Context,
    private val profile: VendorVideoProfile,
    private val gate: VendorCameraGate,
    private val onState: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
    private val onTelemetry: (VendorVideoTelemetry) -> Unit = {}
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var camera: CameraDevice? = null
    private var idleSession: CameraCaptureSession? = null
    private var vendorSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var snapshotReader: ImageReader? = null
    private var renderView: Surface? = null
    private var lens: VendorVideoLens? = null
    private var mode: VendorVideoMode? = null
    @Volatile private var generation = 0
    @Volatile private var closed = false
    @Volatile private var gateHeld = false
    @Volatile private var recording = false
    private var config: CameraCharacteristics? = null
    private var openRetries = 0
    private var idleRetries = 0
    private val failedKeys = mutableSetOf<String>()
    private var lastTelemetry: VendorVideoTelemetry? = null
    private var lastTelemetryAtMs = 0L
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (closed) return
            val telemetry = telemetryFrom(result)
            if (telemetry == lastTelemetry) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastTelemetry != null && now - lastTelemetryAtMs < TELEMETRY_INTERVAL_MS) return
            lastTelemetry = telemetry
            lastTelemetryAtMs = now
            onTelemetry(telemetry)
        }
    }

    private fun telemetryFrom(result: TotalCaptureResult): VendorVideoTelemetry {
        val shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0L }
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)?.takeIf { it > 0 }
        val frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION)?.takeIf { it > 0L }
        val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.takeIf { it.isFinite() }
        val ev = runCatching {
            val compensation = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
                ?: return@runCatching null
            val step = config?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble()
                ?: return@runCatching null
            if (step == 0.0) null else compensation * step
        }.getOrNull()
        return VendorVideoTelemetry(
            shutterNs = shutterNs,
            iso = iso,
            ev = ev,
            focusDiopters = focus,
            fps = frameDurationNs?.let { 1_000_000_000.0 / it.toDouble() }
        )
    }

    fun previewSize(mode: VendorVideoMode): Pair<Int, Int> = mode.width to mode.height

    /** Opens the camera (retrying while another session/process still holds it) and starts the public preview. */
    fun openPreview(previewTextureSurface: Surface, lens: VendorVideoLens, mode: VendorVideoMode) {
        if (closed) return
        previewSurface = previewTextureSurface
        this.lens = lens
        this.mode = mode
        if (camera == null) {
            openCamera()
        } else {
            startIdlePreview()
        }
    }

    private fun openCamera() {
        val lens = lens ?: return
        val id = lens.cameraId
        if (id.toIntOrNull()?.let { it in 0..63 } != true) {
            onError("Camera $id is not configured")
            return
        }
        onState("opening")
        try {
            config = manager?.getCameraCharacteristics(id)
            if (config == null) {
                onError("Camera $id is unavailable")
                return
            }
            manager.openCamera(id, mainExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        camera.close()
                        return
                    }
                    openRetries = 0
                    this@VendorVideoSession.camera = camera
                    startIdlePreview()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (this@VendorVideoSession.camera === camera) this@VendorVideoSession.camera = null
                    if (!closed) onError("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (this@VendorVideoSession.camera === camera) this@VendorVideoSession.camera = null
                    if (closed) return
                    when (error) {
                        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
                        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> {
                            if (openRetries < 40) {
                                openRetries++
                                onState("waiting for camera")
                                mainHandler.postDelayed({ if (!closed) openCamera() }, 150)
                            } else onError("Camera $id is busy")
                        }
                        else -> onError("Camera $id open failed (error $error)")
                    }
                }
            })
        } catch (error: CameraAccessException) {
            onError("Camera $id open failed: ${error.reason}")
        } catch (error: SecurityException) {
            onError("Camera permission required")
        } catch (error: Throwable) {
            onError("Camera $id open failed: ${error.message}")
        }
    }

    private fun startIdlePreview(isRetry: Boolean = false) {
        val camera = camera ?: return
        val surface = previewSurface ?: return
        lastTelemetry = null
        if (!isRetry) idleRetries = 0
        val token = ++generation
        vendorSession?.let { runCatching { it.close() } }
        vendorSession = null
        recording = false
        idleSession?.let { runCatching { it.close() } }
        idleSession = null
        try {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            request.addTarget(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)),
                mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed || token != generation) {
                            runCatching { session.close() }
                            return
                        }
                        idleSession = session
                        try {
                            session.setRepeatingRequest(request.build(), captureCallback, mainHandler)
                            onReady()
                        } catch (error: Throwable) {
                            onError("Preview session failed: ${error.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (!closed && token == generation) scheduleIdleRetry(token)
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (error: Throwable) {
            if (!closed && token == generation) scheduleIdleRetry(token)
            else Log.w(TAG, "Preview session failed: ${error.message}")
        }
    }

    private fun scheduleIdleRetry(token: Int) {
        if (closed || token != generation) return
        if (idleRetries >= IDLE_RETRY_COUNT) {
            onError("Preview session configuration failed")
            return
        }
        idleRetries++
        mainHandler.postDelayed({
            if (!closed && token == generation) startIdlePreview(isRetry = true)
        }, IDLE_RETRY_DELAY_MS)
    }

    /**
     * Switches the open camera from idle preview to the vendor recording session. [encoderSurface] is the input
     * surface of the already started native encoder.
     */
    fun startVendorRecording(encoderSurface: Surface, lens: VendorVideoLens, mode: VendorVideoMode) {
        val camera = camera ?: run {
            onError("Camera is not open")
            return
        }
        val preview = previewSurface ?: run {
            onError("Preview surface is not ready")
            return
        }
        this.encoderSurface = encoderSurface
        this.lens = lens
        this.mode = mode
        lastTelemetry = null
        val token = ++generation
        idleSession?.let { runCatching { it.stopRepeating(); it.close() } }
        idleSession = null
        val family = lens.families[mode.familyId] ?: run {
            onError("Mode ${mode.id} has no family")
            return
        }
        onState("configuring")
        scope.launch {
            val acquired = withContext(Dispatchers.IO) {
                runCatching { gate.acquire(profile.gateName) }.getOrDefault(false)
            }
            if (!acquired) {
                onError("Vendor gate ${profile.gateName} refused")
                return@launch
            }
            gateHeld = true
            if (closed || token != generation) {
                releaseGate()
                return@launch
            }
            try {
                val outputs = mutableListOf<OutputConfiguration>()
                outputs += outputConfiguration(preview, lens)
                outputs += outputConfiguration(encoderSurface, lens)
                val snapshotBuffers = family.snapshotBuffers
                if (snapshotBuffers != null) {
                    val reader = ImageReader.newInstance(mode.width, mode.height,
                        android.graphics.ImageFormat.YUV_420_888, snapshotBuffers.coerceAtLeast(2))
                    reader.setOnImageAvailableListener({ r ->
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        image.close()
                    }, mainHandler)
                    snapshotReader = reader
                    outputs += outputConfiguration(reader.surface, lens)
                }
                val sessionCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed || token != generation) {
                            releaseGate()
                            runCatching { session.close() }
                            return
                        }
                        vendorSession = session
                        try {
                            val request = buildVendorRequest(camera, session, family, mode, lens)
                            session.setRepeatingRequest(request, captureCallback, mainHandler)
                            recording = true
                            // The vendor gate stays held until stopVendorSession/close (profile gate.hold == closed).
                            onState("recording")
                            onReady()
                        } catch (error: Throwable) {
                            releaseGate()
                            runCatching { session.close() }
                            vendorSession = null
                            onError("Vendor request failed: ${error.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        releaseGate()
                        if (!closed && token == generation) onError("Vendor session configuration failed")
                    }

                    override fun onClosed(session: CameraCaptureSession) {
                        if (vendorSession === session) vendorSession = null
                    }
                }
                val configuration = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, mainExecutor, sessionCallback
                )
                val sessionKeys = family.sessionKeys + mode.sessionKeys
                if (sessionKeys.isNotEmpty()) {
                    val params = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    sessionKeys.forEach { applyKey(params, it, "session") }
                    configuration.setSessionParameters(params.build())
                }
                camera.createCaptureSession(configuration)
            } catch (error: Throwable) {
                releaseGate()
                onError("Vendor session failed: ${error.message}")
            }
        }
    }

    private fun outputConfiguration(surface: Surface, lens: VendorVideoLens): OutputConfiguration {
        val config = OutputConfiguration(surface)
        if (lens.physicalId.isNotEmpty()) {
            runCatching { config.setPhysicalCameraId(lens.physicalId) }
        }
        return config
    }

    private fun buildVendorRequest(
        camera: CameraDevice,
        session: CameraCaptureSession,
        family: VendorVideoFamily,
        mode: VendorVideoMode,
        lens: VendorVideoLens
    ): CaptureRequest {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(previewSurface!!)
        builder.addTarget(encoderSurface!!)
        snapshotReader?.let { builder.addTarget(it.surface) }
        applyPublicSettings(builder, family)
        applyAeFpsRange(builder, mode, family)
        (family.requestKeys + mode.requestKeys).forEach { applyKey(builder, it, "request") }
        Log.i(TAG, "VENDOR_VIDEO_REQUEST mode=${mode.id} family=${family.id} lens=${lens.id} " +
            "failedKeys=${failedKeys.joinToString(",")}")
        return builder.build()
    }

    private fun applyPublicSettings(builder: CaptureRequest.Builder, family: VendorVideoFamily) {
        if (family.videoStabilization != "default") {
            val value = if (family.videoStabilization == "on") CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            try {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, value)
            } catch (error: Throwable) {
                logKeyFailure("android.control.videoStabilizationMode", "request", error.message ?: "unsupported")
            }
        }
        if (family.opticalStabilization != "default") {
            val value = if (family.opticalStabilization == "on") CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            try {
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, value)
            } catch (error: Throwable) {
                logKeyFailure("android.lens.opticalStabilizationMode", "request", error.message ?: "unsupported")
            }
        }
    }

    private fun applyAeFpsRange(builder: CaptureRequest.Builder, mode: VendorVideoMode, family: VendorVideoFamily) {
        // Camera2 target FPS ranges use plain frames per second (e.g. [60, 60]), not millihertz.
        val exact = android.util.Range(mode.fps, mode.fps)
        val applied = runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, exact) }
        if (applied.isSuccess) return
        if (family.aeFpsRange == "exact") {
            throw IllegalStateException("Exact ${mode.fps} fps range is unavailable", applied.exceptionOrNull())
        }
        val fallback = android.util.Range(minOf(mode.fps, 30), mode.fps)
        runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fallback) }
            .getOrElse { throw IllegalStateException("${mode.fps} fps range is unavailable", it) }
    }

    private fun applyKey(builder: CaptureRequest.Builder, key: VendorVideoKey, stage: String): Boolean {
        return try {
            val value: Any = when (key.type) {
                "byte" -> key.values[0].toByte()
                "int32" -> key.values[0].toInt()
                "int64" -> key.values[0].toLong()
                "float" -> key.values[0].toFloat()
                "double" -> key.values[0].toDouble()
                "byteArray" -> ByteArray(key.values.size) { key.values[it].toByte() }
                "int32Array" -> IntArray(key.values.size) { key.values[it].toInt() }
                "int64Array" -> LongArray(key.values.size) { key.values[it].toLong() }
                "floatArray" -> FloatArray(key.values.size) { key.values[it].toFloat() }
                else -> throw IllegalArgumentException("unsupported type ${key.type}")
            }
            @Suppress("UNCHECKED_CAST")
            val typed = CaptureRequest.Key(key.tag, value.javaClass as Class<Any>)
            builder.set(typed, value)
            true
        } catch (error: Throwable) {
            logKeyFailure(key.tag, stage, error.message ?: error.javaClass.simpleName)
            false
        }
    }

    private fun logKeyFailure(tag: String, stage: String, reason: String) {
        failedKeys += tag
        Log.w(TAG, "VENDOR_VIDEO_KEY_FAILED tag=$tag stage=$stage error=$reason")
    }

    private fun releaseGate() {
        if (!gateHeld) return
        gateHeld = false
        runCatching { gate.release(profile.gateName) }
            .onFailure { Log.w(TAG, "Vendor gate release failed", it) }
    }

    /** Stops new camera requests but leaves the open session and encoder buffers alive for in-flight frames. */
    fun stopVendorRepeating() {
        if (!recording && vendorSession == null) return
        recording = false
        val session = vendorSession ?: return
        val startedAt = android.os.SystemClock.elapsedRealtime()
        runCatching { session.stopRepeating() }
        Log.i(TAG, "VENDOR_VIDEO_REPEAT_STOP stopMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
    }

    /** Closes the vendor recording session (stopping camera frames into the encoder) and releases the gate. */
    fun stopVendorSession() {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        generation++
        recording = false
        val session = vendorSession
        vendorSession = null
        runCatching { session?.stopRepeating() }
        val stoppedAt = android.os.SystemClock.elapsedRealtime()
        runCatching { session?.close() }
        val closedAt = android.os.SystemClock.elapsedRealtime()
        snapshotReader?.let { runCatching { it.close() } }
        snapshotReader = null
        releaseGate()
        val gateAt = android.os.SystemClock.elapsedRealtime()
        encoderSurface = null
        Log.i(
            TAG,
            "VENDOR_VIDEO_SESSION_STOP stopMs=${stoppedAt - startedAt} closeMs=${closedAt - stoppedAt} " +
                "gateMs=${gateAt - closedAt} totalMs=${android.os.SystemClock.elapsedRealtime() - startedAt}"
        )
    }

    fun close() {
        if (closed) return
        closed = true
        generation++
        idleSession?.let { runCatching { it.stopRepeating(); it.close() } }
        idleSession = null
        vendorSession?.let { runCatching { it.stopRepeating(); it.close() } }
        vendorSession = null
        snapshotReader?.let { runCatching { it.close() } }
        snapshotReader = null
        releaseGate()
        camera?.let { runCatching { it.close() } }
        camera = null
        // previewSurface belongs to the caller (ViewModel) and is reused across sessions.
        previewSurface = null
        renderView?.let { runCatching { it.release() } }
        renderView = null
        encoderSurface = null
    }

    fun sensorRotationFor(deviceRotationDegrees: Int): Int {
        val chars = config ?: return 0
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT)
            (sensor + deviceRotationDegrees) % 360
        else (sensor - deviceRotationDegrees + 360) % 360
    }

    fun sensorOrientation(): Int = config?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    fun lensFacing(): Int = config?.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK

    companion object {
        const val TAG = "RawrVendorVideo"
        private const val IDLE_RETRY_COUNT = 8
        private const val IDLE_RETRY_DELAY_MS = 250L
    }
}
