package com.voyagersquare.videos8.recorder

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.voyagersquare.videos8.gl.CameraUvTransform
import com.voyagersquare.videos8.gl.EglCore
import com.voyagersquare.videos8.gl.FilmGateCadence
import com.voyagersquare.videos8.gl.Super8Renderer
import com.voyagersquare.videos8.gl.Super8Shaders
import com.voyagersquare.videos8.model.AudioMode
import com.voyagersquare.videos8.model.Super8Params
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlin.math.sin

/**
 * Offline hardware-accelerated Gallery video converter that passes any existing phone video
 * through the exact same OpenGL ES 3.0 Super 8 multi-pass plastic-lens, 3-frame film-strip,
 * halation, grain, and dust/scratches pipeline, outputting a 1440x1080 4:3 MP4 at 18 or 24 FPS
 * directly into Movies/Video-S8/.
 */
class Super8GalleryExporter(private val context: Context) {

    companion object {
        private const val TAG = "Super8GalleryExporter"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val VIDEO_BITRATE = 18_000_000
        private const val HALO_W = 720
        private const val HALO_H = 540
    }

    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Converts [inputUri] using [params] on the caller's background thread.
     * Reports progress in [0..100] via [onProgress]. Returns saved MediaStore Uri or null if cancelled.
     */
    fun exportVideo(
        inputUri: Uri,
        params: Super8Params,
        onProgress: (Int) -> Unit
    ): Uri? {
        cancelled.set(false)
        onProgress(1)

        // Inspect source metadata
        val retriever = MediaMetadataRetriever()
        val metaDurationUs: Long
        val metaRotation: Int
        try {
            retriever.setDataSource(context, inputUri)
            metaDurationUs = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) * 1000L
            metaRotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        val extractor = MediaExtractor()
        extractor.setDataSource(context, inputUri, null)

        var srcVideoTrack = -1
        var srcAudioTrack = -1
        var srcVideoFormat: MediaFormat? = null
        var srcAudioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (srcVideoTrack == -1 && mime.startsWith("video/")) {
                srcVideoTrack = i
                srcVideoFormat = fmt
            } else if (srcAudioTrack == -1 && mime.startsWith("audio/")) {
                srcAudioTrack = i
                srcAudioFormat = fmt
            }
        }
        val videoFmt = srcVideoFormat ?: run {
            extractor.release()
            throw IllegalArgumentException("Odabrana datoteka ne sadrži video zapis.")
        }

        val srcWidth = videoFmt.getInteger(MediaFormat.KEY_WIDTH)
        val srcHeight = videoFmt.getInteger(MediaFormat.KEY_HEIGHT)
        val srcRotation = if (videoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
            videoFmt.getInteger(MediaFormat.KEY_ROTATION)
        } else {
            metaRotation
        }
        val durationUs = if (videoFmt.containsKey(MediaFormat.KEY_DURATION)) {
            videoFmt.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(metaDurationUs)
        } else {
            metaDurationUs
        }.coerceAtLeast(1_000_000L)

        // Optional Step A: Pre-process audio with VintageAudioProcessor when AudioMode == VINTAGE_STRIPE
        var tempVintageAudioFile: File? = null
        var finalAudioFormat: MediaFormat? = null
        val wantAudio = params.audioMode != AudioMode.SILENT && srcAudioTrack >= 0 && srcAudioFormat != null
        if (wantAudio) {
            val srcAudioMime = srcAudioFormat!!.getString(MediaFormat.KEY_MIME) ?: ""
            if (params.audioMode == AudioMode.MICROPHONE && srcAudioMime == AUDIO_MIME) {
                // Fast lossless AAC passthrough
                finalAudioFormat = srcAudioFormat
            } else {
                // Decode source audio -> optional Vintage Magnetic Stripe DSP -> temp AAC m4a
                tempVintageAudioFile = File(context.cacheDir, "s8_aud_${System.currentTimeMillis()}.m4a")
                finalAudioFormat = processAudioToTempM4a(
                    inputUri = inputUri,
                    srcAudioTrack = srcAudioTrack,
                    srcAudioFormat = srcAudioFormat,
                    applyVintageDsp = params.audioMode == AudioMode.VINTAGE_STRIPE,
                    fps = params.fpsMode.fps,
                    outFile = tempVintageAudioFile
                )
                if (finalAudioFormat == null) {
                    tempVintageAudioFile.delete()
                    tempVintageAudioFile = null
                }
            }
        }
        if (cancelled.get()) {
            tempVintageAudioFile?.delete()
            extractor.release()
            return null
        }
        onProgress(10)

