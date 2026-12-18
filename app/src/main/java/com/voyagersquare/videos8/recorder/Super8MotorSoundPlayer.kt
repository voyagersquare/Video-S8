package com.voyagersquare.videos8.recorder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Synthesizes and plays a subtle, authentic mechanical Super 8 camera motor whirr
 * (inspired by Canon 814 / Braun Nizo rotary claw + miniature DC motor) while recording.
 *
 * Pitch and pull-down cadence automatically match 18 FPS vs 24 FPS!
 */
class Super8MotorSoundPlayer {

    companion object {
        private const val TAG = "Super8MotorSound"
        private const val SAMPLE_RATE = 44100
        private const val LOOP_SECONDS = 2
    }

    private var audioTrack: AudioTrack? = null
    private var activeFps = -1

    fun start(fps: Int) {
        stop()
        try {
            val pcm = synthesizeMotorLoop(fps)
            val byteLen = pcm.size * 2
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(byteLen)
                .build()

            track.write(pcm, 0, pcm.size)
            track.setLoopPoints(0, pcm.size, -1)
            track.setVolume(0.24f)
            track.play()
            audioTrack = track
            activeFps = fps
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start motor sound: ${e.message}")
        }
    }

    fun stop() {
        val track = audioTrack ?: return
        audioTrack = null
        activeFps = -1
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    /**
     * Generates an exact integer-cycle seamless loop of mechanical Super 8 motor + pull-down claw audio.
     */
    internal fun synthesizeMotorLoop(fps: Int): ShortArray {
        val totalSamples = SAMPLE_RATE * LOOP_SECONDS
        val out = ShortArray(totalSamples)
        val samplesPerFrame = SAMPLE_RATE.toDouble() / fps.toDouble()
        val twoPi = 2.0 * PI

        // Integer cycles over LOOP_SECONDS ensure 100% click-free seamless looping
        val motorBaseHz = (fps * 9).toDouble()    // 162 Hz @ 18fps, 216 Hz @ 24fps
        val motorHarmHz = (fps * 15).toDouble()   // 270 Hz @ 18fps, 360 Hz @ 24fps
        val gearWhirHz = (fps * 27).toDouble()    // 486 Hz @ 18fps, 648 Hz @ 24fps

        var rng = 0x19760808
        var lpNoise = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE.toDouble()

            // Position within current single film-frame claw cycle [0 .. 1)
            val framePos = (i % samplesPerFrame) / samplesPerFrame

            // Soft damped rotary pull-down claw impulse (mechanical "tk-tk-tk" at 18/24 Hz)
            val clawEnv = exp(-framePos * 26.0)
            val clawClick = clawEnv * (
                0.55 * sin(twoPi * (fps * 19.0) * t) +
                0.45 * sin(twoPi * (fps * 34.0) * t)
            )

            // Secondary shutter-blade return tick halfway through frame cycle
            val halfPos = ((i + samplesPerFrame * 0.48) % samplesPerFrame) / samplesPerFrame
            val bladeTick = exp(-halfPos * 32.0) * 0.25 * sin(twoPi * (fps * 25.0) * t)

            // Miniature DC motor purr & nylon gear harmonics
            val motorPurr = 0.26 * sin(twoPi * motorBaseHz * t) +
                0.15 * sin(twoPi * motorHarmHz * t + 0.7) +
                0.08 * sin(twoPi * gearWhirHz * t + 1.4)

            // Filtered mechanical air/sprocket whisper (1-pole low-pass noise)
            rng = rng xor (rng shl 13)
            rng = rng xor (rng ushr 17)
            rng = rng xor (rng shl 5)
            val white = rng.toDouble() / Int.MAX_VALUE.toDouble()
            lpNoise = lpNoise * 0.86 + white * 0.14
            val transportWhisper = lpNoise * (0.14 + 0.10 * clawEnv)

            val sample = (clawClick * 0.42 + bladeTick + motorPurr + transportWhisper) * 0.48
            out[i] = (sample.coerceIn(-0.98, 0.98) * 32767.0).toInt().toShort()
        }
        return out
    }
}
