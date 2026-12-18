package com.voyagersquare.videos8

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Range
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.voyagersquare.videos8.camera.Super8CameraController
import com.voyagersquare.videos8.databinding.ActivityMainBinding
import com.voyagersquare.videos8.gl.Super8Renderer
import com.voyagersquare.videos8.model.AudioMode
import com.voyagersquare.videos8.model.FilmStock
import com.voyagersquare.videos8.model.FrameRateMode
import com.voyagersquare.videos8.model.GateFrameMode
import com.voyagersquare.videos8.model.Super8Params
import com.voyagersquare.videos8.recorder.Super8VideoRecorder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var renderer: Super8Renderer
    private lateinit var cameraController: Super8CameraController
    private lateinit var videoRecorder: Super8VideoRecorder

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null

    private var params = Super8Params()
    private var isRecording = false
    private var isTransitioningRecord = false
    private var lastSavedVideoUri: Uri? = null
    private var zoomRange: Range<Float> = Range(1.0f, 4.0f)
    private var currentZoom = 1.0f

    // Real Super 8 cartridge tracking: standard 50-foot Super 8 cartridge = 3,600 frames (72 frames/ft)
    private val recordedFrames = AtomicLong(0L)
    private var cartridgeRemainingFrames = 3600L
    private var tallyBlinkOn = true

    private val recordingUiTicker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val frames = recordedFrames.get()
            val fps = params.fpsMode.fps.coerceAtLeast(1)
            val totalSeconds = frames / fps
            val mins = totalSeconds / 60
            val secs = totalSeconds % 60
            binding.tvTimecode.text = String.format(Locale.US, "%02d:%02d", mins, secs)

            val remainingFt = ((cartridgeRemainingFrames - frames).coerceAtLeast(0L)) / 72.0
            binding.tvCartridgeFt.text = String.format(Locale.US, "%.1f FT", remainingFt)

            tallyBlinkOn = !tallyBlinkOn
            binding.viewTallyDot.visibility = if (tallyBlinkOn) View.VISIBLE else View.INVISIBLE
            mainHandler.postDelayed(this, 350L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camGranted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        if (camGranted) {
            binding.permissionOverlay.visibility = View.GONE
            openCameraIfReady()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    private val audioPermissionForRecordLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted && params.audioMode != AudioMode.SILENT) {
            Toast.makeText(this, R.string.perm_audio_needed, Toast.LENGTH_LONG).show()
            params = params.copy(audioMode = AudioMode.SILENT)
            syncUiToParams()
        }
        startRecordingInternal()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        videoRecorder = Super8VideoRecorder(applicationContext)
        cameraController = Super8CameraController(
            context = applicationContext,
            onCameraOpened = { info ->
                mainHandler.post {
                    zoomRange = info.zoomRange
                    currentZoom = 1.0f.coerceIn(zoomRange.lower, zoomRange.upper)
                    updateZoomSeekFromRatio(currentZoom)
                    updateViewfinderBadge()
                    renderer.updateCameraGeometry(
                        bufferWidth = info.bufferSize.width,
                        bufferHeight = info.bufferSize.height,
                        sensorOrientation = info.sensorOrientation,
                        displayRotationDegrees = getDisplayRotationDegrees(),
                        isFrontCamera = info.isFrontCamera
                    )
                }
            },
            onError = { msg ->
                mainHandler.post {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        )

        renderer = Super8Renderer(
            onCameraSurfaceReady = { st ->
                cameraSurfaceTexture = st
                mainHandler.post { openCameraIfReady() }
            },
            onEncoderFrameRendered = {
                recordedFrames.incrementAndGet()
            }
        )
        renderer.updateParams(params)
        renderer.initialize()

        setupViewfinder()
        setupControls()
        syncUiToParams()

        if (!hasCameraPermission()) {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            openCameraIfReady()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) {
            stopRecordingInternal()
        }
        cameraController.closeCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        cameraController.release()
        renderer.release()
        previewSurface?.release()
        previewSurface = null
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = bars.top + dpToPx(8))
            binding.bottomDeck.updatePadding(bottom = bars.bottom + dpToPx(6))
            insets
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinder() {
        binding.viewfinderTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                previewSurface?.release()
                val surface = Surface(st)
                previewSurface = surface
                renderer.setPreviewSurface(surface, width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                renderer.updatePreviewSize(width, height)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                renderer.setPreviewSurface(null, 1, 1)
                previewSurface?.release()
                previewSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }

        // Tap-to-focus & meter directly on the 4:3 Super 8 viewfinder
        binding.viewfinderTexture.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val nx = (event.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val ny = (event.y / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                cameraController.triggerFocusAt(nx, ny)
                showFocusReticle(event.x, event.y)
            }
            true
        }
    }

    private fun showFocusReticle(x: Float, y: Float) {
        val reticle = binding.focusReticle
        val half = dpToPx(27)
        reticle.translationX = (x - half).coerceIn(0f, (binding.viewfinderTexture.width - half * 2).toFloat().coerceAtLeast(0f))
        reticle.translationY = (y - half).coerceIn(0f, (binding.viewfinderTexture.height - half * 2).toFloat().coerceAtLeast(0f))
        reticle.alpha = 1f
        reticle.scaleX = 1.25f
        reticle.scaleY = 1.25f
        reticle.visibility = View.VISIBLE
        reticle.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180)
            .withEndAction {
                reticle.animate()
                    .alpha(0f)
                    .setStartDelay(700)
                    .setDuration(250)
                    .withEndAction { reticle.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun setupControls() {
        binding.btnGrantPermission.setOnClickListener {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }

        // FPS switch: 18 FPS (classic Super 8) <-> 24 FPS (cinematic Super 8)
        binding.btnFps.setOnClickListener {
            if (isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val next = if (params.fpsMode == FrameRateMode.FPS_18) FrameRateMode.FPS_24 else FrameRateMode.FPS_18
            params = params.copy(fpsMode = next)
            applyParams()
        }

        // 4:3 Gate Frame switch: Super 8 Overscan (rounded corners + sprocket) <-> Clean 4:3
        binding.btnGateMode.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val next = if (params.gateMode == GateFrameMode.SUPER8_OVERSCAN) {
                GateFrameMode.CLEAN_4_3
            } else {
                GateFrameMode.SUPER8_OVERSCAN
            }
            params = params.copy(gateMode = next)
            applyParams()
        }

        // Audio Mode switch: TRAKA (Vintage Magnetic Stripe) -> MIC -> NIJEMO
        binding.btnAudioMode.setOnClickListener {
            if (isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val next = when (params.audioMode) {
                AudioMode.VINTAGE_STRIPE -> AudioMode.MICROPHONE
                AudioMode.MICROPHONE -> AudioMode.SILENT
                AudioMode.SILENT -> AudioMode.VINTAGE_STRIPE
            }
            params = params.copy(audioMode = next)
            applyParams()
        }

        // 4 Calibrated Film Stocks
        binding.btnStockK76.setOnClickListener { selectFilmStock(FilmStock.KODACHROME_76, it) }
        binding.btnStockV50d.setOnClickListener { selectFilmStock(FilmStock.VISION3_50D, it) }
        binding.btnStockV200Ny.setOnClickListener { selectFilmStock(FilmStock.VISION3_NY, it) }
        binding.btnStockV500t.setOnClickListener { selectFilmStock(FilmStock.VISION3_500T, it) }

        // Power Zoom W — T Rocker
        binding.seekZoom.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val frac = progress / 100f
            val ratio = zoomRange.lower + frac * (zoomRange.upper - zoomRange.lower)
            currentZoom = ratio
            cameraController.setZoomRatio(ratio)
            updateViewfinderBadge()
        })

        binding.btnZoomWide.setOnClickListener {
            currentZoom = zoomRange.lower
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        binding.btnZoomTele.setOnClickListener {
            currentZoom = (currentZoom + 0.5f).coerceAtMost(zoomRange.upper)
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        binding.btnZoom1x.setOnClickListener {
            currentZoom = 1.0f.coerceIn(zoomRange.lower, zoomRange.upper)
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        // Collapsible Optics & Film Tuning Drawer
        binding.btnToggleTune.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val show = binding.panelOpticsTune.visibility != View.VISIBLE
            binding.panelOpticsTune.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleTune.setBackgroundResource(
                if (show) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive
            )
        }

        binding.btnResetPreset.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            params = Super8Params.forStock(
                stock = params.stock,
                fpsMode = params.fpsMode,
                gateMode = params.gateMode,
                audioMode = params.audioMode,
                exposureEv = 0.0f
            )
            cameraController.setExposureEv(0.0f)
            applyParams()
        }

        binding.seekGrain.setOnSeekBarChangeListener(simpleSeekListener { p ->
            params = params.copy(grainAmount = p / 100f)
            binding.tvGrainVal.text = "$p%"
            renderer.updateParams(params)
        })

        binding.seekSoftness.setOnSeekBarChangeListener(simpleSeekListener { p ->
            params = params.copy(lensSoftness = p / 100f)
            binding.tvSoftnessVal.text = "$p%"
            renderer.updateParams(params)
        })

        binding.seekHalation.setOnSeekBarChangeListener(simpleSeekListener { p ->
            params = params.copy(halationAmount = p / 100f)
            binding.tvHalationVal.text = "$p%"
            renderer.updateParams(params)
        })

        binding.seekWeave.setOnSeekBarChangeListener(simpleSeekListener { p ->
            params = params.copy(gateWeaveAmount = p / 100f)
            binding.tvWeaveVal.text = "$p%"
            renderer.updateParams(params)
        })

        binding.seekEv.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val ev = (p - 20) / 10.0f // -2.0 .. +2.0
            params = params.copy(exposureEv = ev)
            binding.tvEvVal.text = String.format(Locale.US, "%+.1f", ev)
            cameraController.setExposureEv(ev)
            renderer.updateParams(params)
            updateViewfinderBadge()
        })

        // Flip Front / Rear camera
        binding.btnFlipCamera.setOnClickListener {
            if (isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            cameraController.toggleFrontBack()
        }

        // Open Last Recorded Super 8 Reel in System Player / Gallery
        binding.btnGallery.setOnClickListener {
            val uri = lastSavedVideoUri
            if (uri == null) {
                Toast.makeText(this, R.string.no_reel_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.saved_toast, Toast.LENGTH_SHORT).show()
            }
        }

        // Red Super 8 Shutter / Record Trigger
        binding.btnRecord.setOnClickListener {
            if (isTransitioningRecord) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (isRecording) {
                stopRecordingInternal()
            } else {
                requestAudioIfNeededAndRecord()
            }
        }
    }

    private fun selectFilmStock(stock: FilmStock, view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        params = Super8Params.forStock(
            stock = stock,
            fpsMode = params.fpsMode,
            gateMode = params.gateMode,
            audioMode = params.audioMode,
            exposureEv = params.exposureEv
        )
        applyParams()
    }

    private fun applyParams() {
        renderer.updateParams(params)
        syncUiToParams()
    }

    private fun syncUiToParams() {
        binding.btnFps.text = params.fpsMode.label
        binding.btnGateMode.text = params.gateMode.label
        binding.btnAudioMode.text = params.audioMode.label
        binding.tvStockSubtitle.text = params.stock.subtitle

        styleStockTab(binding.btnStockK76, params.stock == FilmStock.KODACHROME_76)
        styleStockTab(binding.btnStockV50d, params.stock == FilmStock.VISION3_50D)
        styleStockTab(binding.btnStockV200Ny, params.stock == FilmStock.VISION3_NY)
        styleStockTab(binding.btnStockV500t, params.stock == FilmStock.VISION3_500T)

        val grainPct = (params.grainAmount * 100).toInt().coerceIn(0, 100)
        val softPct = (params.lensSoftness * 100).toInt().coerceIn(0, 100)
        val haloPct = (params.halationAmount * 100).toInt().coerceIn(0, 100)
        val weavePct = (params.gateWeaveAmount * 100).toInt().coerceIn(0, 100)
        val evProg = ((params.exposureEv * 10f) + 20f).toInt().coerceIn(0, 40)

        binding.seekGrain.progress = grainPct
        binding.tvGrainVal.text = "$grainPct%"
        binding.seekSoftness.progress = softPct
        binding.tvSoftnessVal.text = "$softPct%"
        binding.seekHalation.progress = haloPct
        binding.tvHalationVal.text = "$haloPct%"
        binding.seekWeave.progress = weavePct
        binding.tvWeaveVal.text = "$weavePct%"
        binding.seekEv.progress = evProg
        binding.tvEvVal.text = String.format(Locale.US, "%+.1f", params.exposureEv)

        updateViewfinderBadge()
    }

    private fun styleStockTab(view: TextView, active: Boolean) {
        view.setBackgroundResource(if (active) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.s8_amber else R.color.s8_text_secondary
            )
        )
    }

    private fun updateZoomSeekFromRatio(ratio: Float) {
        val span = (zoomRange.upper - zoomRange.lower).coerceAtLeast(0.01f)
        val prog = (((ratio - zoomRange.lower) / span) * 100f).toInt().coerceIn(0, 100)
        binding.seekZoom.progress = prog
        binding.btnZoom1x.text = String.format(Locale.US, "%.1fx", ratio)
    }

    private fun updateViewfinderBadge() {
        val evText = if (kotlin.math.abs(params.exposureEv) >= 0.05f) {
            String.format(Locale.US, " • %+.1f EV", params.exposureEv)
        } else {
            ""
        }
        binding.tvViewfinderBadge.text = String.format(
            Locale.US,
            "1440×1080 • 4:3 • %.1fx%s",
            currentZoom,
            evText
        )
    }

    private fun requestAudioIfNeededAndRecord() {
        if (params.audioMode != AudioMode.SILENT && !hasAudioPermission()) {
            audioPermissionForRecordLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startRecordingInternal()
    }

    private fun startRecordingInternal() {
        if (isRecording || isTransitioningRecord) return
        isTransitioningRecord = true
        try {
            val encoderSurface = videoRecorder.start(params)
            recordedFrames.set(0L)
            renderer.startRecordingToSurface(encoderSurface) {
                mainHandler.post {
                    isRecording = true
                    isTransitioningRecord = false
                    updateRecordButtonUi(true)
                    mainHandler.removeCallbacks(recordingUiTicker)
                    mainHandler.post(recordingUiTicker)
                }
            }
        } catch (e: Exception) {
            isTransitioningRecord = false
            Toast.makeText(this, "${getString(R.string.rec_error_toast)}: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecordingInternal() {
        if (!isRecording || isTransitioningRecord) return
        isTransitioningRecord = true
        isRecording = false
        mainHandler.removeCallbacks(recordingUiTicker)
        updateRecordButtonUi(false)

        val framesUsed = recordedFrames.get()
        cartridgeRemainingFrames = (cartridgeRemainingFrames - framesUsed).let {
            if (it <= 72L) 3600L else it // Auto-reload fresh 50ft cartridge when empty
        }
        binding.tvCartridgeFt.text = String.format(Locale.US, "%.1f FT", cartridgeRemainingFrames / 72.0)

        renderer.stopRecordingSurface {
            Thread {
                val savedUri = videoRecorder.stop()
                mainHandler.post {
                    isTransitioningRecord = false
                    if (savedUri != null) {
                        lastSavedVideoUri = savedUri
                        Toast.makeText(this, R.string.saved_toast, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, R.string.rec_error_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }
    }

    private fun updateRecordButtonUi(recording: Boolean) {
        val core = binding.viewRecordCore
        val sizePx = dpToPx(if (recording) 30 else 56)
        val lp = core.layoutParams
        lp.width = sizePx
        lp.height = sizePx
        core.layoutParams = lp
        core.setBackgroundResource(if (recording) R.drawable.bg_rec_dot_active else R.drawable.bg_rec_dot_idle)

        if (!recording) {
            binding.viewTallyDot.visibility = View.INVISIBLE
            binding.tvTimecode.text = "00:00"
        }

        // Disable mode switches that cannot change mid-encoding
        val alpha = if (recording) 0.45f else 1.0f
        binding.btnFps.alpha = alpha
        binding.btnAudioMode.alpha = alpha
        binding.btnFlipCamera.alpha = alpha
    }

    private fun openCameraIfReady() {
        val st = cameraSurfaceTexture ?: return
        if (!hasCameraPermission()) return
        cameraController.openCamera(st)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun getDisplayRotationDegrees(): Int {
        val rot = display?.rotation ?: windowManager.defaultDisplay.rotation
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun simpleSeekListener(onChange: (Int) -> Unit): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }
    }
}