        // Create output MediaStore entry
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "S8_IMPORT_${stamp}_${params.stock.name}_${params.fpsMode.fps}fps.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Video-S8")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val outputUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Neuspješno kreiranje MediaStore datoteke.")
        val pfd = resolver.openFileDescriptor(outputUri, "rw")
            ?: throw IllegalStateException("Neuspješno otvaranje izlazne datoteke.")

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var videoTrackOut = -1
        var audioTrackOut = -1
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var decoderSurface: Surface? = null
        var decoderSurfaceTexture: SurfaceTexture? = null
        var eglCore: EglCore? = null
        var encoderEglSurface: EGLSurface? = null
        val frameThread = HandlerThread("Super8-ExportFrame").apply { start() }
        val frameHandler = Handler(frameThread.looper)
        var succeeded = false

        try {
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // Configure H.264 1440x1080 4:3 encoder
            val encFormat = MediaFormat.createVideoFormat(
                VIDEO_MIME,
                Super8Renderer.RENDER_WIDTH,
                Super8Renderer.RENDER_HEIGHT
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, params.fpsMode.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(VIDEO_MIME)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            // Set up dedicated offline OpenGL ES 3.0 context & Super 8 shader pipeline
            eglCore = EglCore()
            encoderEglSurface = eglCore.createWindowSurface(encoderInputSurface)
            eglCore.makeCurrent(encoderEglSurface)

            val glPipe = OfflineSuper8GlPipeline()
            decoderSurfaceTexture = SurfaceTexture(glPipe.cameraTexId)
            val frameSyncLock = Object()
            var frameAvailable = false
            decoderSurfaceTexture.setOnFrameAvailableListener({
                synchronized(frameSyncLock) {
                    frameAvailable = true
                    frameSyncLock.notifyAll()
                }
            }, frameHandler)
            decoderSurface = Surface(decoderSurfaceTexture)

            // Configure source video decoder
            extractor.selectTrack(srcVideoTrack)
            val srcVideoMime = videoFmt.getString(MediaFormat.KEY_MIME)!!
            decoder = MediaCodec.createDecoderByType(srcVideoMime)
            decoder.configure(videoFmt, decoderSurface, null, 0)
            decoder.start()

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val stMatrix = FloatArray(16)
            var cropMatrix: FloatArray? = null

            var inputDone = false
            var decoderDone = false
            val targetIntervalUs = 1_000_000L / params.fpsMode.fps
            val cadence = FilmGateCadence()
            var firstSrcPtsUs = -1L
            var lastEmittedPtsNs = -1L
            var emittedFrames = 0L

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000 else 0)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (videoTrackOut == -1) {
                            videoTrackOut = muxer.addTrack(encoder.outputFormat)
                            if (finalAudioFormat != null) {
                                audioTrackOut = muxer.addTrack(finalAudioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (outIdx >= 0) {
                        val outBuf = encoder.getOutputBuffer(outIdx)
                        if (outBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            outBuf.position(encInfo.offset)
                            outBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(videoTrackOut, outBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            while (!decoderDone && !cancelled.get()) {
                // Feed compressed video packets into decoder
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                // Pull decoded frames
                val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                if (outIdx >= 0) {
                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val srcPtsNs = decInfo.presentationTimeUs * 1000L
                    val shouldRender = decInfo.size > 0 && cadence.shouldEmit(srcPtsNs, params.fpsMode.fps)

                    synchronized(frameSyncLock) {
                        frameAvailable = false
                    }
                    decoder.releaseOutputBuffer(outIdx, shouldRender)

                    if (shouldRender) {
                        // Wait for SurfaceTexture to receive decoded GPU buffer
                        var gotFrame = false
                        synchronized(frameSyncLock) {
                            val deadline = System.currentTimeMillis() + 1500L
                            while (!frameAvailable && System.currentTimeMillis() < deadline) {
                                try { frameSyncLock.wait(50L) } catch (_: InterruptedException) { break }
                            }
                            gotFrame = frameAvailable
                        }
                        if (gotFrame) {
                            decoderSurfaceTexture.updateTexImage()
                            decoderSurfaceTexture.getTransformMatrix(stMatrix)
                            if (cropMatrix == null) {
                                cropMatrix = CameraUvTransform.buildCenterCropMatrix(
                                    bufferWidth = srcWidth,
                                    bufferHeight = srcHeight,
                                    sensorOrientation = srcRotation,
                                    displayRotationDegrees = 0,
                                    isFrontCamera = false,
                                    outputAspect = CameraUvTransform.TARGET_ASPECT,
                                    stMatrix = stMatrix
                                )
                            }

                            if (firstSrcPtsUs < 0L) {
                                firstSrcPtsUs = decInfo.presentationTimeUs
                            }
                            val relPtsNs = ((decInfo.presentationTimeUs - firstSrcPtsUs).coerceAtLeast(0L)) * 1000L
                            val ptsNs = if (emittedFrames == 0L) 0L else maxOf(relPtsNs, lastEmittedPtsNs + 1_000_000L)
                            lastEmittedPtsNs = ptsNs

                            glPipe.renderFrame(
                                stMatrix = stMatrix,
                                cropMatrix = cropMatrix!!,
                                params = params,
                                filmFrameIndex = emittedFrames + 1L
                            )
                            eglCore.setPresentationTime(encoderEglSurface, ptsNs)
                            eglCore.swapBuffers(encoderEglSurface)
                            emittedFrames++

                            drainEncoder(false)
                            val pct = (10 + ((decInfo.presentationTimeUs * 82L) / durationUs).toInt()).coerceIn(10, 92)
                            onProgress(pct)
                        }
                    }

                    if (isEos) {
                        decoderDone = true
                    }
                }
            }

            if (!cancelled.get() && emittedFrames > 0L) {
                drainEncoder(true)

                // Copy audio track matched cleanly to the exact video end timestamp
                if (muxerStarted && audioTrackOut >= 0) {
                    onProgress(95)
                    val audioExtractor = MediaExtractor()
                    try {
                        if (tempVintageAudioFile != null && tempVintageAudioFile.exists()) {
                            audioExtractor.setDataSource(tempVintageAudioFile.absolutePath)
                            audioExtractor.selectTrack(0)
                        } else {
                            audioExtractor.setDataSource(context, inputUri, null)
                            audioExtractor.selectTrack(srcAudioTrack)
                        }
                        val copyBuf = ByteBuffer.allocate(65536)
                        val audioInfo = MediaCodec.BufferInfo()
                        val maxAudioPtsUs = (lastEmittedPtsNs / 1000L) + targetIntervalUs
                        while (!cancelled.get()) {
                            val sz = audioExtractor.readSampleData(copyBuf, 0)
                            if (sz < 0) break
                            val pts = audioExtractor.sampleTime
                            if (pts > maxAudioPtsUs) break
                            audioInfo.offset = 0
                            audioInfo.size = sz
                            audioInfo.presentationTimeUs = pts.coerceAtLeast(0L)
                            audioInfo.flags = audioExtractor.sampleFlags
                            muxer.writeSampleData(audioTrackOut, copyBuf, audioInfo)
                            audioExtractor.advance()
                        }
                    } finally {
                        audioExtractor.release()
                    }
                }
                succeeded = !cancelled.get()
            }
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { decoderSurface?.release() } catch (_: Exception) {}
            try { decoderSurfaceTexture?.release() } catch (_: Exception) {}
            try {
                if (eglCore != null && encoderEglSurface != null) {
                    eglCore.releaseSurface(encoderEglSurface)
                }
            } catch (_: Exception) {}
            try { eglCore?.release() } catch (_: Exception) {}
            frameThread.quitSafely()
            try {
                if (muxerStarted) muxer?.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Muxer stop error", e)
                succeeded = false
            }
            try { muxer?.release() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            tempVintageAudioFile?.delete()
        }

        if (succeeded) {
            val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(outputUri, publish, null, null)
            onProgress(100)
            return outputUri
        } else {
            resolver.delete(outputUri, null, null)
            return null
        }
    }

    /**
     * Decodes source audio track to PCM, optionally applies Super 8 Vintage Magnetic Stripe DSP,
     * and encodes to a clean temporary AAC .m4a file.
     */
    private fun processAudioToTempM4a(
        inputUri: Uri,
        srcAudioTrack: Int,
        srcAudioFormat: MediaFormat,
        applyVintageDsp: Boolean,
        fps: Int,
        outFile: File
    ): MediaFormat? {
        val srcMime = srcAudioFormat.getString(MediaFormat.KEY_MIME) ?: return null
        val sampleRate = srcAudioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcChannels = srcAudioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

        val audioExtractor = MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        var tempMuxer: MediaMuxer? = null
        var muxStarted = false
        var outFormat: MediaFormat? = null

        try {
            audioExtractor.setDataSource(context, inputUri, null)
            audioExtractor.selectTrack(srcAudioTrack)

            dec = MediaCodec.createDecoderByType(srcMime)
            dec.configure(srcAudioFormat, null, null, 0)
            dec.start()

            val encFmt = MediaFormat.createAudioFormat(AUDIO_MIME, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
            }
            enc = MediaCodec.createEncoderByType(AUDIO_MIME)
            enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            tempMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIdx = -1

            val vintageDsp = if (applyVintageDsp) VintageAudioProcessor(sampleRate, fps) else null
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inDone = false
            var decDone = false
            var encDone = false
            var totalMonoSamples = 0L

            while (!encDone && !cancelled.get()) {
                if (!inDone) {
                    val idx = dec.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val buf = dec.getInputBuffer(idx)!!
                        val sz = audioExtractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(idx, 0, sz, audioExtractor.sampleTime, 0)
                            audioExtractor.advance()
                        }
                    }
                }

                if (!decDone) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, 5_000)
                    if (outIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val decBuf = dec.getOutputBuffer(outIdx)
                        if (decBuf != null && decInfo.size > 0) {
                            decBuf.position(decInfo.offset)
                            decBuf.limit(decInfo.offset + decInfo.size)
                            val rawBytes = ByteArray(decInfo.size)
                            decBuf.get(rawBytes)

                            // Downmix to mono 16-bit PCM
                            val monoBytes = if (srcChannels > 1) {
                                val frames = rawBytes.size / (2 * srcChannels)
                                val mono = ByteArray(frames * 2)
                                for (f in 0 until frames) {
                                    var sum = 0
                                    for (ch in 0 until srcChannels) {
                                        val p = (f * srcChannels + ch) * 2
                                        val s = ((rawBytes[p + 1].toInt() shl 8) or (rawBytes[p].toInt() and 0xFF)).toShort().toInt()
                                        sum += s
                                    }
                                    val avg = (sum / srcChannels).coerceIn(-32768, 32767)
                                    mono[f * 2] = (avg and 0xFF).toByte()
                                    mono[f * 2 + 1] = ((avg shr 8) and 0xFF).toByte()
                                }
                                mono
                            } else {
                                rawBytes
                            }

                            vintageDsp?.processInPlace(monoBytes, monoBytes.size)

                            // Feed mono PCM into AAC encoder (chunked to fit input buffer)
                            var offset = 0
                            while (offset < monoBytes.size && !cancelled.get()) {
                                val encInIdx = enc.dequeueInputBuffer(10_000)
                                if (encInIdx >= 0) {
                                    val encBuf = enc.getInputBuffer(encInIdx)!!
                                    val chunk = minOf(encBuf.capacity(), monoBytes.size - offset)
                                    encBuf.clear()
                                    encBuf.put(monoBytes, offset, chunk)
                                    val ptsUs = (totalMonoSamples * 1_000_000L) / sampleRate
                                    totalMonoSamples += chunk / 2
                                    enc.queueInputBuffer(encInIdx, 0, chunk, ptsUs, 0)
                                    offset += chunk
                                }
                                // Drain encoder as we go to prevent stalls
                                val drainIdx = enc.dequeueOutputBuffer(encInfo, 0)
                                if (drainIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    outFormat = enc.outputFormat
                                    trackIdx = tempMuxer.addTrack(outFormat)
                                    tempMuxer.start()
                                    muxStarted = true
                                } else if (drainIdx >= 0) {
                                    val eb = enc.getOutputBuffer(drainIdx)
                                    if (eb != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                                        eb.position(encInfo.offset)
                                        eb.limit(encInfo.offset + encInfo.size)
                                        tempMuxer.writeSampleData(trackIdx, eb, encInfo)
                                    }
                                    enc.releaseOutputBuffer(drainIdx, false)
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            decDone = true
                            val encInIdx = enc.dequeueInputBuffer(10_000)
                            if (encInIdx >= 0) {
                                val ptsUs = (totalMonoSamples * 1_000_000L) / sampleRate
                                enc.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                        }
                    }
                }

                val encOutIdx = enc.dequeueOutputBuffer(encInfo, 5_000)
                if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFormat = enc.outputFormat
                    trackIdx = tempMuxer.addTrack(outFormat)
                    tempMuxer.start()
                    muxStarted = true
                } else if (encOutIdx >= 0) {
                    val eb = enc.getOutputBuffer(encOutIdx)
                    if (eb != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                        eb.position(encInfo.offset)
                        eb.limit(encInfo.offset + encInfo.size)
                        tempMuxer.writeSampleData(trackIdx, eb, encInfo)
                    }
                    enc.releaseOutputBuffer(encOutIdx, false)
                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encDone = true
                    }
                }
            }
            return if (muxStarted && !cancelled.get()) outFormat else null
        } catch (e: Exception) {
            Log.w(TAG, "Vintage audio pre-processing failed, skipping audio: ${e.message}")
            return null
        } finally {
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
            try { enc?.stop() } catch (_: Exception) {}
            try { enc?.release() } catch (_: Exception) {}
            try { if (muxStarted) tempMuxer?.stop() } catch (_: Exception) {}
            try { tempMuxer?.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Self-contained OpenGL ES 3.0 runner using the exact same Super8Shaders programs & 3-frame ring buffer.
     */
    private class OfflineSuper8GlPipeline {
        val cameraTexId: Int
        private val quadBuffer: FloatBuffer

        private val opticsHProg: Int
        private val opticsVProg: Int
        private val haloHProg: Int
        private val haloVProg: Int
        private val gradeProg: Int

        private val opticsTmpFbo: Int
        private val opticsTmpTex: Int
        private val ringFbos = IntArray(3)
        private val ringTexs = IntArray(3)
        private val haloHFbo: Int
        private val haloHTex: Int
        private val haloVFbo: Int
        private val haloVTex: Int

        private var ringWriteIdx = 0
        private var ringInitCount = 0

        init {
            val verts = floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)
            quadBuffer = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(verts); position(0)
            }

            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            cameraTexId = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            opticsHProg = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.OPTICS_H_FRAGMENT_SHADER)
            opticsVProg = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.OPTICS_V_FRAGMENT_SHADER)
            haloHProg = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_EXTRACT_H_SHADER)
            haloVProg = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.HALATION_BLUR_V_SHADER)
            gradeProg = buildProgram(Super8Shaders.FULLSCREEN_VERTEX_SHADER, Super8Shaders.FILM_GRADE_FRAGMENT_SHADER)

            val (tf, tt) = createFbo(Super8Renderer.RENDER_WIDTH, Super8Renderer.RENDER_HEIGHT)
            opticsTmpFbo = tf; opticsTmpTex = tt
            for (i in 0 until 3) {
                val (f, t) = createFbo(Super8Renderer.RENDER_WIDTH, Super8Renderer.RENDER_HEIGHT)
                ringFbos[i] = f; ringTexs[i] = t
            }
            val (hf, ht) = createFbo(HALO_W, HALO_H)
            haloHFbo = hf; haloHTex = ht
            val (vf, vt) = createFbo(HALO_W, HALO_H)
            haloVFbo = vf; haloVTex = vt
        }

        fun renderFrame(
            stMatrix: FloatArray,
            cropMatrix: FloatArray,
            params: Super8Params,
            filmFrameIndex: Long
        ) {
            val w = Super8Renderer.RENDER_WIDTH
            val h = Super8Renderer.RENDER_HEIGHT
            val stock = params.stock

            // Pass 1A
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, opticsTmpFbo)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(opticsHProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(opticsHProg, "uCameraTex"), 0)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(opticsHProg, "uStMatrix"), 1, false, stMatrix, 0)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(opticsHProg, "uCropMatrix"), 1, false, cropMatrix, 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(opticsHProg, "uTexelSize"), 1f / w, 1f / h)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(opticsHProg, "uLensSoftness"), params.lensSoftness)
            drawQuad()

            // Pass 1B -> ring slot
            val nextSlot = ringWriteIdx
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ringFbos[nextSlot])
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(opticsVProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, opticsTmpTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(opticsVProg, "uHorizOpticsTex"), 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(opticsVProg, "uTexelSize"), 1f / w, 1f / h)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(opticsVProg, "uLensSoftness"), params.lensSoftness)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(opticsVProg, "uChromaticAberration"), stock.chromaticAberration)
            drawQuad()

            val prevTex: Int
            val currTex: Int
            val nextTex: Int
            if (ringInitCount < 2) {
                ringInitCount++
                prevTex = ringTexs[nextSlot]; currTex = ringTexs[nextSlot]; nextTex = ringTexs[nextSlot]
            } else {
                prevTex = ringTexs[(nextSlot + 1) % 3]
                currTex = ringTexs[(nextSlot + 2) % 3]
                nextTex = ringTexs[nextSlot]
            }
            ringWriteIdx = (ringWriteIdx + 1) % 3

            // Pass 2A
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloHFbo)
            GLES30.glViewport(0, 0, HALO_W, HALO_H)
            GLES30.glUseProgram(haloHProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, currTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(haloHProg, "uSourceTex"), 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(haloHProg, "uTexelSize"), 1f / HALO_W, 1f / HALO_H)
            drawQuad()

            // Pass 2B
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloVFbo)
            GLES30.glViewport(0, 0, HALO_W, HALO_H)
            GLES30.glUseProgram(haloVProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloHTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(haloVProg, "uHorizTex"), 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(haloVProg, "uTexelSize"), 1f / HALO_W, 1f / HALO_H)
            drawQuad()

            // Pass 3 -> Encoder Surface
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(gradeProg)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, currTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProg, "uCurrTex"), 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProg, "uPrevTex"), 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, nextTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProg, "uNextTex"), 2)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloVTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProg, "uHalationTex"), 3)

            val t = filmFrameIndex.toDouble()
            val flicker = 1.0f + (sin(t * 4.37) * 0.5 + sin(t * 11.13) * 0.5).toFloat() * 0.021f * params.gateWeaveAmount
            val evGain = 2.0f.pow(params.exposureEv * 0.35f) * flicker

            GLES30.glUniform2f(GLES30.glGetUniformLocation(gradeProg, "uResolution"), w.toFloat(), h.toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uFilmFrameIndex"), (filmFrameIndex % 10000L).toFloat())
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uExposureGain"), evGain)

            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uBlackFloor"), stock.blackFloor)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uWhiteCeiling"), stock.whiteCeiling)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uContrast"), stock.contrast)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uSaturation"), stock.saturation)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(gradeProg, "uShadowTint"), stock.shadowTintR, stock.shadowTintG, stock.shadowTintB)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(gradeProg, "uMidtoneTint"), stock.midtoneTintR, stock.midtoneTintG, stock.midtoneTintB)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(gradeProg, "uHighlightTint"), stock.highlightTintR, stock.highlightTintG, stock.highlightTintB)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uWarmPop"), stock.warmPop)

            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uLensSoftness"), params.lensSoftness)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uGrainAmount"), params.grainAmount)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uGrainCellScale"), stock.grainCellScale)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uHalationAmount"), params.halationAmount)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uHalationWarmth"), stock.halationWarmth)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uVignetteStrength"), stock.vignetteStrength)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uGateWeaveAmount"), params.gateWeaveAmount)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(gradeProg, "uDustScratchesAmount"), params.dustScratchesAmount)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(gradeProg, "uGateMode"), params.gateMode.shaderValue)
            drawQuad()
        }

        private fun drawQuad() {
            quadBuffer.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
            quadBuffer.position(2)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun createFbo(width: Int, height: Int): Pair<Int, Int> {
            val fbos = IntArray(1); val texs = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0); GLES30.glGenTextures(1, texs, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[0])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texs[0], 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return fbos[0] to texs[0]
        }

        private fun buildProgram(vSrc: String, fSrc: String): Int {
            val vs = compile(GLES30.GL_VERTEX_SHADER, vSrc)
            val fs = compile(GLES30.GL_FRAGMENT_SHADER, fSrc)
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs)
            GLES30.glLinkProgram(p)
            GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
            return p
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            return s
        }
    }
}
