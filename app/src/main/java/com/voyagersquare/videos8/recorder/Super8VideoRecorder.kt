package com.voyagersquare.videos8.recorder

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.voyagersquare.videos8.gl.Super8Renderer
import com.voyagersquare.videos8.model.AudioMode
import com.voyagersquare.videos8.model.Super8Params
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 (1440x1080 4:3) + optional AAC Audio MediaCodec/MediaMuxer recorder.
 * Saves directly into Android MediaStore (Movies/Video-S8/) for instant Gallery visibility
 * on Android 10 through Android 17 without legacy storage permissions.
 */
class Super8VideoRecorder(private val context: Context) {

    companion object {
        private const val TAG = "Super8VideoRecorder"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val VIDEO_BITRATE = 18_000_000 // 18 Mbps preserves organic Super 8 film grain cleanly
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_BITRATE = 128_000
    }

    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var inputSurface: Surface? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var recordAudioEnabled = false
    private var muxerStarted = false
    private val muxerLock = Any()

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    fun setPaused(isPaused: Boolean) {
        paused.set(isPaused)
    }

    fun start(params: Super8Params): Surface {
        recordAudioEnabled = params.audioMode != AudioMode.SILENT
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val stockTag = params.stock.name
        val displayName = "S8_${stamp}_${stockTag}_${params.fpsMode.fps}fps.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Video-S8")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Neuspješno kreiranje MediaStore zapisa za video.")
        outputUri = uri

        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Neuspješno otvaranje file descriptora.")
        outputPfd = pfd
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        // 1. Configure Hardware H.264 4:3 Video Encoder (1440x1080)
        val videoFormat = MediaFormat.createVideoFormat(
            VIDEO_MIME,
            Super8Renderer.RENDER_WIDTH,
            Super8Renderer.RENDER_HEIGHT
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, params.fpsMode.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
        }
        val vCodec = MediaCodec.createEncoderByType(VIDEO_MIME)
        try {
            vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "High profile configure failed, falling back to default AVC profile: ${e.message}")
            val fallbackFormat = MediaFormat.createVideoFormat(
                VIDEO_MIME,
                Super8Renderer.RENDER_WIDTH,
                Super8Renderer.RENDER_HEIGHT
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, params.fpsMode.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            vCodec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = vCodec.createInputSurface()
        vCodec.start()
        videoCodec = vCodec
        inputSurface = surface

        // 2. Optionally configure AAC Audio Encoder & AudioRecord
        if (recordAudioEnabled) {
            setupAudio(params)
        }

        paused.set(false)
        running.set(true)

        videoDrainThread = Thread({ drainVideoLoop() }, "Super8-VideoDrain").apply { start() }
        if (recordAudioEnabled) {
            audioThread = Thread({ audioCaptureAndEncodeLoop(params) }, "Super8-AudioEncode").apply { start() }
        }

        return surface
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio(params: Super8Params) {
        val audioFormat = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aCodec = MediaCodec.createEncoderByType(AUDIO_MIME)
        aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()
        audioCodec = aCodec

        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            recordAudioEnabled = false
            aCodec.stop()
            aCodec.release()
            audioCodec = null
            Log.w(TAG, "AudioRecord not initialized; continuing silent recording")
            return
        }
        recorder.startRecording()
        audioRecord = recorder
    }

    /**
     * Signals EOS on video & audio encoders, flushes all remaining frames, finalizes the MP4,
     * and publishes it into MediaStore. Returns the saved video Uri (or null on failure).
     */
    fun stop(): Uri? {
        paused.set(false)
        if (!running.getAndSet(false)) {
            return outputUri
        }
        synchronized(muxerLock) {
            (muxerLock as Object).notifyAll()
        }

        try {
            videoCodec?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "signalEndOfInputStream failed: ${e.message}")
        }

        try {
            videoDrainThread?.join(3500)
        } catch (_: InterruptedException) {
        }
        try {
            audioThread?.join(2500)
        } catch (_: InterruptedException) {
        }

