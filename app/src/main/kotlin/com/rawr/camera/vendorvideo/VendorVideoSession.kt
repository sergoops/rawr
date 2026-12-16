package com.rawr.camera.vendorvideo

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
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

/**
 * Camera2 driver for the vendor video mode. The idle preview session is public Camera2 (TEMPLATE_PREVIEW, no gate);
 * recording switches the same camera device to a vendor session: gate, vendor session/request keys, preview +
 * encoder (+ optional snapshot) outputs and TEMPLATE_RECORD. Gate is released as soon as the vendor session is
 * configured, or on any failure/close.
 */
class VendorVideoSession(
    private val context: Context,
    private val profile: VendorVideoProfile,
    private val gate: VendorCameraGate,
    private val onState: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit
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
    private var generation = 0
    private var closed = false
    private var gateHeld = false
    private var recording = false
    private var config: CameraCharacteristics? = null
    private var openRetries = 0
    private val failedKeys = mutableSetOf<String>()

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

    private fun startIdlePreview() {
        val camera = camera ?: return
        val surface = previewSurface ?: return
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
                            session.setRepeatingRequest(request.build(), null, mainHandler)
                            onReady()
                        } catch (error: Throwable) {
                            onError("Preview session failed: ${error.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (!closed && token == generation) onError("Preview session configuration failed")
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (error: Throwable) {
            onError("Preview session failed: ${error.message}")
        }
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
                            session.setRepeatingRequest(request, null, mainHandler)
                            recording = true
                            releaseGate()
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
        val chars = config ?: return
        if (family.videoStabilization != "default") {
            val value = if (family.videoStabilization == "on") CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            val supported = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (supported != null && supported.contains(value)) builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, value)
            else logKeyFailure("android.control.videoStabilizationMode", "request", "unsupported")
        }
        if (family.opticalStabilization != "default") {
            val value = if (family.opticalStabilization == "on") CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            val supported = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            if (supported != null && supported.contains(value)) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, value)
            else logKeyFailure("android.lens.opticalStabilizationMode", "request", "unsupported")
        }
    }

    private fun applyAeFpsRange(builder: CaptureRequest.Builder, mode: VendorVideoMode, family: VendorVideoFamily) {
        val chars = config ?: return
        val available = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return
        val exact = android.util.Range(mode.fps * 1000, mode.fps * 1000)
        val chosen = if (available.contains(exact)) exact else {
            if (family.aeFpsRange == "exact") {
                throw IllegalStateException("Exact ${mode.fps} fps range is unavailable")
            }
            val floor = minOf(mode.fps, 30) * 1000
            available.filter { it.lower <= floor && it.upper >= floor }.maxByOrNull { it.lower }
                ?: available.filter { it.upper <= mode.fps * 1000 }.maxByOrNull { it.upper }
                ?: available.first()
        }
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosen)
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

    /** Closes the vendor recording session (stopping camera frames into the encoder) and returns to idle preview. */
    fun stopVendorSession(resumePreview: Boolean = true) {
        generation++
        recording = false
        vendorSession?.let { session ->
            runCatching { session.stopRepeating() }
            runCatching { session.close() }
        }
        vendorSession = null
        snapshotReader?.let { runCatching { it.close() } }
        snapshotReader = null
        releaseGate()
        encoderSurface = null
        if (resumePreview && !closed && camera != null) startIdlePreview()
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
    }
}
