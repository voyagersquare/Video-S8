package com.voyagersquare.videos8.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Camera2 controller tuned for authentic Super 8 capture on modern smartphones
 * (including Xiaomi 17T Pro / Android 17):
 * - Prefers native 4:3 sensor stream (>= 1440x1080)
 * - Disables harsh computational edge sharpening (EDGE_MODE_OFF) and heavy denoise
 * - Smooth optical/hybrid zoom via CONTROL_ZOOM_RATIO (supports ultrawide 0.6x -> 1x -> tele)
 * - Hardware EV compensation & tap-to-focus metering
 */
class Super8CameraController(
    context: Context,
    private val onCameraOpened: (CameraStreamInfo) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "Super8CameraController"
    }

    data class CameraStreamInfo(
        val cameraId: String,
        val bufferSize: Size,
        val sensorOrientation: Int,
        val isFrontCamera: Boolean,
        val zoomRange: Range<Float>,
        val focalBounds: Super8FocalRange.Bounds
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("Super8-Camera2").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var targetSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null

    private var currentCharacteristics: CameraCharacteristics? = null
    private var isFrontFacing = false
    private var currentZoomRatio = 1.52f
    private var currentEvFloat = 0.0f
    private var isAeAfLocked = false
    private var currentZoomRange: Range<Float> = Range(1.52f, 5.0f)

    @SuppressLint("MissingPermission")
    fun openCamera(st: SurfaceTexture, frontFacing: Boolean = isFrontFacing) {
        surfaceTexture = st
        isFrontFacing = frontFacing
        cameraHandler.post {
            closeCameraInternal()
            try {
                val cameraId = selectCameraId(frontFacing)
                if (cameraId == null) {
                    onError("Kamera nije dostupna na uređaju.")
                    return@post
                }
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                currentCharacteristics = chars
                val streamSize = chooseBest43Size(chars)
                val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val focalBounds = resolveSuper8FocalBounds(chars, frontFacing)
                currentZoomRange = Range(focalBounds.minZoomRatio, focalBounds.maxZoomRatio)
                currentZoomRatio = focalBounds.defaultZoomRatio

                st.setDefaultBufferSize(streamSize.width, streamSize.height)
                targetSurface = Surface(st)

                val info = CameraStreamInfo(
                    cameraId = cameraId,
                    bufferSize = streamSize,
                    sensorOrientation = sensorOrientation,
                    isFrontCamera = frontFacing,
                    zoomRange = currentZoomRange,
                    focalBounds = focalBounds
                )

                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        onCameraOpened(info)
                        startPreviewSession(camera, targetSurface!!, chars)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        onError("Camera2 greška ($error)")
                    }
                }, cameraHandler)
            } catch (e: Exception) {
                Log.e(TAG, "openCamera failed", e)
                onError("Greška kod otvaranja kamere: ${e.message}")
            }
        }
    }

    fun toggleFrontBack() {
        val st = surfaceTexture ?: return
        openCamera(st, !isFrontFacing)
    }

    fun setZoomRatio(ratio: Float) {
        cameraHandler.post {
            val clamped = ratio.coerceIn(currentZoomRange.lower, currentZoomRange.upper)
            currentZoomRatio = clamped
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            applyZoom(builder, chars, clamped)
            updateRepeatingRequest()
        }
    }

    fun setExposureEv(ev: Float) {
        cameraHandler.post {
            currentEvFloat = ev
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            applyExposureCompensation(builder, chars, ev)
            updateRepeatingRequest()
        }
    }

    /**
     * Locks or unlocks Auto-Exposure, Auto-White-Balance, and Auto-Focus so pans
     * maintain steady film exposure & color without digital pumping or focus hunting.
     */
    fun setAeAfLocked(locked: Boolean) {
        cameraHandler.post {
            isAeAfLocked = locked
            val builder = previewBuilder ?: return@post
            applyAeAfLock(builder, locked)
            updateRepeatingRequest()
        }
    }

    /**
     * Triggers tap-to-focus & AE metering at normalized viewfinder coordinates [0..1, 0..1].
     */
    fun triggerFocusAt(normX: Float, normY: Float) {
        cameraHandler.post {
            val session = captureSession ?: return@post
            val builder = previewBuilder ?: return@post
            val chars = currentCharacteristics ?: return@post
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAf == 0 && maxAe == 0) return@post

            val cx = (normX.coerceIn(0.05f, 0.95f) * activeArray.width()).toInt()
            val cy = (normY.coerceIn(0.05f, 0.95f) * activeArray.height()).toInt()
            val halfW = (activeArray.width() * 0.08f).toInt().coerceAtLeast(60)
            val halfH = (activeArray.height() * 0.08f).toInt().coerceAtLeast(60)
            val rect = Rect(
                (cx - halfW).coerceIn(0, activeArray.width() - 1),
                (cy - halfH).coerceIn(0, activeArray.height() - 1),
                (cx + halfW).coerceIn(1, activeArray.width()),
                (cy + halfH).coerceIn(1, activeArray.height())
            )
            val region = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

            try {
                if (maxAf > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, region)
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                if (maxAe > 0) {
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, region)
                }
                session.capture(builder.build(), null, cameraHandler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                applyAeAfLock(builder, isAeAfLocked)
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Tap-to-focus ignored: ${e.message}")
            }
        }
    }

    private fun applyAeAfLock(builder: CaptureRequest.Builder, locked: Boolean) {
        builder.set(CaptureRequest.CONTROL_AE_LOCK, locked)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, locked)
        if (locked) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }
    }

    fun closeCamera() {
        cameraHandler.post { closeCameraInternal() }
    }

    fun release() {
        cameraHandler.post {
            closeCameraInternal()
            cameraThread.quitSafely()
            sessionExecutor.shutdown()
        }
    }

    private fun closeCameraInternal() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        previewBuilder = null
        try {
            targetSurface?.release()
        } catch (_: Exception) {
        }
        targetSurface = null
    }

    private fun startPreviewSession(
        camera: CameraDevice,
        surface: Surface,
        chars: CameraCharacteristics
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)

                // Prefer smooth 30 fps sensor readout so our Super 8 gate clock can sample cleanly at 18 or 24 fps
                chooseFpsRange(chars)?.let {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                }

                // Disable aggressive smartphone digital edge sharpening to preserve natural vintage lens softness!
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                if (edgeModes != null && edgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                }

                // Avoid plastic computational denoising so sensor micro-texture blends organically with film grain
                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                if (nrModes != null) {
                    when {
                        nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                        nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    }
                }

                // Enable optical image stabilization (OIS) when available for steady handheld film shooting
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                if (oisModes != null && oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }

                applyZoom(this, chars, currentZoomRatio)
                applyExposureCompensation(this, chars, currentEvFloat)
                applyAeAfLock(this, isAeAfLocked)
            }
            previewBuilder = builder

            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                sessionExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        updateRepeatingRequest()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Neuspješna konfiguracija Camera2 sesije.")
                    }
                }
            )
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "startPreviewSession failed", e)
            onError("Greška pri pokretanju kamere: ${e.message}")
        }
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest failed: ${e.message}")
        }
    }

    private fun selectCameraId(front: Boolean): String? {
        val desiredFacing = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return cameraManager.cameraIdList.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing
        } ?: cameraManager.cameraIdList.firstOrNull()
    }

    private fun chooseBest43Size(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1440, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1440, 1080)

        // Prefer native 4:3 resolutions close to 1920x1440 or 1440x1080 (high quality, low latency)
        val targetAspect = 4.0 / 3.0
        val fourByThree = sizes.filter {
            val ar = it.width.toDouble() / it.height.toDouble()
            abs(ar - targetAspect) < 0.04 && it.width in 1280..2560
        }
        if (fourByThree.isNotEmpty()) {
            return fourByThree.minByOrNull { abs(it.width - 1920) } ?: fourByThree.first()
        }
        // Fallback: closest resolution >= 1440x1080
        val largeEnough = sizes.filter { it.width >= 1440 && it.height >= 1080 && it.width <= 2560 }
        if (largeEnough.isNotEmpty()) {
            return largeEnough.minByOrNull { abs(it.width - 1920) } ?: largeEnough.first()
        }
        return sizes.maxByOrNull { it.width * it.height } ?: Size(1440, 1080)
    }

    private fun chooseFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.firstOrNull { it.upper == 30 && it.lower >= 24 }
            ?: ranges.firstOrNull { it.upper == 30 }
            ?: ranges.maxByOrNull { it.upper }
    }

    private fun resolveSuper8FocalBounds(
        chars: CameraCharacteristics,
        isFrontCamera: Boolean
    ): Super8FocalRange.Bounds {
        val hwMin: Float
        val hwMax: Float
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                hwMin = range.lower
                hwMax = range.upper
            } else {
                hwMin = 1.0f
                hwMax = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 6.0f
            }
        } else {
            hwMin = 1.0f
            hwMax = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 6.0f
        }

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val baseEqMm = Super8FocalRange.estimateBase35mmEquivalent(
            focalLengthsMm = focalLengths,
            sensorWidthMm = physSize?.width,
            sensorHeightMm = physSize?.height
        )
        return Super8FocalRange.computeBounds(
            baseEqMm = baseEqMm,
            hwMinZoom = hwMin,
            hwMaxZoom = hwMax,
            isFrontCamera = isFrontCamera
        )
    }

    private fun applyZoom(builder: CaptureRequest.Builder, chars: CameraCharacteristics, ratio: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val clamped = ratio.coerceAtLeast(1.0f)
            val cropW = (active.width() / clamped).toInt()
            val cropH = (active.height() / clamped).toInt()
            val left = (active.width() - cropW) / 2
            val top = (active.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        }
    }

    private fun applyExposureCompensation(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        ev: Float
    ) {
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: return
        val stepFloat = step.toFloat()
        if (stepFloat <= 0f) return
        val index = (ev / stepFloat).toInt().coerceIn(range.lower, range.upper)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, index)
    }
}
