package com.rawr.camera.vendorvideo

import android.content.Context
import android.graphics.ImageFormat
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
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import com.rawr.camera.integration.VendorCameraGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Variant A vendor session: one vendor Camera2 session for the whole selected mode (idle preview and
 * recording share preview + persistent encoder + snapshot outputs, gate key40 and vendor request keys).
 * Recording only switches the repeating request targets; stopping returns to a preview-only request so
 * the camera stays open and the next recording reuses the session.
 */
class VendorVideoSession(
    private val context: Context,
    private val profile: VendorVideoProfile,
    private val gate: VendorCameraGate,
    private val previewSurface: Surface,
    private val encoderSurface: Surface,
    private val lens: VendorVideoLens,
    private val mode: VendorVideoMode,
    private val onState: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
    private val onTelemetry: (VendorVideoTelemetry) -> Unit = {}
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    // Capture results run here, never on the UI thread; telemetry is forwarded at most 10 times per second.
    private val telemetryThread = HandlerThread("VendorTelemetry").apply { start() }
    private val telemetryHandler = Handler(telemetryThread.looper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val closed = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)
    private val closeLock = Any()

    @Volatile private var camera: CameraDevice? = null
    @Volatile private var vendorSession: CameraCaptureSession? = null
    @Volatile private var snapshotReader: ImageReader? = null
    @Volatile private var gateHeld = false
    @Volatile private var sessionToken = 0
    @Volatile private var config: CameraCharacteristics? = null
    @Volatile private var sessionClosedLatch: CountDownLatch? = null
    @Volatile private var cameraClosedLatch: CountDownLatch? = null
    private var openRetries = 0

    private val failedKeys = mutableSetOf<String>()
    private val previewOnlyToken = AtomicReference<Any?>(null)
    private val previewOnlyLatch = AtomicReference<CountDownLatch?>(null)
    private var lastTelemetry: VendorVideoTelemetry? = null
    private var lastTelemetryAtMs = 0L

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val token = runCatching { request.tag }.getOrNull()
            if (token != null && token === previewOnlyToken.get()) {
                previewOnlyLatch.get()?.countDown()
            }
            if (closed.get()) return
            val telemetry = telemetryFrom(result)
            if (telemetry == lastTelemetry) return
            val now = SystemClock.elapsedRealtime()
            if (lastTelemetry != null && now - lastTelemetryAtMs < TELEMETRY_INTERVAL_MS) return
            lastTelemetry = telemetry
            lastTelemetryAtMs = now
            onTelemetry(telemetry)
        }
    }

    private val cameraStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (closed.get()) {
                runCatching { camera.close() }
                return
            }
            openRetries = 0
            this@VendorVideoSession.camera = camera
            startVendorSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            runCatching { camera.close() }
            if (this@VendorVideoSession.camera === camera) this@VendorVideoSession.camera = null
            reportError("Camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            runCatching { camera.close() }
            if (this@VendorVideoSession.camera === camera) this@VendorVideoSession.camera = null
            if (closed.get()) return
            when (error) {
                CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
                CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> {
                    if (openRetries < MAX_OPEN_RETRIES) {
                        openRetries++
                        releaseGate()
                        onState("waiting for camera")
                        scope.launch {
                            delay(OPEN_RETRY_DELAY_MS)
                            if (!closed.get()) acquireGateAndOpen()
                        }
                    } else {
                        reportError("Camera ${lens.cameraId} is busy")
                    }
                }
                else -> reportError("Camera ${lens.cameraId} open failed (error $error)")
            }
        }

        override fun onClosed(camera: CameraDevice) {
            cameraClosedLatch?.countDown()
        }
    }

    fun open() {
        if (closed.get()) return
        scope.launch { acquireGateAndOpen() }
    }

    private fun acquireGateAndOpen() {
        if (closed.get()) return
        if (!gateHeld) {
            val acquired = runCatching { gate.acquire(profile.gateName) }.getOrDefault(false)
            if (!acquired) {
                reportError("Vendor gate ${profile.gateName} refused")
                return
            }
            gateHeld = true
        }
        openCameraAttempt()
    }

    private fun openCameraAttempt() {
        if (closed.get()) return
        val id = lens.cameraId
        if (id.toIntOrNull()?.let { it in 0..63 } != true) {
            reportError("Camera $id is not configured")
            return
        }
        onState("opening")
        try {
            if (config == null) {
                config = manager?.getCameraCharacteristics(id)
                if (config == null) {
                    reportError("Camera $id is unavailable")
                    return
                }
            }
            cameraClosedLatch = CountDownLatch(1)
            manager.openCamera(id, mainExecutor, cameraStateCallback)
        } catch (error: CameraAccessException) {
            reportError("Camera $id open failed: ${error.reason}")
        } catch (error: SecurityException) {
            reportError("Camera permission required")
        } catch (error: Throwable) {
            reportError("Camera $id open failed: ${error.message}")
        }
    }

    private fun startVendorSession() {
        val camera = camera ?: return
        if (closed.get()) return
        onState("configuring")
        try {
            val outputs = mutableListOf<OutputConfiguration>()
            outputs += outputConfiguration(previewSurface)
            outputs += outputConfiguration(encoderSurface)
            val snapshotBuffers = mode.snapshotBuffers
            if (snapshotBuffers != null) {
                // The stock vivo session allocates the snapshot reader even when it is not fed (idle/record preview).
                val format = if (mode.snapshotKind == "jpeg") ImageFormat.JPEG else ImageFormat.YUV_420_888
                val reader = ImageReader.newInstance(mode.width, mode.height, format,
                    snapshotBuffers.coerceAtLeast(2))
                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    image.close()
                }, mainHandler)
                snapshotReader = reader
                outputs += outputConfiguration(reader.surface)
            }
            val token = ++sessionToken
            val latch = CountDownLatch(1)
            sessionClosedLatch = latch
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed.get() || token != sessionToken) {
                        runCatching { session.close() }
                        return
                    }
                    vendorSession = session
                    try {
                        val request = buildRequest(CameraDevice.TEMPLATE_PREVIEW, includeEncoder = false, tag = null)
                        session.setRepeatingRequest(request, captureCallback, telemetryHandler)
                        onState("preview")
                        onReady()
                    } catch (error: Throwable) {
                        reportError("Preview request failed: ${error.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    latch.countDown()
                    reportError("Vendor session configuration failed")
                }

                override fun onClosed(session: CameraCaptureSession) {
                    if (vendorSession === session) vendorSession = null
                    latch.countDown()
                }
            }
            // vivo carries the vendor operation mode in SessionConfiguration's sessionType argument:
            // 0 = NORMAL (30 fps), 61448 = CUSTOM QComEis (stock 60 fps modes).
            val configuration = SessionConfiguration(
                mode.operationMode, outputs, mainExecutor, sessionCallback
            )
            val sessionKeys = mode.sessionKeys
            if (sessionKeys.isNotEmpty()) {
                val params = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                sessionKeys.forEach { applyKey(params, it, "session") }
                configuration.setSessionParameters(params.build())
            }
            camera.createCaptureSession(configuration)
        } catch (error: Throwable) {
            reportError("Vendor session failed: ${error.message}")
        }
    }

    private fun outputConfiguration(surface: Surface): OutputConfiguration {
        val config = OutputConfiguration(surface)
        if (lens.physicalId.isNotEmpty()) {
            runCatching { config.setPhysicalCameraId(lens.physicalId) }
        }
        return config
    }

    private fun buildRequest(template: Int, includeEncoder: Boolean, tag: Any?): CaptureRequest {
        val camera = camera ?: throw IllegalStateException("Camera is not open")
        val builder = camera.createCaptureRequest(template)
        builder.addTarget(previewSurface)
        if (includeEncoder) builder.addTarget(encoderSurface)
        applyPublicSettings(builder)
        applyAeFpsRange(builder)
        applyCropRegion(builder)
        mode.requestKeys.forEach { applyKey(builder, it, if (includeEncoder) "request" else "preview") }
        if (tag != null) {
            runCatching { builder.setTag(tag) }.onFailure {
                Log.w(TAG, "VENDOR_VIDEO_REQUEST_TAG_FAILED error=${it.message}")
            }
        }
        if (includeEncoder) {
            Log.i(TAG, "VENDOR_VIDEO_REQUEST mode=${mode.id} lens=${lens.id} " +
                "failedKeys=${failedKeys.joinToString(",")}")
        }
        return builder.build()
    }

    /** Switches the existing session's repeating request to preview + encoder targets. */
    fun startRecording(): Boolean {
        if (closed.get()) return false
        val session = vendorSession
        if (session == null) {
            reportError("Camera session is not ready")
            return false
        }
        return try {
            val request = buildRequest(CameraDevice.TEMPLATE_RECORD, includeEncoder = true, tag = null)
            session.setRepeatingRequest(request, captureCallback, telemetryHandler)
            recording.set(true)
            onState("recording")
            true
        } catch (error: Throwable) {
            reportError("Recording request failed: ${error.message}")
            false
        }
    }

    /**
     * Replaces the recording repeating request with a preview-only request tagged with a fresh token and waits
     * until a frame from that request completes (bounded). Called from an IO thread after the encoder stop
     * boundary is reached so the camera stops writing the encoder surface before nativeStop deletes the codec.
     */
    fun requestPreviewOnlyAndWait(timeoutMs: Long = PREVIEW_ONLY_TIMEOUT_MS): Boolean {
        val session = vendorSession ?: return false
        if (closed.get()) return false
        val token = Any()
        val latch = CountDownLatch(1)
        previewOnlyToken.set(token)
        previewOnlyLatch.set(latch)
        mainHandler.post {
            if (closed.get() || vendorSession !== session) {
                latch.countDown()
                return@post
            }
            try {
                val request = buildRequest(CameraDevice.TEMPLATE_PREVIEW, includeEncoder = false, tag = token)
                // Flush queued recording requests before removing the encoder target; without this the vendor
                // HAL can stall the first preview-only request in CUSTOM operation modes (4k60/1080p60).
                runCatching { session.abortCaptures() }
                session.setRepeatingRequest(request, captureCallback, telemetryHandler)
            } catch (error: Throwable) {
                Log.w(TAG, "VENDOR_VIDEO_PREVIEW_ONLY_FAILED error=${error.message}")
                latch.countDown()
            }
        }
        val startedAt = SystemClock.elapsedRealtime()
        val confirmed = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        previewOnlyLatch.compareAndSet(latch, null)
        previewOnlyToken.compareAndSet(token, null)
        recording.set(false)
        if (confirmed) onState("preview")
        Log.i(TAG, "VENDOR_VIDEO_PREVIEW_ONLY confirmed=$confirmed waitMs=${SystemClock.elapsedRealtime() - startedAt}")
        return confirmed
    }

    private fun applyPublicSettings(builder: CaptureRequest.Builder) {
        if (mode.videoStabilization != "default") {
            val value = if (mode.videoStabilization == "on") CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            try {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, value)
            } catch (error: Throwable) {
                logKeyFailure("android.control.videoStabilizationMode", "request", error.message ?: "unsupported")
            }
        }
        if (mode.opticalStabilization != "default") {
            val value = if (mode.opticalStabilization == "on") CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            try {
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, value)
            } catch (error: Throwable) {
                logKeyFailure("android.lens.opticalStabilizationMode", "request", error.message ?: "unsupported")
            }
        }
    }

    private fun applyAeFpsRange(builder: CaptureRequest.Builder) {
        val exact = android.util.Range(mode.fps, mode.fps)
        val applied = runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, exact) }
        if (applied.isSuccess) return
        if (mode.aeFpsRange == "exact") {
            throw IllegalStateException("Exact ${mode.fps} fps range is unavailable", applied.exceptionOrNull())
        }
        val fallback = android.util.Range(minOf(mode.fps, 30), mode.fps)
        runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fallback) }
            .getOrElse { throw IllegalStateException("${mode.fps} fps range is unavailable", it) }
    }

    private fun applyCropRegion(builder: CaptureRequest.Builder) {
        val crop = mode.cropRegion ?: return
        runCatching {
            builder.set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(crop[0], crop[1], crop[2], crop[3]))
        }.onFailure {
            logKeyFailure("android.scaler.cropRegion", "request", it.message ?: "unsupported")
        }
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

    @Synchronized
    private fun releaseGate() {
        if (!gateHeld) return
        gateHeld = false
        runCatching { gate.release(profile.gateName) }
            .onFailure { Log.w(TAG, "Vendor gate release failed", it) }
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

    private fun reportError(message: String) {
        if (!closed.compareAndSet(false, true)) return
        if (!errorReported.compareAndSet(false, true)) return
        scope.launch {
            closeInternal()
            mainHandler.post { onError(message) }
        }
    }

    /** Closes the camera session/device and releases the gate. Must be called from an IO thread when possible. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeInternal()
    }

    private fun closeInternal() {
        synchronized(closeLock) {
            if (closing.getAndSet(true)) return
            val startedAt = SystemClock.elapsedRealtime()
            sessionToken++
            recording.set(false)
            val session = vendorSession
            vendorSession = null
            val sessionLatch = sessionClosedLatch
            sessionClosedLatch = null
            if (session != null) {
                runCatching { session.stopRepeating() }
                runCatching { session.close() }
                if (sessionLatch != null && Looper.myLooper() != Looper.getMainLooper()) {
                    val locked = runCatching { sessionLatch.await(1500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    if (!locked) Log.w(TAG, "VENDOR_VIDEO_SESSION_CLOSE_TIMEOUT")
                }
            }
            snapshotReader?.let { runCatching { it.close() } }
            snapshotReader = null
            val device = camera
            camera = null
            val deviceLatch = cameraClosedLatch
            cameraClosedLatch = null
            if (device != null) {
                runCatching { device.close() }
                if (deviceLatch != null && Looper.myLooper() != Looper.getMainLooper()) {
                    val locked = runCatching { deviceLatch.await(1500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    if (!locked) Log.w(TAG, "VENDOR_VIDEO_CAMERA_CLOSE_TIMEOUT")
                }
            }
            releaseGate()
            telemetryThread.quitSafely()
            Log.i(TAG, "VENDOR_VIDEO_SESSION_CLOSED totalMs=${SystemClock.elapsedRealtime() - startedAt}")
        }
    }

    fun sensorRotationFor(displayRotationDegrees: Int): Int {
        val characteristics = config ?: lens?.let { current ->
            runCatching { manager?.getCameraCharacteristics(current.cameraId) }.getOrNull()?.also { config = it }
        }
        val sensor = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = characteristics?.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val normalized = ((displayRotationDegrees % 360) + 360) % 360
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensor + normalized) % 360
        } else {
            (sensor - normalized + 360) % 360
        }
    }

    private companion object {
        const val TAG = "RawrVendorVideo"
        const val TELEMETRY_INTERVAL_MS = 100L
        const val MAX_OPEN_RETRIES = 40
        const val OPEN_RETRY_DELAY_MS = 150L
        const val PREVIEW_ONLY_TIMEOUT_MS = 1000L
    }
}
