package com.voyagersquare.videos8.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.voyagersquare.videos8.model.Super8Params
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.pow
import kotlin.math.sin

/**
 * Real-time OpenGL ES 3.0 Super 8 renderer running on its own dedicated GL thread.
 *
 * Pipeline per film frame:
 * 1. Camera2 SurfaceTexture -> Pass 1 (Optics: 4:3 crop, gate weave, radial softness, CA) -> FBO 1440x1080
 * 2. FBO 1440x1080 -> Pass 2A (Bright extract + H blur) -> FBO 720x540
 * 3. FBO 720x540 -> Pass 2B (V blur) -> FBO 720x540
 * 4. FBO 1440x1080 + Halation FBO -> Pass 3 (Emulsion grading, clumped grain, vignette, S8 gate)
 *    rendered identically to:
 *    (a) Live viewfinder Surface (4:3 preview)
 *    (b) MediaCodec hardware video encoder Surface at exact 18 fps or 24 fps cadence!
 */
class Super8Renderer(
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit,
    private val onEncoderFrameRendered: () -> Unit
) {
    companion object {
        private const val TAG = "Super8Renderer"
        const val RENDER_WIDTH = 1440
        const val RENDER_HEIGHT = 1080
        private const val HALO_WIDTH = 720
        private const val HALO_HEIGHT = 540
    }

    private val glThread = HandlerThread("Super8-GL-Thread").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglCore: EglCore? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewWidth = RENDER_WIDTH
    private var previewHeight = RENDER_HEIGHT

    private var cameraTexId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    @Volatile
    private var cropMatrix = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    // Quad geometry
    private lateinit var quadVertexBuffer: FloatBuffer

    // Shader programs
    private var opticsProgram = 0
    private var halationHProgram = 0
    private var halationVProgram = 0
    private var filmGradeProgram = 0

    // Framebuffers & textures
    private var opticsFbo = 0
    private var opticsTex = 0
    private var haloHFbo = 0
    private var haloHTex = 0
    private var haloVFbo = 0
    private var haloVTex = 0

    // Uniform locations cached for zero per-frame lookup overhead
    private var uOptStMatrix = 0
    private var uOptCropMatrix = 0
    private var uOptTexelSize = 0
    private var uOptSoftness = 0
    private var uOptChromatic = 0
    private var uOptWeave = 0

    private var uHaloHTexelSize = 0
    private var uHaloVTexelSize = 0

    private var uGradeOpticsTex = 0
    private var uGradeHaloTex = 0
    private var uGradeRes = 0
    private var uGradeFrameIdx = 0
    private var uGradeExpGain = 0
    private var uGradeBlackFloor = 0
    private var uGradeWhiteCeiling = 0
    private var uGradeContrast = 0
    private var uGradeSaturation = 0
    private var uGradeShadowTint = 0
    private var uGradeMidTint = 0
    private var uGradeHighTint = 0
    private var uGradeWarmPop = 0
    private var uGradeGrainAmt = 0
    private var uGradeGrainScale = 0
    private var uGradeHaloAmt = 0
    private var uGradeHaloWarmth = 0
    private var uGradeVignette = 0
    private var uGradeGateMode = 0

    @Volatile
    private var params: Super8Params = Super8Params()

    @Volatile
    private var isRecording = false

    // Film gate cadence state (drives 18 fps or 24 fps timing identically for preview & encoder)
    private var filmFrameIndex = 0L
    private var lastFilmTickNs = 0L
    private var recordingFrameCount = 0L
    private var recordingStartPtsNs = 0L
    private var released = false

    fun initialize() {
        glHandler.post {
            try {
                eglCore = EglCore()
                dummySurface = eglCore!!.createOffscreenSurface(1, 1)
                eglCore!!.makeCurrent(dummySurface)

                setupQuad()
                setupShaders()
                setupFramebuffers()
                setupCameraTexture()

                val st = cameraSurfaceTexture!!
                onCameraSurfaceReady(st)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize OpenGL ES 3.0 Super 8 renderer", e)
            }
        }
    }

    fun updateParams(newParams: Super8Params) {
        params = newParams
    }

    @Volatile
    private var geomBufferW = RENDER_WIDTH
    @Volatile
    private var geomBufferH = RENDER_HEIGHT
    @Volatile
    private var geomSensorOrientation = 90
    @Volatile
    private var geomDisplayRotation = 0
    @Volatile
    private var geomIsFrontCamera = false
    @Volatile
    private var geomDirty = true
    private var lastStRot90 = false
    private var lastStMirrored = false

    fun updateCameraGeometry(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontCamera: Boolean
    ) {
        geomBufferW = bufferWidth
        geomBufferH = bufferHeight
        geomSensorOrientation = sensorOrientation
        geomDisplayRotation = displayRotationDegrees
        geomIsFrontCamera = isFrontCamera
        geomDirty = true
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        glHandler.post {
            val core = eglCore ?: return@post
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
                core.releaseSurface(previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                previewWidth = width.coerceAtLeast(1)
                previewHeight = height.coerceAtLeast(1)
                previewEglSurface = core.createWindowSurface(surface)
            }
        }
    }

    fun updatePreviewSize(width: Int, height: Int) {
        glHandler.post {
            previewWidth = width.coerceAtLeast(1)
            previewHeight = height.coerceAtLeast(1)
        }
    }

    fun startRecordingToSurface(encoderSurface: Surface, onStarted: () -> Unit) {
        glHandler.post {
            val core = eglCore ?: return@post
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
                core.releaseSurface(encoderEglSurface)
            }
            encoderEglSurface = core.createWindowSurface(encoderSurface)
            recordingFrameCount = 0L
            recordingStartPtsNs = SystemClock.elapsedRealtimeNanos()
            lastFilmTickNs = 0L
            isRecording = true
            onStarted()
        }
    }

    fun stopRecordingSurface(onStopped: () -> Unit) {
        glHandler.post {
            isRecording = false
            val core = eglCore
            if (core != null && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
                core.releaseSurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            onStopped()
        }
    }

    fun release() {
        released = true
        glHandler.post {
            isRecording = false
            cameraSurfaceTexture?.setOnFrameAvailableListener(null)
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null

            val core = eglCore
            if (core != null) {
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    core.releaseSurface(previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    core.releaseSurface(encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (dummySurface != EGL14.EGL_NO_SURFACE) {
                    core.releaseSurface(dummySurface)
                    dummySurface = EGL14.EGL_NO_SURFACE
                }
                core.release()
                eglCore = null
            }
            glThread.quitSafely()
        }
    }

    private fun setupCameraTexture() {
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        cameraTexId = texIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(cameraTexId)
        st.setDefaultBufferSize(RENDER_WIDTH, RENDER_HEIGHT)
        st.setOnFrameAvailableListener({ onCameraFrameAvailable() }, glHandler)
        cameraSurfaceTexture = st
    }

    private fun onCameraFrameAvailable() {
        if (released) return
        val core = eglCore ?: return
        val st = cameraSurfaceTexture ?: return

        val targetSurface = if (previewEglSurface != EGL14.EGL_NO_SURFACE) previewEglSurface else dummySurface
        core.makeCurrent(targetSurface)
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)

        val stRot90 = CameraUvTransform.isStMatrixRotated90(stMatrix)
        val stMirrored = CameraUvTransform.isStMatrixMirrored(stMatrix)
        if (geomDirty || stRot90 != lastStRot90 || stMirrored != lastStMirrored) {
            lastStRot90 = stRot90
            lastStMirrored = stMirrored
            geomDirty = false
            cropMatrix = CameraUvTransform.buildCenterCropMatrix(
                bufferWidth = geomBufferW,
                bufferHeight = geomBufferH,
                sensorOrientation = geomSensorOrientation,
                displayRotationDegrees = geomDisplayRotation,
                isFrontCamera = geomIsFrontCamera,
                outputAspect = CameraUvTransform.TARGET_ASPECT,
                stMatrix = stMatrix
            )
            Log.i(TAG, "Updated UV cropMatrix: buf=${geomBufferW}x${geomBufferH} sensor=$geomSensorOrientation front=$geomIsFrontCamera stRot90=$stRot90 stMirrored=$stMirrored")
        }

        val nowNs = SystemClock.elapsedRealtimeNanos()
        val p = params
        val intervalNs = p.fpsMode.frameIntervalNs

        // Enforce authentic Super 8 18 fps or 24 fps cadence:
        // Only advance the film gate & emit a frame when the film-gate interval elapses!
        val shouldEmitFilmFrame = if (lastFilmTickNs == 0L) {
            true
        } else {
            // Allow 3ms jitter tolerance so 30fps camera frames lock cleanly to 18fps/24fps
            (nowNs - lastFilmTickNs) >= (intervalNs - 3_000_000L)
        }

        if (!shouldEmitFilmFrame) {
            return
        }

        lastFilmTickNs = nowNs
        filmFrameIndex++

        // Run Passes 1 & 2 once into shared FBOs
        renderOffscreenPasses(p)

        // Pass 3A -> Live 4:3 Viewfinder
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            core.makeCurrent(previewEglSurface)
            renderFilmGradePass(p, previewWidth, previewHeight)
            core.swapBuffers(previewEglSurface)
        }

        // Pass 3B -> Hardware MediaCodec 1440x1080 4:3 Encoder Surface
        if (isRecording && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            core.makeCurrent(encoderEglSurface)
            renderFilmGradePass(p, RENDER_WIDTH, RENDER_HEIGHT)
            // Exact constant frame-rate presentation timestamps for silky-smooth 18 or 24 fps playback
            val ptsNs = recordingFrameCount * intervalNs
            core.setPresentationTime(encoderEglSurface, ptsNs)
            core.swapBuffers(encoderEglSurface)
            recordingFrameCount++
            onEncoderFrameRendered()
        }
    }

    private fun renderOffscreenPasses(p: Super8Params) {
        val stock = p.stock
        val weave = p.gateWeaveAmount

        // Organic mechanical Super 8 gate weave (vertical pull-down jitter > horizontal)
        val t = filmFrameIndex.toDouble()
        val weaveX = (sin(t * 2.17) * 0.45 + sin(t * 5.73) * 0.55).toFloat() * 0.00075f * weave
        val weaveY = (sin(t * 3.11 + 1.2) * 0.50 + sin(t * 7.43) * 0.50).toFloat() * 0.00210f * weave

        // --- PASS 1: Optics -> opticsFbo (1440x1080) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, opticsFbo)
        GLES30.glViewport(0, 0, RENDER_WIDTH, RENDER_HEIGHT)
        GLES30.glUseProgram(opticsProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glUniformMatrix4fv(uOptStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniformMatrix4fv(uOptCropMatrix, 1, false, cropMatrix, 0)
        GLES30.glUniform2f(uOptTexelSize, 1.0f / RENDER_WIDTH, 1.0f / RENDER_HEIGHT)
        GLES30.glUniform1f(uOptSoftness, p.lensSoftness)
        GLES30.glUniform1f(uOptChromatic, stock.chromaticAberration)
        GLES30.glUniform2f(uOptWeave, weaveX, weaveY)
        drawQuad()

        // --- PASS 2A: Highlight Extract + H-Blur -> haloHFbo (720x540) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloHFbo)
        GLES30.glViewport(0, 0, HALO_WIDTH, HALO_HEIGHT)
        GLES30.glUseProgram(halationHProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, opticsTex)
        GLES30.glUniform2f(uHaloHTexelSize, 1.0f / HALO_WIDTH, 1.0f / HALO_HEIGHT)
        drawQuad()

        // --- PASS 2B: V-Blur -> haloVFbo (720x540) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloVFbo)
        GLES30.glViewport(0, 0, HALO_WIDTH, HALO_HEIGHT)
        GLES30.glUseProgram(halationVProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloHTex)
        GLES30.glUniform2f(uHaloVTexelSize, 1.0f / HALO_WIDTH, 1.0f / HALO_HEIGHT)
        drawQuad()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun renderFilmGradePass(p: Super8Params, viewportW: Int, viewportH: Int) {
        val stock = p.stock
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewportW, viewportH)
        GLES30.glUseProgram(filmGradeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, opticsTex)
        GLES30.glUniform1i(uGradeOpticsTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloVTex)
        GLES30.glUniform1i(uGradeHaloTex, 1)

        // Subtle mechanical rotary-shutter micro-flicker (±1.8% scaled by weaveAmount)
        val t = filmFrameIndex.toDouble()
        val flicker = 1.0f + (sin(t * 4.37) * 0.5 + sin(t * 11.13) * 0.5).toFloat() * 0.018f * p.gateWeaveAmount
        val evGain = 2.0f.pow(p.exposureEv * 0.35f) * flicker

        GLES30.glUniform2f(uGradeRes, RENDER_WIDTH.toFloat(), RENDER_HEIGHT.toFloat())
        GLES30.glUniform1f(uGradeFrameIdx, (filmFrameIndex % 10000L).toFloat())
        GLES30.glUniform1f(uGradeExpGain, evGain)

        GLES30.glUniform1f(uGradeBlackFloor, stock.blackFloor)
        GLES30.glUniform1f(uGradeWhiteCeiling, stock.whiteCeiling)
        GLES30.glUniform1f(uGradeContrast, stock.contrast)
        GLES30.glUniform1f(uGradeSaturation, stock.saturation)
        GLES30.glUniform3f(uGradeShadowTint, stock.shadowTintR, stock.shadowTintG, stock.shadowTintB)
        GLES30.glUniform3f(uGradeMidTint, stock.midtoneTintR, stock.midtoneTintG, stock.midtoneTintB)
        GLES30.glUniform3f(uGradeHighTint, stock.highlightTintR, stock.highlightTintG, stock.highlightTintB)
        GLES30.glUniform1f(uGradeWarmPop, stock.warmPop)

        GLES30.glUniform1f(uGradeGrainAmt, p.grainAmount)
        GLES30.glUniform1f(uGradeGrainScale, stock.grainCellScale)
        GLES30.glUniform1f(uGradeHaloAmt, p.halationAmount)
        GLES30.glUniform1f(uGradeHaloWarmth, stock.halationWarmth)
        GLES30.glUniform1f(uGradeVignette, stock.vignetteStrength)
        GLES30.glUniform1i(uGradeGateMode, p.gateMode.shaderValue)

        drawQuad()
    }

    private fun setupQuad() {
        val vertices = floatArrayOf(
            // X, Y, U, V
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        quadVertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(vertices)
                position(0)
            }
    }

    private fun drawQuad() {
        quadVertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVertexBuffer)

        quadVertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVertexBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun setupShaders() {
        opticsProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.OPTICS_FRAGMENT_SHADER)
        uOptStMatrix = GLES30.glGetUniformLocation(opticsProgram, "uStMatrix")
        uOptCropMatrix = GLES30.glGetUniformLocation(opticsProgram, "uCropMatrix")
        uOptTexelSize = GLES30.glGetUniformLocation(opticsProgram, "uTexelSize")
        uOptSoftness = GLES30.glGetUniformLocation(opticsProgram, "uLensSoftness")
        uOptChromatic = GLES30.glGetUniformLocation(opticsProgram, "uChromaticAberration")
        uOptWeave = GLES30.glGetUniformLocation(opticsProgram, "uGateWeaveOffset")
        GLES30.glUseProgram(opticsProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(opticsProgram, "uCameraTex"), 0)

        halationHProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_EXTRACT_H_SHADER)
        uHaloHTexelSize = GLES30.glGetUniformLocation(halationHProgram, "uTexelSize")
        GLES30.glUseProgram(halationHProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(halationHProgram, "uSourceTex"), 0)

        halationVProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_BLUR_V_SHADER)
        uHaloVTexelSize = GLES30.glGetUniformLocation(halationVProgram, "uTexelSize")
        GLES30.glUseProgram(halationVProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(halationVProgram, "uHorizTex"), 0)

        filmGradeProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.FILM_GRADE_FRAGMENT_SHADER)
        uGradeOpticsTex = GLES30.glGetUniformLocation(filmGradeProgram, "uOpticsTex")
        uGradeHaloTex = GLES30.glGetUniformLocation(filmGradeProgram, "uHalationTex")
        uGradeRes = GLES30.glGetUniformLocation(filmGradeProgram, "uResolution")
        uGradeFrameIdx = GLES30.glGetUniformLocation(filmGradeProgram, "uFilmFrameIndex")
        uGradeExpGain = GLES30.glGetUniformLocation(filmGradeProgram, "uExposureGain")
        uGradeBlackFloor = GLES30.glGetUniformLocation(filmGradeProgram, "uBlackFloor")
        uGradeWhiteCeiling = GLES30.glGetUniformLocation(filmGradeProgram, "uWhiteCeiling")
        uGradeContrast = GLES30.glGetUniformLocation(filmGradeProgram, "uContrast")
        uGradeSaturation = GLES30.glGetUniformLocation(filmGradeProgram, "uSaturation")
        uGradeShadowTint = GLES30.glGetUniformLocation(filmGradeProgram, "uShadowTint")
        uGradeMidTint = GLES30.glGetUniformLocation(filmGradeProgram, "uMidtoneTint")
        uGradeHighTint = GLES30.glGetUniformLocation(filmGradeProgram, "uHighlightTint")
        uGradeWarmPop = GLES30.glGetUniformLocation(filmGradeProgram, "uWarmPop")
        uGradeGrainAmt = GLES30.glGetUniformLocation(filmGradeProgram, "uGrainAmount")
        uGradeGrainScale = GLES30.glGetUniformLocation(filmGradeProgram, "uGrainCellScale")
        uGradeHaloAmt = GLES30.glGetUniformLocation(filmGradeProgram, "uHalationAmount")
        uGradeHaloWarmth = GLES30.glGetUniformLocation(filmGradeProgram, "uHalationWarmth")
        uGradeVignette = GLES30.glGetUniformLocation(filmGradeProgram, "uVignetteStrength")
        uGradeGateMode = GLES30.glGetUniformLocation(filmGradeProgram, "uGateMode")
    }

    private fun setupFramebuffers() {
        val (f1, t1) = createFbo(RENDER_WIDTH, RENDER_HEIGHT)
        opticsFbo = f1; opticsTex = t1

        val (f2, t2) = createFbo(HALO_WIDTH, HALO_HEIGHT)
        haloHFbo = f2; haloHTex = t2

        val (f3, t3) = createFbo(HALO_WIDTH, HALO_HEIGHT)
        haloVFbo = f3; haloVTex = t3
    }

    private fun createFbo(width: Int, height: Int): Pair<Int, Int> {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[0])
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, texs[0], 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        require(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete: $status" }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return fbos[0] to texs[0]
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            val info = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw RuntimeException("GL program link failed: $info")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("GL shader compile failed: $info")
        }
        return shader
    }
}
