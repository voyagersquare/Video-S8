package com.voyagersquare.videos8

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import com.voyagersquare.videos8.model.Super8SessionState
import com.voyagersquare.videos8.recorder.Super8GalleryExporter
import com.voyagersquare.videos8.recorder.Super8MotorSoundPlayer
import com.voyagersquare.videos8.recorder.Super8VideoRecorder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var renderer: Super8Renderer
    private lateinit var cameraController: Super8CameraController
    private lateinit var videoRecorder: Super8VideoRecorder
    private lateinit var motorSoundPlayer: Super8MotorSoundPlayer

    private var activeExporter: Super8GalleryExporter? = null
    private var isExporting = false

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null

    private var params: Super8Params
        get() = Super8SessionState.params
        set(value) { Super8SessionState.params = value }

    private var isRecording = false
    private var isRecordingPaused = false
    private var isTransitioningRecord = false
    private var activeRecordingStartMs = 0L
    private var accumulatedActiveMs = 0L
    private var focalBounds = com.voyagersquare.videos8.camera.Super8FocalRange.computeBounds(
        baseEqMm = com.voyagersquare.videos8.camera.Super8FocalRange.DEFAULT_MAIN_LENS_EQ_MM,
        hwMinZoom = 1.0f,
        hwMaxZoom = 6.0f,
        isFrontCamera = false
    )
    private var zoomRange: Range<Float> = Range(focalBounds.minZoomRatio, focalBounds.maxZoomRatio)
    private var currentZoom = focalBounds.defaultZoomRatio

    // Real Super 8 cartridge tracking: standard 50-foot Super 8 cartridge = 3,600 frames (72 frames/ft)
    private val recordedFrames = AtomicLong(0L)
    private var tallyBlinkOn = true

    private val recordingUiTicker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val frames = recordedFrames.get()
            val activeMs = if (isRecordingPaused) {
                accumulatedActiveMs
            } else {
                accumulatedActiveMs + (android.os.SystemClock.elapsedRealtime() - activeRecordingStartMs).coerceAtLeast(0L)
            }
            val totalSeconds = activeMs / 1000L
            val mins = totalSeconds / 60
            val secs = totalSeconds % 60
            val baseTime = String.format(Locale.US, "%02d:%02d", mins, secs)
            binding.tvTimecode.text = if (isRecordingPaused) "$baseTime PAUZA" else baseTime
            binding.tvTimecode.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (isRecordingPaused) R.color.s8_amber else R.color.s8_text_primary
                )
            )

            val remainingFt = ((Super8SessionState.cartridgeRemainingFrames - frames).coerceAtLeast(0L)) / 72.0
            binding.tvCartridgeFt.text = String.format(Locale.US, "%.1f FT", remainingFt)

            if (isRecordingPaused) {
                binding.viewTallyDot.visibility = View.INVISIBLE
            } else {
                tallyBlinkOn = !tallyBlinkOn
                binding.viewTallyDot.visibility = if (tallyBlinkOn) View.VISIBLE else View.INVISIBLE
            }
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

    private val importVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            startGalleryVideoExport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        videoRecorder = Super8VideoRecorder(applicationContext)
        motorSoundPlayer = Super8MotorSoundPlayer()
        cameraController = Super8CameraController(
            context = applicationContext,
            onCameraOpened = { info ->
                mainHandler.post {
                    focalBounds = info.focalBounds
                    zoomRange = info.zoomRange
                    currentZoom = focalBounds.defaultZoomRatio
                    updateZoomSeekFromRatio(currentZoom)
                    updateViewfinderBadge()
                    cameraController.setExposureEv(params.exposureEv)
                    cameraController.setAeAfLocked(Super8SessionState.aeAfLocked)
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
            if (!isExporting) {
                openCameraIfReady()
            }
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onPause() {
        super.onPause()
        motorSoundPlayer.stop()
        if (isRecording) {
            stopRecordingInternal()
        }
        cameraController.closeCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeExporter?.cancel()
        motorSoundPlayer.stop()
        mainHandler.removeCallbacksAndMessages(null)
        cameraController.release()
        renderer.release()
        previewSurface?.release()
        previewSurface = null
    }

    private fun applySystemBarInsets() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            if (isLandscape) {
                binding.rootContainer.updatePadding(
                    left = bars.left,
                    top = bars.top,
                    right = bars.right,
                    bottom = bars.bottom
                )
            } else {
                binding.topBar.updatePadding(top = bars.top + dpToPx(8))
                binding.bottomDeck.updatePadding(bottom = bars.bottom + dpToPx(6))
            }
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

        // FPS switch: 18 FPS <-> 24 FPS
        binding.btnFps.setOnClickListener {
            if (isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val next = if (params.fpsMode == FrameRateMode.FPS_18) FrameRateMode.FPS_24 else FrameRateMode.FPS_18
            params = params.copy(fpsMode = next)
            applyParams()
        }

        // 4:3 Gate Frame switch: Super 8 Overscan <-> Clean 4:3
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

        // Audio Mode switch: TRAKA -> MIC -> NIJEMO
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

        // Manual AE/AF/AWB Lock toggle
        binding.btnAeAfLock.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val locked = !Super8SessionState.aeAfLocked
            Super8SessionState.aeAfLocked = locked
            cameraController.setAeAfLocked(locked)
            syncAeAfLockUi(locked)
        }

        // 4 Calibrated Film Stocks
        binding.btnStockK76.setOnClickListener { selectFilmStock(FilmStock.KODACHROME_76, it) }
        binding.btnStockV50d.setOnClickListener { selectFilmStock(FilmStock.VISION3_50D, it) }
        binding.btnStockV200Ny.setOnClickListener { selectFilmStock(FilmStock.VISION3_NY, it) }
        binding.btnStockV500t.setOnClickListener { selectFilmStock(FilmStock.VISION3_500T, it) }

        // Power Zoom W — T Rocker (35mm .. 115mm full-frame equivalent on rear camera, no ultrawide)
        binding.seekZoom.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val frac = progress / 100f
            val ratio = zoomRange.lower + frac * (zoomRange.upper - zoomRange.lower)
            currentZoom = ratio
            cameraController.setZoomRatio(ratio)
            val mm = kotlin.math.round(
                com.voyagersquare.videos8.camera.Super8FocalRange.zoomRatioToFocalMm(ratio, focalBounds.baseEqMm)
            ).toInt()
            binding.btnZoom1x.text = "${mm}mm"
            updateViewfinderBadge()
        })

        binding.btnZoomWide.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            currentZoom = zoomRange.lower
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        binding.btnZoomTele.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val curMm = com.voyagersquare.videos8.camera.Super8FocalRange.zoomRatioToFocalMm(currentZoom, focalBounds.baseEqMm)
            val nextMm = (curMm + 15f).coerceAtMost(focalBounds.maxFocalMm)
            currentZoom = com.voyagersquare.videos8.camera.Super8FocalRange.focalMmToZoomRatio(nextMm, focalBounds.baseEqMm)
                .coerceIn(zoomRange.lower, zoomRange.upper)
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        // Cycles classic Super 8 / cine focal stops: 35mm -> 50mm -> 85mm -> 115mm -> 35mm
        binding.btnZoom1x.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val curMm = com.voyagersquare.videos8.camera.Super8FocalRange.zoomRatioToFocalMm(currentZoom, focalBounds.baseEqMm)
            val nextMm = com.voyagersquare.videos8.camera.Super8FocalRange.nextPresetFocalMm(
                curMm,
                focalBounds.minFocalMm,
                focalBounds.maxFocalMm
            )
            currentZoom = com.voyagersquare.videos8.camera.Super8FocalRange.focalMmToZoomRatio(nextMm, focalBounds.baseEqMm)
                .coerceIn(zoomRange.lower, zoomRange.upper)
            cameraController.setZoomRatio(currentZoom)
            updateZoomSeekFromRatio(currentZoom)
            updateViewfinderBadge()
        }

        // Collapsible Optics & Film Tuning Drawer
        binding.btnToggleTune.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val show = binding.panelOpticsTune.visibility != View.VISIBLE
            Super8SessionState.tuneDrawerExpanded = show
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
                motorSoundEnabled = params.motorSoundEnabled,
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

        binding.seekDust.setOnSeekBarChangeListener(simpleSeekListener { p ->
            params = params.copy(dustScratchesAmount = p / 100f)
            binding.tvDustVal.text = "$p%"
            renderer.updateParams(params)
        })

        binding.seekEv.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val ev = (p - 20) / 10.0f
            params = params.copy(exposureEv = ev)
            binding.tvEvVal.text = String.format(Locale.US, "%+.1f", ev)
            cameraController.setExposureEv(ev)
            renderer.updateParams(params)
            updateViewfinderBadge()
        })

        binding.btnMotorSound.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val enabled = !params.motorSoundEnabled
            params = params.copy(motorSoundEnabled = enabled)
            if (isRecording && !isRecordingPaused) {
                if (enabled) motorSoundPlayer.start(params.fpsMode.fps) else motorSoundPlayer.stop()
            }
            syncUiToParams()
        }

        // Flip Front / Rear camera
        binding.btnFlipCamera.setOnClickListener {
            if (isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            cameraController.toggleFrontBack()
        }

        // Open Last Recorded / Exported Super 8 Reel in System Player
        binding.btnGallery.setOnClickListener {
            val uri = Super8SessionState.lastSavedVideoUri
            if (uri == null) {
                Toast.makeText(this, R.string.no_reel_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openVideoUri(uri)
        }

        // Import & Convert Existing Gallery Video through the Super 8 Engine
        binding.btnImportVideo.setOnClickListener {
            if (isRecording || isExporting) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            importVideoLauncher.launch(arrayOf("video/*"))
        }

        // Pause / Resume Active Super 8 Recording (in-camera splicing on the same reel!)
        binding.btnPauseResume.setOnClickListener {
            if (!isRecording || isTransitioningRecord) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            togglePauseResumeRecording()
        }

        binding.btnCancelExport.setOnClickListener {
            activeExporter?.cancel()
        }

        // Red Super 8 Shutter / Record Trigger
        binding.btnRecord.setOnClickListener {
            if (isTransitioningRecord || isExporting) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (isRecording) {
                stopRecordingInternal()
            } else {
                requestAudioIfNeededAndRecord()
            }
        }
    }

    private fun openVideoUri(uri: Uri) {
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

    private fun startGalleryVideoExport(inputUri: Uri) {
        if (isExporting || isRecording) return
        isExporting = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        cameraController.closeCamera()

        binding.exportOverlay.visibility = View.VISIBLE
        binding.progressExport.progress = 0
        binding.tvExportStatus.text = "0%"

        val exporter = Super8GalleryExporter(applicationContext)
        activeExporter = exporter
        val snapshotParams = params

        Thread({
            var resultUri: Uri? = null
            var errorMsg: String? = null
            try {
                resultUri = exporter.exportVideo(inputUri, snapshotParams) { pct ->
                    mainHandler.post {
                        binding.progressExport.progress = pct
                        binding.tvExportStatus.text = "$pct%"
                    }
                }
            } catch (e: Exception) {
                errorMsg = e.message
            }

            mainHandler.post {
                activeExporter = null
                isExporting = false
                binding.exportOverlay.visibility = View.GONE
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                openCameraIfReady()

                when {
                    resultUri != null -> {
                        Super8SessionState.lastSavedVideoUri = resultUri
                        Toast.makeText(this, R.string.export_done_toast, Toast.LENGTH_LONG).show()
                        openVideoUri(resultUri)
                    }
                    errorMsg != null -> {
                        Toast.makeText(this, "${getString(R.string.export_fail_toast)}: $errorMsg", Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        Toast.makeText(this, R.string.export_cancelled_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }, "Super8-GalleryExport").start()
    }

    private fun selectFilmStock(stock: FilmStock, view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        params = Super8Params.forStock(
            stock = stock,
            fpsMode = params.fpsMode,
            gateMode = params.gateMode,
            audioMode = params.audioMode,
            motorSoundEnabled = params.motorSoundEnabled,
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
        binding.tvCartridgeFt.text = String.format(Locale.US, "%.1f FT", Super8SessionState.cartridgeRemainingFrames / 72.0)

        val drawerShow = Super8SessionState.tuneDrawerExpanded
        binding.panelOpticsTune.visibility = if (drawerShow) View.VISIBLE else View.GONE
        binding.btnToggleTune.setBackgroundResource(
            if (drawerShow) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive
        )

        syncAeAfLockUi(Super8SessionState.aeAfLocked)

        styleStockTab(binding.btnStockK76, params.stock == FilmStock.KODACHROME_76)
        styleStockTab(binding.btnStockV50d, params.stock == FilmStock.VISION3_50D)
        styleStockTab(binding.btnStockV200Ny, params.stock == FilmStock.VISION3_NY)
        styleStockTab(binding.btnStockV500t, params.stock == FilmStock.VISION3_500T)

        val grainPct = (params.grainAmount * 100).toInt().coerceIn(0, 100)
        val softPct = (params.lensSoftness * 100).toInt().coerceIn(0, 100)
        val haloPct = (params.halationAmount * 100).toInt().coerceIn(0, 100)
        val weavePct = (params.gateWeaveAmount * 100).toInt().coerceIn(0, 100)
        val dustPct = (params.dustScratchesAmount * 100).toInt().coerceIn(0, 100)
        val evProg = ((params.exposureEv * 10f) + 20f).toInt().coerceIn(0, 40)

        binding.seekGrain.progress = grainPct
        binding.tvGrainVal.text = "$grainPct%"
        binding.seekSoftness.progress = softPct
        binding.tvSoftnessVal.text = "$softPct%"
        binding.seekHalation.progress = haloPct
        binding.tvHalationVal.text = "$haloPct%"
        binding.seekWeave.progress = weavePct
        binding.tvWeaveVal.text = "$weavePct%"
        binding.seekDust.progress = dustPct
        binding.tvDustVal.text = "$dustPct%"
        binding.seekEv.progress = evProg
        binding.tvEvVal.text = String.format(Locale.US, "%+.1f", params.exposureEv)

        val motorOn = params.motorSoundEnabled
        binding.btnMotorSound.text = getString(if (motorOn) R.string.motor_on else R.string.motor_off)
        binding.btnMotorSound.setBackgroundResource(if (motorOn) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
        binding.btnMotorSound.setTextColor(
            ContextCompat.getColor(this, if (motorOn) R.color.s8_amber else R.color.s8_text_secondary)
        )

        updateViewfinderBadge()
    }

    private fun syncAeAfLockUi(locked: Boolean) {
        binding.btnAeAfLock.text = getString(if (locked) R.string.ae_af_locked else R.string.ae_af_auto)
        binding.btnAeAfLock.setBackgroundResource(if (locked) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive)
        binding.btnAeAfLock.setTextColor(
            ContextCompat.getColor(this, if (locked) R.color.s8_amber else R.color.s8_text_secondary)
        )
        binding.tvLockBadge.visibility = if (locked) View.VISIBLE else View.GONE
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
        val mm = kotlin.math.round(
            com.voyagersquare.videos8.camera.Super8FocalRange.zoomRatioToFocalMm(ratio, focalBounds.baseEqMm)
        ).toInt()
        binding.btnZoom1x.text = "${mm}mm"
    }

    private fun updateViewfinderBadge() {
        val mm = kotlin.math.round(
            com.voyagersquare.videos8.camera.Super8FocalRange.zoomRatioToFocalMm(currentZoom, focalBounds.baseEqMm)
        ).toInt()
        val evText = if (kotlin.math.abs(params.exposureEv) >= 0.05f) {
            String.format(Locale.US, " • %+.1f EV", params.exposureEv)
        } else {
            ""
        }
        binding.tvViewfinderBadge.text = String.format(
            Locale.US,
            "1440×1080 • 4:3 • %dmm%s",
            mm,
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
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        try {
            val encoderSurface = videoRecorder.start(params)
            recordedFrames.set(0L)
            accumulatedActiveMs = 0L
            isRecordingPaused = false
            renderer.startRecordingToSurface(encoderSurface) {
                mainHandler.post {
                    isRecording = true
                    isRecordingPaused = false
                    activeRecordingStartMs = android.os.SystemClock.elapsedRealtime()
                    isTransitioningRecord = false
                    updateRecordButtonUi(true)
                    if (params.motorSoundEnabled) {
                        motorSoundPlayer.start(params.fpsMode.fps)
                    }
                    mainHandler.removeCallbacks(recordingUiTicker)
                    mainHandler.post(recordingUiTicker)
                }
            }
        } catch (e: Exception) {
            isTransitioningRecord = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            Toast.makeText(this, "${getString(R.string.rec_error_toast)}: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun togglePauseResumeRecording() {
        if (!isRecording || isTransitioningRecord) return
        if (!isRecordingPaused) {
            // Pause recording: freeze active timeline, silence motor whirr, keep viewfinder live
            accumulatedActiveMs += (android.os.SystemClock.elapsedRealtime() - activeRecordingStartMs).coerceAtLeast(0L)
            isRecordingPaused = true
            renderer.setRecordingPaused(true)
            videoRecorder.setPaused(true)
            motorSoundPlayer.stop()
        } else {
            // Resume recording cleanly onto the exact same Super 8 reel
            activeRecordingStartMs = android.os.SystemClock.elapsedRealtime()
            isRecordingPaused = false
            videoRecorder.setPaused(false)
            renderer.setRecordingPaused(false)
            if (params.motorSoundEnabled) {
                motorSoundPlayer.start(params.fpsMode.fps)
            }
        }
        updatePauseButtonUi()
        mainHandler.removeCallbacks(recordingUiTicker)
        mainHandler.post(recordingUiTicker)
    }

    private fun updatePauseButtonUi() {
        binding.btnPauseResume.setImageResource(
            if (isRecordingPaused) R.drawable.ic_resume else R.drawable.ic_pause
        )
        binding.btnPauseResume.setBackgroundResource(
            if (isRecordingPaused) R.drawable.bg_pill_active else R.drawable.bg_pill_inactive
        )
    }

    private fun stopRecordingInternal() {
        if (!isRecording || isTransitioningRecord) return
        isTransitioningRecord = true
        isRecording = false
        isRecordingPaused = false
        accumulatedActiveMs = 0L
        motorSoundPlayer.stop()
        mainHandler.removeCallbacks(recordingUiTicker)
        updateRecordButtonUi(false)

        val framesUsed = recordedFrames.get()
        Super8SessionState.cartridgeRemainingFrames = (Super8SessionState.cartridgeRemainingFrames - framesUsed).let {
            if (it <= 72L) 3600L else it
        }
        binding.tvCartridgeFt.text = String.format(Locale.US, "%.1f FT", Super8SessionState.cartridgeRemainingFrames / 72.0)

        renderer.stopRecordingSurface {
            Thread {
                val savedUri = videoRecorder.stop()
                mainHandler.post {
                    isTransitioningRecord = false
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    if (savedUri != null) {
                        Super8SessionState.lastSavedVideoUri = savedUri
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
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val sizePx = dpToPx(
            if (recording) (if (isLand) 24 else 30) else (if (isLand) 46 else 56)
        )
        val lp = core.layoutParams
        lp.width = sizePx
        lp.height = sizePx
        core.layoutParams = lp
        core.setBackgroundResource(if (recording) R.drawable.bg_rec_dot_active else R.drawable.bg_rec_dot_idle)

        binding.btnImportVideo.visibility = if (recording) View.GONE else View.VISIBLE
        binding.btnPauseResume.visibility = if (recording) View.VISIBLE else View.GONE
        if (recording) {
            updatePauseButtonUi()
        } else {
            binding.viewTallyDot.visibility = View.INVISIBLE
            binding.tvTimecode.text = "00:00"
            binding.tvTimecode.setTextColor(ContextCompat.getColor(this, R.color.s8_text_primary))
        }

        val alpha = if (recording) 0.45f else 1.0f
        binding.btnFps.alpha = alpha
        binding.btnAudioMode.alpha = alpha
        binding.btnFlipCamera.alpha = alpha
        binding.btnImportVideo.alpha = alpha
    }

    private fun openCameraIfReady() {
        val st = cameraSurfaceTexture ?: return
        if (!hasCameraPermission() || isExporting) return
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
