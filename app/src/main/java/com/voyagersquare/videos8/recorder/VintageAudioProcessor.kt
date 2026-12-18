package com.voyagersquare.videos8.recorder

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Real-time 16-bit PCM DSP processor emulating classic Super 8 magnetic sound stripe
 * (Kodak Ektasound):
 * - 2nd-order Butterworth High-Pass at 140 Hz (removes modern sub-bass boom)
 * - 2nd-order Butterworth Low-Pass at 4000 Hz (authentic magnetic stripe roll-off)
 * - Warm analog magnetic tape soft saturation (tanh)
 * - Subtle analog tape hiss + gentle 18/24 Hz Super 8 camera mechanical motor hum
 */
class VintageAudioProcessor(
    sampleRate: Int = 44100,
    private val fps: Int = 18
) {
    private val hp = BiquadFilter.highPass(sampleRate.toDouble(), 140.0, 0.707)
    private val lp = BiquadFilter.lowPass(sampleRate.toDouble(), 4000.0, 0.707)
    private var sampleCounter = 0L
    private var rngState = 0x5EED1976
    private val twoPiOverSr = 2.0 * PI / sampleRate.toDouble()
    private val normTanh = tanh(1.45)

    fun processInPlace(pcmBytes: ByteArray, lengthBytes: Int) {
        val sampleCount = lengthBytes / 2
        for (i in 0 until sampleCount) {
            val idx = i * 2
            val lo = pcmBytes[idx].toInt() and 0xFF
            val hi = pcmBytes[idx + 1].toInt() shl 8
            val rawSample = (hi or lo).toShort()
            var x = rawSample / 32768.0

            // Band-limit to authentic Super 8 magnetic stripe response (140 Hz - 4 kHz)
            x = hp.process(x)
            x = lp.process(x)

            // Warm analog magnetic tape saturation
            x = tanh(x * 1.45) / normTanh

            // Very subtle tape hiss (-44 dBFS) + faint rotary camera motor pulse at 18/24 Hz
            val white = nextNoise()
            val t = sampleCounter * twoPiOverSr
            val motorPulse = (sin(t * fps) * 0.55 + sin(t * fps * 2.0) * 0.30 + sin(t * fps * 3.0) * 0.15)
            x += white * 0.0055 + motorPulse * 0.0038
            sampleCounter++

            val outInt = (x.coerceIn(-0.999, 0.999) * 32767.0).toInt()
            pcmBytes[idx] = (outInt and 0xFF).toByte()
            pcmBytes[idx + 1] = ((outInt shr 8) and 0xFF).toByte()
        }
    }

    private fun nextNoise(): Double {
        // Fast xorshift32 PRNG in [-1, 1]
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = x
        return (x.toDouble() / Int.MAX_VALUE.toDouble())
    }

    private class BiquadFilter(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(input: Double): Double {
            val out = b0 * input + z1
            z1 = b1 * input - a1 * out + z2
            z2 = b2 * input - a2 * out
            return out
        }

        companion object {
            fun lowPass(sampleRate: Double, cutoffHz: Double, q: Double): BiquadFilter {
                val w0 = 2.0 * PI * cutoffHz / sampleRate
                val alpha = sin(w0) / (2.0 * q)
                val cosW0 = cos(w0)
                val a0 = 1.0 + alpha
                return BiquadFilter(
                    b0 = ((1.0 - cosW0) / 2.0) / a0,
                    b1 = (1.0 - cosW0) / a0,
                    b2 = ((1.0 - cosW0) / 2.0) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
                )
            }

            fun highPass(sampleRate: Double, cutoffHz: Double, q: Double): BiquadFilter {
                val w0 = 2.0 * PI * cutoffHz / sampleRate
                val alpha = sin(w0) / (2.0 * q)
                val cosW0 = cos(w0)
                val a0 = 1.0 + alpha
                return BiquadFilter(
                    b0 = ((1.0 + cosW0) / 2.0) / a0,
                    b1 = (-(1.0 + cosW0)) / a0,
                    b2 = ((1.0 + cosW0) / 2.0) / a0,
                    a1 = (-2.0 * cosW0) / a0,
                    a2 = (1.0 - alpha) / a0
                )
            }
        }
    }
}
