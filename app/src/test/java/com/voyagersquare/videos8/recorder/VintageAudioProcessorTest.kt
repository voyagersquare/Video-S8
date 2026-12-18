package com.voyagersquare.videos8.recorder

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VintageAudioProcessorTest {

    @Test
    fun magneticStripeAttenuatesHighFrequenciesAndSubBassWhilePassingMidband() {
        val sr = 44100
        val rmsSubBass = measureRmsAfterFilter(sr, 40.0)
        val rmsVoiceMid = measureRmsAfterFilter(sr, 1000.0)
        val rmsHighFreq = measureRmsAfterFilter(sr, 11000.0)

        assertTrue("1kHz voice midband ($rmsVoiceMid) should strongly exceed 40Hz sub-bass ($rmsSubBass)", rmsVoiceMid > rmsSubBass * 2.5)
        assertTrue("1kHz voice midband ($rmsVoiceMid) should strongly exceed 11kHz highs ($rmsHighFreq)", rmsVoiceMid > rmsHighFreq * 3.0)
    }

    private fun measureRmsAfterFilter(sampleRate: Int, freqHz: Double): Double {
        val proc = VintageAudioProcessor(sampleRate = sampleRate, fps = 18)
        val samples = 4410 // 100ms
        val buf = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2.0 * PI * freqHz * i / sampleRate) * 16000.0).toInt()
            buf[i * 2] = (v and 0xFF).toByte()
            buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        proc.processInPlace(buf, buf.size)

        // Measure steady-state RMS over second half
        var sumSq = 0.0
        val start = samples / 2
        for (i in start until samples) {
            val lo = buf[i * 2].toInt() and 0xFF
            val hi = buf[i * 2 + 1].toInt() shl 8
            val s = (hi or lo).toShort() / 32768.0
            sumSq += s * s
        }
        return kotlin.math.sqrt(sumSq / (samples - start))
    }

    @Test
    fun silentInputProducesGentleLowLevelAnalogFloorWithoutClipping() {
        val proc = VintageAudioProcessor(sampleRate = 44100, fps = 18)
        val buf = ByteArray(4096)
        proc.processInPlace(buf, buf.size)
        var maxAmp = 0.0
        for (i in 0 until 2048) {
            val lo = buf[i * 2].toInt() and 0xFF
            val hi = buf[i * 2 + 1].toInt() shl 8
            val s = abs((hi or lo).toShort() / 32768.0)
            if (s > maxAmp) maxAmp = s
        }
        assertTrue("Analog noise floor should be non-zero ($maxAmp)", maxAmp > 0.001)
        assertTrue("Analog noise floor must remain subtle (< 0.03), was $maxAmp", maxAmp < 0.03)
    }
}
