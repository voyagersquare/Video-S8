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
 * v1.1.0 Multi-Pass Plastic-Lens & True 3-Frame Film-Strip Pipeline:
 * 1A. Camera OES -> Horizontal plastic-lens radial blur & barrel curve -> opticsTmpFbo (1440x1080)
 * 1B. opticsTmpFbo -> Vertical plastic-lens radial blur & lateral CA -> 3-slot optical ring buffer (Frame N-1, N, N+1)
 * 2A/2B. Current Frame N -> Wide separable uncoated-lens veiling glare & halation -> haloVFbo (720x540)
 * 3. Frame N + Frame N-1 (top strip) + Frame N+1 (bottom strip) + Halation -> Pass 3
 *    (full-res crisp clumped film grain ON TOP of soft plastic optics, living walking & color-shifting sprocket)
 *    rendered identically to both live 4:3 viewfinder AND MediaCodec 1440x1080 encoder Surface!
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
    private var opticsHProgram = 0
    private var opticsVProgram = 0
    private var halationHProgram = 0
    private var halationVProgram = 0
    private var filmGradeProgram = 0

    // Framebuffers & textures:
    // opticsTmpFbo for Pass 1A, 3-slot ring buffer for Pass 1B (prev/curr/next frames), and 2 halation FBOs
    private var opticsTmpFbo = 0
    private var opticsTmpTex = 0
    private val ringFbos = IntArray(3)
    private val ringTexs = IntArray(3)
    private var ringWriteIdx = 0
    private var ringInitializedFrames = 0

    private var haloHFbo = 0
    private var haloHTex = 0
    private var haloVFbo = 0
    private var haloVTex = 0

    // Cached uniform locations
    private var uOptHStMatrix = 0
    private var uOptHCropMatrix = 0
    private var uOptHTexelSize = 0
    private var uOptHSoftness = 0

    private var uOptVTexelSize = 0
    private var uOptVSoftness = 0
    private var uOptVChromatic = 0

    private var uHaloHTexelSize = 0
    private var uHaloVTexelSize = 0

    private var uGradeCurrTex = 0
    private var uGradePrevTex = 0
    private var uGradeNextTex = 0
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
    private var uGradeSoftness = 0
    private var uGradeGrainAmt = 0
    private var uGradeGrainScale = 0
    private var uGradeHaloAmt = 0
    private var uGradeHaloWarmth = 0
    private var uGradeVignette = 0
    private var uGradeWeaveAmt = 0
    private var uGradeDustScratches = 0
    private var uGradeGateMode = 0

    @Volatile
    private var params: Super8Params = Super8Params()

    @Volatile
    private var isRecording = false
    @Volatile
    private var isPaused = false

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

    private val filmGateCadence = FilmGateCadence()
    private var filmFrameIndex = 0L
    private var recordingFrameCount = 0L
    private var recordingStartNs = 0L
    private var pauseStartedNs = 0L
    private var totalPausedNs = 0L
    private var lastEncodedPtsNs = -1L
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
            recordingStartNs = 0L
            pauseStartedNs = 0L
            totalPausedNs = 0L
            lastEncodedPtsNs = -1L
            isPaused = false
            filmGateCadence.reset()
            isRecording = true
            onStarted()
        }
    }

    fun setRecordingPaused(paused: Boolean) {
        glHandler.post {
            if (!isRecording || isPaused == paused) return@post
            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (paused) {
                isPaused = true
                pauseStartedNs = nowNs
            } else {
                if (pauseStartedNs > 0L) {
                    totalPausedNs += (nowNs - pauseStartedNs).coerceAtLeast(0L)
                    pauseStartedNs = 0L
                }
                isPaused = false
                filmGateCadence.reset()
            }
        }
    }

    fun stopRecordingSurface(onStopped: () -> Unit) {
        glHandler.post {
            isRecording = false
            isPaused = false
            pauseStartedNs = 0L
            totalPausedNs = 0L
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

        if (!filmGateCadence.shouldEmit(nowNs, p.fpsMode.fps)) {
            return
        }

        filmFrameIndex++

        // Render Passes 1A, 1B (into 3-frame ring buffer), 2A, 2B
        val (prevTex, currTex, nextTex) = renderOffscreenPasses(p)

        // Pass 3A -> Live 4:3 Viewfinder
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            core.makeCurrent(previewEglSurface)
            renderFilmGradePass(p, prevTex, currTex, nextTex, previewWidth, previewHeight)
            core.swapBuffers(previewEglSurface)
        }

        // Pass 3B -> Hardware MediaCodec 1440x1080 4:3 Encoder Surface (skipped cleanly while paused)
        if (isRecording && !isPaused && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            core.makeCurrent(encoderEglSurface)
            renderFilmGradePass(p, prevTex, currTex, nextTex, RENDER_WIDTH, RENDER_HEIGHT)
            if (recordingStartNs == 0L) {
                recordingStartNs = nowNs
                totalPausedNs = 0L
            }
            val activeElapsedNs = (nowNs - recordingStartNs - totalPausedNs).coerceAtLeast(0L)
            val ptsNs = if (recordingFrameCount == 0L) 0L else maxOf(activeElapsedNs, lastEncodedPtsNs + 16_000_000L)
            lastEncodedPtsNs = ptsNs
            core.setPresentationTime(encoderEglSurface, ptsNs)
            core.swapBuffers(encoderEglSurface)
            recordingFrameCount++
            onEncoderFrameRendered()
        }
    }

    /**
     * Runs 2-pass plastic-lens optics into the 3-frame ring buffer and halation on Frame N.
     * Returns Triple(prevTex [N-1], currTex [N], nextTex [N+1]).
     */
    private fun renderOffscreenPasses(p: Super8Params): Triple<Int, Int, Int> {
        val stock = p.stock

        // --- PASS 1A: Camera OES -> Horizontal Plastic-Lens Blur (opticsTmpFbo 1440x1080) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, opticsTmpFbo)
        GLES30.glViewport(0, 0, RENDER_WIDTH, RENDER_HEIGHT)
        GLES30.glUseProgram(opticsHProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glUniformMatrix4fv(uOptHStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniformMatrix4fv(uOptHCropMatrix, 1, false, cropMatrix, 0)
        GLES30.glUniform2f(uOptHTexelSize, 1.0f / RENDER_WIDTH, 1.0f / RENDER_HEIGHT)
        GLES30.glUniform1f(uOptHSoftness, p.lensSoftness)
        drawQuad()

        // --- PASS 1B: Vertical Plastic-Lens Blur + Lateral CA -> ringFbos[ringWriteIdx] (Frame N+1) ---
        val nextSlot = ringWriteIdx
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ringFbos[nextSlot])
        GLES30.glViewport(0, 0, RENDER_WIDTH, RENDER_HEIGHT)
        GLES30.glUseProgram(opticsVProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, opticsTmpTex)
        GLES30.glUniform2f(uOptVTexelSize, 1.0f / RENDER_WIDTH, 1.0f / RENDER_HEIGHT)
        GLES30.glUniform1f(uOptVSoftness, p.lensSoftness)
        GLES30.glUniform1f(uOptVChromatic, stock.chromaticAberration)
        drawQuad()

        // Warm up all 3 ring slots on the very first frame so startup never flashes black
        val prevTex: Int
        val currTex: Int
        val nextTex: Int
        if (ringInitializedFrames < 2) {
            ringInitializedFrames++
            prevTex = ringTexs[nextSlot]
            currTex = ringTexs[nextSlot]
            nextTex = ringTexs[nextSlot]
        } else {
            val currSlot = (nextSlot + 2) % 3
            val prevSlot = (nextSlot + 1) % 3
            prevTex = ringTexs[prevSlot]
            currTex = ringTexs[currSlot]
            nextTex = ringTexs[nextSlot]
        }
        ringWriteIdx = (ringWriteIdx + 1) % 3

        // --- PASS 2A: Uncoated Plastic-Lens Veiling Glare & Halation Extract + H-Blur (720x540) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloHFbo)
        GLES30.glViewport(0, 0, HALO_WIDTH, HALO_HEIGHT)
        GLES30.glUseProgram(halationHProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, currTex)
        GLES30.glUniform2f(uHaloHTexelSize, 1.0f / HALO_WIDTH, 1.0f / HALO_HEIGHT)
        drawQuad()

        // --- PASS 2B: Vertical Wide Gaussian Scatter (720x540) ---
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloVFbo)
        GLES30.glViewport(0, 0, HALO_WIDTH, HALO_HEIGHT)
        GLES30.glUseProgram(halationVProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloHTex)
        GLES30.glUniform2f(uHaloVTexelSize, 1.0f / HALO_WIDTH, 1.0f / HALO_HEIGHT)
        drawQuad()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return Triple(prevTex, currTex, nextTex)
    }

    private fun renderFilmGradePass(
        p: Super8Params,
        prevTex: Int,
        currTex: Int,
        nextTex: Int,
        viewportW: Int,
        viewportH: Int
    ) {
        val stock = p.stock
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewportW, viewportH)
        GLES30.glUseProgram(filmGradeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, currTex)
        GLES30.glUniform1i(uGradeCurrTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevTex)
        GLES30.glUniform1i(uGradePrevTex, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, nextTex)
        GLES30.glUniform1i(uGradeNextTex, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloVTex)
        GLES30.glUniform1i(uGradeHaloTex, 3)

        // Subtle mechanical rotary-shutter micro-flicker (±2.1% scaled by gateWeaveAmount)
        val t = filmFrameIndex.toDouble()
        val flicker = 1.0f + (sin(t * 4.37) * 0.5 + sin(t * 11.13) * 0.5).toFloat() * 0.021f * p.gateWeaveAmount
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

        GLES30.glUniform1f(uGradeSoftness, p.lensSoftness)
        GLES30.glUniform1f(uGradeGrainAmt, p.grainAmount)
        GLES30.glUniform1f(uGradeGrainScale, stock.grainCellScale)
        GLES30.glUniform1f(uGradeHaloAmt, p.halationAmount)
        GLES30.glUniform1f(uGradeHaloWarmth, stock.halationWarmth)
        GLES30.glUniform1f(uGradeVignette, stock.vignetteStrength)
        GLES30.glUniform1f(uGradeWeaveAmt, p.gateWeaveAmount)
        GLES30.glUniform1f(uGradeDustScratches, p.dustScratchesAmount)
        GLES30.glUniform1i(uGradeGateMode, p.gateMode.shaderValue)

        drawQuad()
    }

    private fun setupQuad() {
        val vertices = floatArrayOf(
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
        opticsHProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.OPTICS_H_FRAGMENT_SHADER)
        uOptHStMatrix = GLES30.glGetUniformLocation(opticsHProgram, "uStMatrix")
        uOptHCropMatrix = GLES30.glGetUniformLocation(opticsHProgram, "uCropMatrix")
        uOptHTexelSize = GLES30.glGetUniformLocation(opticsHProgram, "uTexelSize")
        uOptHSoftness = GLES30.glGetUniformLocation(opticsHProgram, "uLensSoftness")
        GLES30.glUseProgram(opticsHProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(opticsHProgram, "uCameraTex"), 0)

        opticsVProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.OPTICS_V_FRAGMENT_SHADER)
        uOptVTexelSize = GLES30.glGetUniformLocation(opticsVProgram, "uTexelSize")
        uOptVSoftness = GLES30.glGetUniformLocation(opticsVProgram, "uLensSoftness")
        uOptVChromatic = GLES30.glGetUniformLocation(opticsVProgram, "uChromaticAberration")
        GLES30.glUseProgram(opticsVProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(opticsVProgram, "uHorizOpticsTex"), 0)

        halationHProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_EXTRACT_H_SHADER)
        uHaloHTexelSize = GLES30.glGetUniformLocation(halationHProgram, "uTexelSize")
        GLES30.glUseProgram(halationHProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(halationHProgram, "uSourceTex"), 0)

        halationVProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_BLUR_V_SHADER)
        uHaloVTexelSize = GLES30.glGetUniformLocation(halationVProgram, "uTexelSize")
        GLES30.glUseProgram(halationVProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(halationVProgram, "uHorizTex"), 0)

        filmGradeProgram = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.FILM_GRADE_FRAGMENT_SHADER)
        uGradeCurrTex = GLES30.glGetUniformLocation(filmGradeProgram, "uCurrTex")
        uGradePrevTex = GLES30.glGetUniformLocation(filmGradeProgram, "uPrevTex")
        uGradeNextTex = GLES30.glGetUniformLocation(filmGradeProgram, "uNextTex")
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
        uGradeSoftness = GLES30.glGetUniformLocation(filmGradeProgram, "uLensSoftness")
        uGradeGrainAmt = GLES30.glGetUniformLocation(filmGradeProgram, "uGrainAmount")
        uGradeGrainScale = GLES30.glGetUniformLocation(filmGradeProgram, "uGrainCellScale")
        uGradeHaloAmt = GLES30.glGetUniformLocation(filmGradeProgram, "uHalationAmount")
        uGradeHaloWarmth = GLES30.glGetUniformLocation(filmGradeProgram, "uHalationWarmth")
        uGradeVignette = GLES30.glGetUniformLocation(filmGradeProgram, "uVignetteStrength")
        uGradeWeaveAmt = GLES30.glGetUniformLocation(filmGradeProgram, "uGateWeaveAmount")
        uGradeDustScratches = GLES30.glGetUniformLocation(filmGradeProgram, "uDustScratchesAmount")
        uGradeGateMode = GLES30.glGetUniformLocation(filmGradeProgram, "uGateMode")
    }

    private fun setupFramebuffers() {
        val (tmpF, tmpT) = createFbo(RENDER_WIDTH, RENDER_HEIGHT)
        opticsTmpFbo = tmpF
        opticsTmpTex = tmpT

        for (i in 0 until 3) {
            val (f, t) = createFbo(RENDER_WIDTH, RENDER_HEIGHT)
            ringFbos[i] = f
            ringTexs[i] = t
        }

        val (f2, t2) = createFbo(HALO_WIDTH, HALO_HEIGHT)
        haloHFbo = f2
        haloHTex = t2

        val (f3, t3) = createFbo(HALO_WIDTH, HALO_HEIGHT)
        haloVFbo = f3
        haloVTex = t3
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