        var savedUri: Uri? = null
        synchronized(muxerLock) {
            try {
                if (muxerStarted) {
                    muxer?.stop()
                    savedUri = outputUri
                }
            } catch (e: Exception) {
                Log.e(TAG, "MediaMuxer stop failed", e)
                savedUri = null
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
            muxerStarted = false
        }

        releaseCodecs()

        try {
            outputPfd?.close()
        } catch (_: Exception) {
        }
        outputPfd = null

        val uri = outputUri
        outputUri = null
        if (uri != null) {
            if (savedUri != null) {
                val publish = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, publish, null, null)
            } else {
                // Delete empty/failed file so gallery isn't cluttered
                context.contentResolver.delete(uri, null, null)
            }
        }
        return savedUri
    }

    private fun releaseCodecs() {
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null

        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (e: Exception) {
                Log.e(TAG, "Video dequeue failed", e)
                break
            }

            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!running.get()) {
                    continue
                }
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (videoTrackIndex == -1 && muxer != null) {
                        videoTrackIndex = muxer!!.addTrack(codec.outputFormat)
                        maybeStartMuxerLocked()
                    }
                }
            } else if (outIndex >= 0) {
                val encodedData = codec.getOutputBuffer(outIndex)
                if (encodedData != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    waitForMuxerStart()
                    encodedData.position(info.offset)
                    encodedData.limit(info.offset + info.size)
                    if (info.presentationTimeUs <= lastPtsUs) {
                        info.presentationTimeUs = lastPtsUs + 1
                    }
                    lastPtsUs = info.presentationTimeUs

                    synchronized(muxerLock) {
                        if (muxerStarted && videoTrackIndex >= 0) {
                            muxer?.writeSampleData(videoTrackIndex, encodedData, info)
                        }
                    }
                }
                codec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun waitForMuxerStart() {
        synchronized(muxerLock) {
            var waitedMs = 0L
            while (!muxerStarted && running.get() && waitedMs < 600L) {
                try {
                    (muxerLock as Object).wait(15L)
                } catch (_: InterruptedException) {
                    break
                }
                waitedMs += 15L
            }
        }
    }

    private fun audioCaptureAndEncodeLoop(params: Super8Params) {
        val recorder = audioRecord ?: return
        val codec = audioCodec ?: return
        val vintageDsp = if (params.audioMode == AudioMode.VINTAGE_STRIPE) {
            VintageAudioProcessor(AUDIO_SAMPLE_RATE, params.fpsMode.fps)
        } else {
            null
        }

        val pcmChunk = ByteArray(2048)
        val info = MediaCodec.BufferInfo()
        var totalSamplesRead = 0L
        var firstWrittenAudioPtsUs = -1L
        var lastWrittenAudioPtsUs = -1L
        var eosQueued = false

        while (true) {
            // Feed PCM input into AAC encoder (while paused, drain AudioRecord silently so PTS freezes in lockstep with video)
            if (!eosQueued) {
                if (running.get() && paused.get()) {
                    recorder.read(pcmChunk, 0, pcmChunk.size)
                } else {
                    val inIdx = try {
                        codec.dequeueInputBuffer(5_000)
                    } catch (_: Exception) {
                        -1
                    }
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (running.get() && inBuf != null) {
                            val read = recorder.read(pcmChunk, 0, minOf(pcmChunk.size, inBuf.capacity()))
                            if (read > 0 && !paused.get()) {
                                vintageDsp?.processInPlace(pcmChunk, read)
                                inBuf.clear()
                                inBuf.put(pcmChunk, 0, read)
                                val ptsUs = (totalSamplesRead * 1_000_000L) / AUDIO_SAMPLE_RATE
                                totalSamplesRead += read / 2
                                codec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                            } else {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                            }
                        } else {
                            val ptsUs = (totalSamplesRead * 1_000_000L) / AUDIO_SAMPLE_RATE
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }
                }
            }

            // Drain encoded AAC packets
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 5_000)
            } catch (_: Exception) {
                break
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (audioTrackIndex == -1 && muxer != null) {
                        audioTrackIndex = muxer!!.addTrack(codec.outputFormat)
                        maybeStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    synchronized(muxerLock) {
                        if (muxerStarted && audioTrackIndex >= 0) {
                            if (firstWrittenAudioPtsUs < 0L) {
                                firstWrittenAudioPtsUs = info.presentationTimeUs
                            }
                            var normPts = (info.presentationTimeUs - firstWrittenAudioPtsUs).coerceAtLeast(0L)
                            if (normPts <= lastWrittenAudioPtsUs) {
                                normPts = lastWrittenAudioPtsUs + 1L
                            }
                            lastWrittenAudioPtsUs = normPts
                            info.presentationTimeUs = normPts
                            muxer?.writeSampleData(audioTrackIndex, outBuf, info)
                        }
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val ready = if (recordAudioEnabled) {
            videoTrackIndex >= 0 && audioTrackIndex >= 0
        } else {
            videoTrackIndex >= 0
        }
        if (ready) {
            muxer?.start()
            muxerStarted = true
            (muxerLock as Object).notifyAll()
        }
    }
}
